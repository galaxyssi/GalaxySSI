"""Read-only state transitions for subscribed, full-executor phone pairings."""
from __future__ import annotations

from dataclasses import dataclass, field
import logging
import os
from pathlib import Path
import threading
import time
import uuid

from codex_storage import mobile_chat_ids, private_home
from codex_voice_project import Project, ProjectStop
from remote_codex_content import thread_state
from remote_codex_dot import dot_notice_text, dot_signal
from remote_codex_native import display_title, notice_excerpt, notice_task, notice_text, notice_turns
from voice_project_bindings import _label


log = logging.getLogger(__name__)
TTL = 900
WAITING = ("input", "approval")


@dataclass(frozen=True)
class Observation:
    turn: str
    state: str
    title: str = ""
    questions: frozenset = frozenset()
    completed: int = 0
    home: Path | None = None
    sidebar_title: str = field(default="", repr=False)


@dataclass
class Delivery:
    event: dict
    deadline: float
    source: Observation | tuple | None = None
    attempts: int = 0

    def add_preview(self):
        # Resolve at most once per event, outside the hub lock. Retries reuse
        # the exact packet, even if the thread moves on to another turn.
        source, self.source = self.source, None
        if isinstance(source, Observation) and source.home:
            data = notice_text(source.home, self.event["thread"], source.turn, source.state, source.questions)
            self.event.update(data)
            if not self.event["title"]:
                self.event["title"] = source.sidebar_title or notice_excerpt(data.get("task"), 80)
        elif isinstance(source, tuple):
            count, state = source
            self.event["dot_unread"] = count
            if state in ("assistant", *WAITING):
                if excerpt := notice_excerpt(dot_notice_text()):
                    self.event["detail"] = excerpt


def observations(reader, home, since, *, private=False):
    turns = notice_turns(home, since)
    if private and turns:
        allowed = set(mobile_chat_ids(home))
        turns = {key: value for key, value in turns.items() if key in allowed}
    if not turns:
        return {}
    # The SQLite projection is not an access list. Intersect it with the same
    # visible, non-archived top-level threads as the remote Codex browser.
    result = {}
    ids = list(turns)
    with reader.open() as server:
        for offset in range(0, len(ids), 50):
            batch = ids[offset:offset + 50]
            page = server._request("thread/list", dict(includedThreadIds=batch, limit=len(batch),
                sourceKinds=["cli", "vscode", "appServer"], useStateDbOnly=True, archived=False, modelProviders=[]), 8)
            for row in page["data"]:
                try:
                    Project.check_identity(row)
                except ProjectStop:
                    continue
                key = row["id"]
                if key not in batch or row.get("archived") or (private and row.get("originator") != "galaxyssi-remote-chat"):
                    continue
                turn = turns[key]
                state = thread_state(row, turn)
                if state:
                    name = _label(row.get("name"))
                    title = "" if name else display_title({"preview": notice_task(row.get("preview"))})
                    result[key] = Observation(turn["id"], state, name, turn.get("pending", frozenset()),
                                              turn["completedAt"] or 0, home, title)
    return result


class Subscription:
    def __init__(self, owner, now, *, previews=False):
        self.owner = owner
        self.previews = previews
        self.start = now
        self.last = {}
        self.dot = None
        self.dot_waiting = None
        self.outbox = {}
        self.clock = 0

    def _enqueue(self, key, state, title, now):
        self.clock = max(self.clock + 1, int(now * 1000))
        event = dict(op="notice", event_id=uuid.uuid4().hex, thread=key, state=state,
                     issued_ms=self.clock, title=title[:96] if state != "clear" else "")
        # Supersede an unresolved question, even if its acknowledgement was lost.
        source = None
        if self.previews and state != "clear":
            source = self.dot if key == "@dot" else self.last.get(key)
        self.outbox[key] = Delivery(event, now, source)

    def observe(self, rows, now):
        for key, row in rows.items():
            previous = self.last.get(key)
            self.last[key] = row
            same = previous is not None and previous.turn == row.turn
            if row.state in WAITING:
                if not same or previous.state != row.state or row.questions - previous.questions:
                    self._enqueue(key, row.state, row.title, now)
            elif row.state == "completed" and (same or row.completed > int(self.start)):
                if not same or previous.state != "completed":
                    self._enqueue(key, "completed", row.title, now)
            elif previous and previous.state in WAITING:
                self._enqueue(key, "clear", "", now)
        self.last = {k: v for k, v in self.last.items() if not v.completed or v.completed >= now - TTL}

    def observe_dot(self, sample, now):
        if sample is None:
            return
        previous, self.dot = self.dot, sample
        if previous == sample:
            return
        count, state = sample
        if state in WAITING:
            if self.dot_waiting != state:
                self._enqueue("@dot", state, "", now)
            self.dot_waiting = state
            return
        if previous is None:
            return
        old_count, old = previous
        # Leaving the Dot tab does not answer a question. A badge change
        # alone must not downgrade an actionable notification.
        if self.dot_waiting:
            if state in ("closed", "idle"):
                return
            self.dot_waiting = None
            self._enqueue("@dot", "clear", "", now)
        elif state == "assistant" and old == "running":
            self._enqueue("@dot", "completed", "", now)
        elif count > old_count or (state == "assistant" and old == "user"):
            self._enqueue("@dot", "message", "", now)
        elif old_count and not count:
            self._enqueue("@dot", "clear", "", now)

    def due(self, now):
        for key, delivery in list(self.outbox.items()):
            if now * 1000 - delivery.event["issued_ms"] > TTL * 1000:
                del self.outbox[key]
            elif delivery.deadline <= now:
                delivery.deadline = now + (12, 30, 60, 120)[min(delivery.attempts, 3)]
                delivery.attempts += 1
                yield delivery.event

    def acknowledge(self, event_id):
        for key, delivery in self.outbox.items():
            if delivery.event["event_id"] == event_id:
                del self.outbox[key]
                return


class NoticeHub:
    """One monitor per bridge. Neither a phone Activity nor a live chat keeps it alive."""
    def __init__(self):
        self.lock = threading.Lock()
        self.peers = {}
        self.stop = threading.Event()
        self.worker = None

    def watch(self, bridge, route, owner, *, previews=False):
        with self.lock:
            peer = self.peers.get(route)
            if not peer or peer.owner != owner or peer.previews != previews:
                self.peers[route] = Subscription(owner, time.time(), previews=previews)
            if self.worker is None or not self.worker.is_alive():
                self.stop = threading.Event()
                self.worker = threading.Thread(target=self._run, args=(bridge, self.stop),
                                               name="codex-notices", daemon=True)
                self.worker.start()

    def close(self):
        with self.lock:
            self.stop.set()
            self.peers.clear()
            self.worker = None

    def ack(self, route, owner, event_id):
        with self.lock:
            peer = self.peers.get(route)
            if peer and peer.owner == owner:
                peer.acknowledge(event_id)

    def _run(self, bridge, stop):
        from remote_codex import remote
        native = Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")
        sources = [(remote.index.reader, native, False), (remote.private_reader, private_home(), True)]
        since = {home: int(time.time()) - 1 for _, home, _ in sources}
        next_dot = 0
        while not stop.is_set():
            try:
                with self.lock:
                    peers = list(self.peers.items())
                for route, peer in peers:
                    if bridge._remote_codex_owner(bridge.get_client(route)) != peer.owner:
                        with self.lock:
                            if self.peers.get(route) is peer:
                                del self.peers[route]
                with self.lock:
                    if not self.peers:
                        if self.stop is stop:
                            self.worker = None
                        return
                now = time.time()
                rows = {}
                for reader, home, private in sources:
                    try:
                        rows.update(observations(reader, home, max(since[home], int(now) - TTL), private=private))
                        since[home] = int(now) - 20
                    except Exception as exc:
                        log.debug("Codex monitor delayed (%s)", type(exc).__name__)
                dot = None
                if time.monotonic() >= next_dot and not stop.is_set():
                    dot = dot_signal()
                    next_dot = time.monotonic() + 10
                self.dispatch(bridge, rows, dot, now, stop)
            except Exception as exc:
                log.warning("Codex notification tick deferred (%s)", type(exc).__name__)
            stop.wait(5)

    def dispatch(self, bridge, rows, dot, now, stop):
        deliveries = []
        with self.lock:
            if stop.is_set():
                return
            for route, peer in self.peers.items():
                peer.observe(rows, now)
                peer.observe_dot(dot, now)
                if bridge.client is not None:
                    deliveries.extend((route, peer, peer.outbox[e["thread"]]) for e in peer.due(now))
        for route, peer, delivery in deliveries:
            if stop.is_set():
                return
            try:
                delivery.add_preview()
            except Exception as exc:
                log.debug("Codex preview unavailable (%s)", type(exc).__name__)
            event = delivery.event
            with self.lock:
                if (stop.is_set() or self.peers.get(route) is not peer or
                        peer.outbox.get(event["thread"]) is not delivery):
                    continue
            bridge._publish_phone_payload(bridge.client, {"_client_route_id": route},
                dict(type="codex_remote_event", client_route_id=route, **event),
                durable=False, codex_recipient=peer.owner)


notices = NoticeHub()

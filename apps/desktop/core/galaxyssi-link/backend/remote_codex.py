"""Paired mobile browser for existing local Codex threads. No thread creation."""
from __future__ import annotations

from collections import OrderedDict
from contextlib import contextmanager
from dataclasses import replace
import hashlib
import json
import os
from pathlib import Path
import re
import threading
import time
import uuid

from codex_voice_project import NativeThread, Project, ProjectStop, continue_project, project_server, require
from codex_storage import mobile_chat_ids, private_home
from codex_limits import quota_question, read_snapshot
from remote_codex_sidebar import Sidebar
from remote_codex_index import CatalogIndex, front_page, state_delta
from remote_codex_native import native_turns, public_user_text
from remote_codex_composer import NativeComposer
from remote_codex_listener import steer_turn, submit_if_listening
from remote_codex_dot import DotBadge, dot_history, dot_packets, send_dot
from remote_codex_content import preview, thread_state, visible_states, work_summary
from voice_project_bindings import VoiceOwner, projects, _label
from voice_project_catalog import Conversation, inventory
from voice_project_roots import ProjectRoots


def _items(turns, thread="", images=None, cursor=""):
    # Only public conversation items, never reasoning, developer instructions or raw tool responses.
    for turn in reversed(turns):
        summary = work_summary(turn.get("items") or []) if images is not None else ""
        for index, item in enumerate(turn.get("items") or []):
            kind = item.get("type")
            item_id = item.get("id") or str(index)
            key = f"{turn['id']}:{item_id}"
            if images is not None and kind in ("commandExecution", "fileChange", "webSearch",
                                               "mcpToolCall", "dynamicToolCall"):
                if summary:
                    yield dict(key=f"{turn['id']}:work", role="work", text=summary)
                    summary = ""
                continue
            if kind == "userMessage":
                if images is not None:
                    number = 0
                    for part in item.get("content", []):
                        if part.get("type") in ("image", "localImage"):
                            token = images.add(thread, turn["id"], item_id, number, path=part.get("path"),
                                               cursor=cursor, inline=bool(part.get("url")))
                            yield dict(key=f"{key}:image:{number}", role="userImage", text=token)
                            number += 1
                text = "\n".join(public_user_text(c["text"]) for c in item.get("content", [])
                                 if c.get("type") == "text" and isinstance(c.get("text"), str))
                role = "user"
            elif images is not None and kind == "imageGeneration" and (
                    item.get("status") == "completed" or item.get("savedPath") or item.get("result")):
                token = images.add(thread, turn["id"], item_id, 0, generated=True, path=item.get("savedPath"),
                                   cursor=cursor, inline=bool(item.get("result")))
                yield dict(key=f"{key}:image", role="image", text=token)
                continue
            elif kind == "agentMessage":
                text, role = item.get("text"), "assistant"
                if item.get("delivery") == "async" and isinstance(item.get("questions"), list):
                    titles = [q["title"] for q in item["questions"] if isinstance(q, dict)
                              and isinstance(q.get("title"), str) and q["title"].strip()]
                    if titles:
                        text = "\n\n".join(titles)
            elif kind in ("commandExecution", "fileChange"):
                text, role = str(item.get("status", "")), kind
            else:
                continue
            if not isinstance(text, str) or not text:
                continue
            for start in range(0, len(text), 3500):
                yield dict(key=f"{key}:{start}", role=role, text=text[start:start + 3500])


def history(server, chat, request, *, images=None, row=None, head_info=None, proof=None):
    paged = request.get("page_size") == 30
    cursor = request.get("cursor") or ""
    before = request.get("before") or ""
    require(isinstance(cursor, str) and len(cursor) <= 4096 and isinstance(before, str), "project_invalid")
    head = not cursor and not before
    page = dict(items=[], cursor="", before="")
    # App Server pages by turn, but the phone counts visible rows. Keep each
    # source cursor with its own images and stop as soon as the page is full.
    remaining = 30 if paged else 8
    budget = 150 * 1024 if paged else 18000
    seen = set()
    candidate = verified = None
    while remaining:
        require(cursor not in seen, "project_stale")
        seen.add(cursor)
        first = len(seen) == 1
        limit = 1 if first and paged and head else min(8, remaining)
        args = dict(threadId=chat.thread, limit=limit, sortDirection="desc", itemsView="full")
        if cursor:
            args["cursor"] = cursor
        data = server._request("thread/turns/list", args, 25)
        turns = data.get("data")
        require(isinstance(turns, list) and len(turns) <= limit, "project_unavailable")
        if proof:
            # Newest first. Only the immediate successor of the pre-send
            # turn qualifies. Carry just its ID across server page boundaries.
            for turn in turns:
                if turn.get("id") == proof.prior:
                    verified = candidate
                    proof = None
                    break
                candidate = turn.get("id") if proof.matches(turn) else None
        remaining -= limit
        rows = list(_items(turns, chat.thread, images, cursor))
        if first:
            latest = turns[0] if turns and not cursor else None
            native = (native_turns(server, [chat.thread]).get(chat.thread)
                      if latest and latest.get("status") in ("interrupted", "inProgress")
                      and latest.get("completedAt") is None else None)
            page["state"] = thread_state(row or {}, latest, native)
            page["busy"] = (bool(latest and latest.get("status") == "inProgress") or
                            page["state"] in ("running", "input", "approval"))
            if paged and head:
                if page["busy"] and latest:
                    page["active_turn"] = latest.get("id")
                token = (page["state"], page["busy"], (latest or {}).get("id"), rows)
                page["head_rev"] = hashlib.sha256(json.dumps(token, sort_keys=True).encode()).hexdigest()
                if head_info is not None:
                    head_info.update(revision=page["head_rev"], busy=page["busy"])
                if request.get("head_rev") == page["head_rev"] and not proof and not verified:
                    return dict(unchanged=True)
        if before:
            end = next((i for i, r in enumerate(rows) if r["key"] == before), None)
            require(end is not None, "project_stale")
            rows = rows[:end]
            before = ""
        start = len(rows)
        while start and len(page["items"]) + len(rows) - start < 30:
            budget -= len(json.dumps(rows[start - 1], ensure_ascii=False).encode())
            if budget < 0 and (page["items"] or start < len(rows)):
                break
            start -= 1
        if start == len(rows) and start:
            page["cursor"] = cursor
            break
        page["items"][:0] = rows[start:]
        if start:
            page.update(cursor=cursor, before=rows[start]["key"])
            break
        cursor = page["cursor"] = data.get("nextCursor") or ""
        if not cursor or not paged or len(page["items"]) == 30 or not turns:
            break
    revision = hashlib.sha256(json.dumps(page, sort_keys=True).encode()).hexdigest()
    result = dict(unchanged=True) if request.get("revision") == revision else dict(page, revision=revision)
    if verified:
        result.update(verified_request=request["verify_request"], verified_turn=verified)
    return result


class ReplyStream:
    """Coalesce deltas into ordered snapshots. A lost update cannot corrupt subsequent text."""
    def __init__(self, chat, emit):
        self.thread = chat.thread
        self.emit = emit
        self.lock = threading.Lock()
        self.turn = self.item = None
        self.timer = None
        self.text = ""
        self.version = 0
        self.closed = False
        self.submitting = False
        self.server = None
        self.ready = threading.Event()
        self.steering = threading.Lock()

    def checkpoint(self, record):
        with self.lock:
            self.submitting = True
            self.turn = record.get("turn")
            if self.turn:
                self.ready.set()

    def delta(self, params):
        with self.lock:
            if (self.closed or not self.turn or params.get("threadId") != self.thread
                    or params.get("turnId") != self.turn or not isinstance(params.get("delta"), str)):
                return
            if self.item != params.get("itemId"):
                self.item = params.get("itemId")
                self.text = ""
            self.text = (self.text + params["delta"])[-3500:]
            if self.timer is None:
                self.timer = threading.Timer(0.3, self.flush)
                self.timer.daemon = True
                self.timer.start()

    def flush(self):
        with self.lock:
            if self.closed or not self.timer:
                return
            self.timer = None
            self.version += 1
            text, version = self.text, self.version
        self.emit("stream", text=text, version=version, turn_id=self.turn)

    def close(self):
        with self.lock:
            self.closed = True
            self.ready.set()
            self.server = None
            if self.timer:
                self.timer.cancel()


class Reader:
    """Share a read-only App Server between foreground page reads; release it when idle."""
    def __init__(self, private=False):
        self.private = private
        self.lock = threading.Lock()
        self.session = self.timer = None

    def _close(self):
        if self.session:
            self.session.__exit__(None, None, None)
            self.session = None

    def _idle(self):
        with self.lock:
            if self.timer is threading.current_thread():
                self._close()

    @contextmanager
    def open(self):
        with self.lock:
            if self.timer:
                self.timer.cancel()
            if self.session and not self.server.is_ready():
                self._close()
            if not self.session:
                session = (project_server(local_access=True, new_chat=True) if self.private
                           else project_server(local_access=True))
                self.server = session.__enter__()
                self.session = session
            try:
                yield self.server
            finally:
                self.timer = threading.Timer(45, self._idle)
                self.timer.daemon = True
                self.timer.start()


class RemoteCodex:
    def __init__(self, composer=None):
        self.composer = composer
        self.reader = Reader()
        self.private_reader = Reader(private=True)
        self.index = CatalogIndex(Reader(), lambda: ProjectRoots(projects().path.with_name("voice_project_roots.json")))
        self.dot_badge = DotBadge()
        self.catalogs = OrderedDict()
        self.native_proofs = OrderedDict()
        self.lock = threading.Lock()
        self.sent = {}
        self.delivering = set()
        self.read_slots = threading.BoundedSemaphore(4)
        self.write_slots = threading.BoundedSemaphore(6)
        self.steer_slots = threading.BoundedSemaphore(6)
        self.streams = {}
        self.changed = threading.Condition(self.lock)

    def _include_private_chats(self, rows, sidebar, active):
        # Do not publish internal runs from the same store, even on older servers
        # which ignore the originators filter. The phone never chooses the store.
        ids = mobile_chat_ids(private_home())
        if not ids:
            return
        private = []
        known = {c.thread for c in rows}
        with self.private_reader.open() as server:
            for offset in range(0, len(ids), 50):
                require(active(), "project_access_revoked")
                batch = ids[offset:offset + 50]
                page = server._request("thread/list", dict(archived=False, limit=len(batch),
                    useStateDbOnly=True, modelProviders=[], includedThreadIds=batch), 15)
                for row in page["data"]:
                    if row.get("id") not in batch or row.get("originator") != "galaxyssi-remote-chat":
                        continue
                    chat = replace(Conversation.from_row(row, False), private_chat=True)
                    require(chat.thread not in known, "project_changed")
                    known.add(chat.thread)
                    sidebar.observe(row, (page.get("readStates") or {}).get(chat.thread))
                    private.append(chat)
        if private:
            rows.extend(private)
            rows.sort(key=sidebar.order)

    def receive(self, route, pairing, request, publish, active):
        sid, rid = request.get("session_id"), request.get("request_id")
        if not all(isinstance(i, str) and re.fullmatch("[a-f0-9]{32}", i) for i in (sid, rid)):
            return
        thread = request.get("thread", "")
        if not isinstance(thread, str) or len(thread) > 64:
            return

        def emit(op, **fields):
            if active():
                publish(dict(type="codex_remote_event", session_id=sid, request_id=rid,
                             thread=thread, op=op, client_route_id=route, **fields))

        write = request.get("op") in ("send", "create", "dot_send", "steer")
        identity = (route, pairing, rid)
        slots = self.write_slots if write else self.read_slots
        if request.get("op") == "steer":
            slots = self.steer_slots
        with self.lock:
            if write and (identity in self.delivering or
                          time.monotonic() - self.sent.get(identity, float("-inf")) < 300):
                return
            admitted = slots.acquire(blocking=False)
            if write and admitted:
                self.delivering.add(identity)
        if not admitted:
            emit("error", code="project_busy")
            return

        def work():
            try:
                self.handle(route, pairing, request, emit, active)
            except ProjectStop as exc:
                emit("error", code=str(exc))
            except Exception:
                emit("error", code="project_unconfirmed" if write else "project_unavailable")
            finally:
                if write:
                    with self.lock:
                        self.delivering.discard(identity)
                        self.changed.notify_all()
                slots.release()

        threading.Thread(target=work, daemon=True, name="remote-codex").start()

    def handle(self, route, pairing, request, emit, active):
        op, sid, rid = request["op"], request["session_id"], request["request_id"]
        owner = (route, pairing, sid)
        require(active(), "project_access_revoked")
        indexed = request.get("sidebar_version") == 3
        initial = not request.get("catalog")
        if op == "list" and (initial or (indexed and request.get("offset", 0) == 0)):
            if indexed:
                rows, roots, sidebar = self.index.get(active)
            else:
                with self.reader.open() as server:
                    roots = ProjectRoots(projects().path.with_name("voice_project_roots.json"))
                    sidebar = Sidebar(server, active)
                    rows = [c.located(roots) for c in inventory(server, active, all_providers=True,
                                                              observe=sidebar.observe)]
                    rows.sort(key=sidebar.order)
            self._include_private_chats(rows, sidebar, active)
            # Newly completed threads may not be in the warmed snapshot yet.
            focus = request.get("focus_thread")
            if (indexed and isinstance(focus, str) and re.fullmatch("[0-9a-f-]{36}", focus)
                    and not any(c.thread == focus for c in rows)):
                with self.reader.open() as server:
                    page = server._request("thread/list", dict(includedThreadIds=[focus], limit=1,
                        sourceKinds=["cli", "vscode", "appServer"], archived=False,
                        modelProviders=[], useStateDbOnly=True), 8)
                for row in page["data"]:
                    if row.get("id") != focus or row.get("archived"):
                        continue
                    try:
                        chat = Conversation.from_row(row, False).located(roots)
                    except ProjectStop:
                        continue
                    sidebar.observe(row, (page.get("readStates") or {}).get(focus))
                    rows.append(chat)
                    break
            require(active(), "project_access_revoked")
            with self.lock:
                if not initial:
                    require(self.catalogs.get(owner, (None,))[0] == request["catalog"], "project_stale")
                self.catalogs[owner] = (rid if initial else request["catalog"], rows, roots, sidebar)
                self.catalogs.move_to_end(owner)
                if len(self.catalogs) > 24:
                    self.catalogs.popitem(last=False)
        with self.lock:
            catalog, rows, roots, sidebar = self.catalogs.get(owner, (None,) * 4)
        require(catalog and catalog == (request.get("catalog") or rid), "project_stale")
        if op == "list":
            rows = list(sidebar.filter(rows, request.get("view", "all"), request.get("query", "")))
            extra = {}
            if indexed:
                extra["indexing"] = sidebar.indexing
                extra["prefetch"] = 0
                if request.get("view") == "active" and not request.get("query"):
                    rows, extra["prefetch"] = front_page(rows, sidebar)
            start = request.get("offset", 0)
            require(type(start) is int and 0 <= start <= len(rows), "project_invalid")
            folders = sidebar.projects if start == 0 else []
            if indexed and start == 0 and request.get("focus_thread"):
                match = next((c for c in rows if not c.archived and c.thread == request["focus_thread"]), None)
                if match:
                    extra["focus_entry"] = sidebar.entry(match)
            entries = []
            size = len(json.dumps(folders, ensure_ascii=False).encode())
            for chat in rows[start:start + 64]:
                record = sidebar.entry(chat)
                size += len(json.dumps(record, ensure_ascii=False).encode())
                if entries and size > 18000:
                    break
                entries.append(record)
            require(active(), "project_access_revoked")
            emit("list", catalog=catalog, offset=start, total=len(rows), entries=entries,
                 projects=folders, sidebar_version=3 if indexed else 2, dot_history=True,
                 draft_modes_v1=bool(self.composer), **extra,
                 priority=sum(not c.archived and (c.thread in sidebar.pins or bool(sidebar.membership(c)))
                              for c in rows))
            return
        mode = request.get("draft_mode", "phone")
        require(mode in ("phone", "merge", "separate"), "native_draft_mode")
        if mode != "phone":
            require(self.composer and op in ("send", "steer", "dot_send"), "native_draft_mode")
            if op != "dot_send":
                require(any(c.thread == request.get("thread") and not c.private_chat for c in rows),
                        "native_draft_mode")
        # A local receipt, not a turn: never type the question into the native
        # composer, resume a thread or create a new conversation for it.
        if (op in ("send", "create", "dot_send", "steer") and request.get("quota_v1") is True
                and mode == "phone" and quota_question(request.get("text"))):
            require(not request.get("branch_ref"), "project_invalid")
            if op in ("send", "steer") and request.get("thread"):
                selected = next((c for c in rows if c.thread == request.get("thread")), None)
                require(selected and not selected.archived, "project_not_found")
                private = selected.private_chat
            else:
                private = op in ("create", "steer")
                require(request.get("thread", "") == ("" if private else "@dot"), "project_invalid")
            self.claim(route, pairing, rid)
            result = read_snapshot(self.private_reader if private else self.reader)
            require(active(), "project_access_revoked")
            emit("limits", snapshot=result)
            return
        if op == "dot_status":
            require(not request.get("thread"), "project_invalid")
            count = self.dot_badge.read()
            require(active(), "project_access_revoked")
            emit("dot_status", unread=count)
            return
        if op in ("dot_history", "dot_send"):
            require(request.get("thread") == "@dot" and not request.get("branch_ref"), "project_invalid")
            def live():
                with self.lock:
                    current = self.catalogs.get(owner, (None,))[0]
                return current == catalog and active()

            if op == "dot_send":
                goal, target = request.get("text"), request.get("dot_target")
                require(self.composer and isinstance(goal, str) and goal.strip() and len(goal) <= 16000
                        and isinstance(target, str) and re.fullmatch(r"[0-9a-f]{64}", target)
                        and not request.get("activate"), "project_invalid")
                self.claim(route, pairing, rid)
                require(projects().claim_remote(route, pairing, rid), "project_unconfirmed")
                require(live(), "project_access_revoked")
                emit("received")
                result = send_dot(self.composer, (route, pairing), target, goal, live,
                                  reopen=request.get("reopen") is True, mode=mode)
                require(live(), "project_unconfirmed")
                emit("dot_sent", **result)
                return
            pull = request.get("pull") is True
            if request.get("activate") is True or pull:
                require((pull and self.composer and not request.get("activate"))
                        or (not pull and not request.get("before")), "project_invalid")
                self.claim(route, pairing, rid)
            if pull:
                with self.composer.lock:
                    require(live(), "project_access_revoked")
                    result = dot_history(request, live, composer=self.composer, owner=(route, pairing))
            else:
                result = dot_history(request, live, composer=self.composer, owner=(route, pairing))
            require(active(), "project_access_revoked")
            with self.lock:
                require(self.catalogs.get(owner, (None,))[0] == catalog, "project_stale")
            for packet in dot_packets(result):
                require(live(), "project_access_revoked")
                emit("dot_history", **packet)
            return
        if op == "create":
            require(not request.get("thread") and not request.get("branch_ref"), "project_invalid")
            self.claim(route, pairing, rid)
            require(active(), "project_access_revoked")
            self.create(rows, sidebar, request.get("text"), emit, active, owner, rid)
            return
        if op == "states":
            ids = request.get("threads")
            recent = request.get("recent") is True
            require(isinstance(ids, list) and (recent or ids or sidebar.indexing) and len(ids) <= 24 and all(isinstance(i, str) for i in ids)
                    and set(ids).issubset({c.thread for c in rows if not c.archived}), "project_invalid")
            if sidebar.indexing:
                self.index.refresh(active)
                if self.index.ready():
                    emit("states", states=[], index_ready=True)
                    return
                if not ids and not recent:
                    emit("states", states=[])
                    return
            private = {c.thread for c in rows if c.private_chat}
            native_ids = [i for i in ids if i not in private]
            private_ids = [i for i in ids if i in private]
            details = request.get("details") is True
            with self.reader.open() as server:
                states = visible_states(server, native_ids, active, details=details) if native_ids else []
                head = sidebar.recent(server, active, roots, rows) if recent else []
            if private_ids:
                with self.private_reader.open() as server:
                    states.extend(visible_states(server, private_ids, active, details=details))
            data = (state_delta(sidebar, request, states, head) if "known" in request
                    else dict(states=states, recent=head))
            require(active(), "project_access_revoked")
            emit("states", **data)
            return
        if op == "steer":
            return self.steer(owner, catalog, rows, request, emit, active)
        chat = next((c for c in rows if c.thread == request.get("thread")), None)
        require(chat, "project_not_found")
        require(op in ("history", "send", "image"), "project_invalid")
        if op == "image":
            saved = sidebar.images.lookup(chat.thread, request.get("image"))
        reader = self.private_reader if chat.private_chat else self.reader
        # Only the native editor owns this thread's execution environment. Its original
        # cwd may no longer exist even while the conversation is open and usable.
        native = (NativeThread(chat.thread, chat.created) if self.composer and not chat.private_chat
                  and not chat.archived and op in ("history", "send") else None)
        proof = None
        verify = request.get("verify_request")
        if (native and op == "history" and isinstance(verify, str) and verify
                and not request.get("cursor") and not request.get("before")):
            with self.lock:
                saved = self.native_proofs.get((owner, chat.thread, verify))
                if saved and time.monotonic() < saved[0]:
                    proof = saved[1]
        with reader.open() as server:
            require(active(), "project_access_revoked")
            row = native.metadata(server._request) if native else chat.read(server)
            if chat.private_chat:
                require(row.get("originator") == "galaxyssi-remote-chat", "project_changed")
            if op == "history":
                head_info = {}
                result = history(server, chat, request, row=row, head_info=head_info, proof=proof,
                                 images=sidebar.images if request.get("rich") is True else None)
            if op == "image":
                image = saved.read(server)
        if op == "image":
            require(active(), "project_access_revoked")
            emit("image", image=request["image"], data=preview(image))
            return
        if op == "history":
            require(active(), "project_access_revoked")
            if (not chat.private_chat and self.composer and request.get("prompt_hint") is True and head_info
                    and not chat.archived and not row.get("archived")):
                result["prompt_hint"] = self.composer.hint(
                    chat.thread, row, server.env, (route, pairing), head_info, active)
            elif self.composer and head_info:
                self.composer.pause_hint((route, pairing))
            require(active(), "project_access_revoked")
            emit("history", **result)
            return
        require(not chat.archived and not row.get("archived"), "project_archived")
        if self.composer:
            self.composer.pause_hint((route, pairing))
        goal = request.get("text")
        require(isinstance(goal, str) and goal.strip() and len(goal) <= 16000, "project_invalid")
        require(not request.get("branch_ref"), "project_stale")
        project = native or Project.identify(row)
        if request.get("interactive") is True:
            # A native turn may have started after the phone's last idle snapshot.
            with self.lock:
                running = next((s for (key, _), s in self.streams.items()
                                if key[:2] == owner[:2] and s.thread == chat.thread and s.turn), None)
            target = running.turn if running else None
            if not running and native:
                _, tip, state, _ = self.composer._read(reader, project)
                require(state not in ("approval", "input"), "steer_unavailable")
                if state == "running":
                    target = tip.get("id")
                    require(target, "steer_stale")
            if target:
                return self.steer(owner, catalog, rows, dict(request, expected_turn=target), emit, active)
        require(active(), "project_access_revoked")
        self.claim(route, pairing, rid)
        peer = VoiceOwner(route, pairing, hashlib.sha256(sid.encode()).hexdigest())
        registry = projects()
        require(registry.claim_remote(route, pairing, rid), "project_unconfirmed")
        ticket = registry.continuation_ticket(peer, rid, goal, project)
        require(ticket, "project_busy")
        if request.get("receipt") is True:
            emit("received")
        stream = ReplyStream(chat, emit)
        self.track(owner, rid, stream)

        def remember(proof):
            # A read-only receipt, never a capability to retry a write. Keep no prompt or reply.
            with self.lock:
                self.native_proofs[owner, chat.thread, rid] = (time.monotonic() + 300, proof)
                while len(self.native_proofs) > 128:
                    self.native_proofs.popitem(last=False)

        def dispatch(authorize, started, queued):
            return self.composer.send(self.reader, project, goal, stream, authorize, started, queued, remember,
                                      mode=mode)

        try:
            answer = registry.execute(route=route, pairing=pairing, conversation=sid,
                ticket=ticket, proposal=rid, goal=goal, active=active, started=lambda: emit("running", turn_id=stream.turn),
                waiting=lambda _: self.waiting(request, emit), checkpoint=stream.checkpoint, remote_stream=stream,
                native_dispatch=dispatch if native else None,
                private_chat=chat.private_chat)
        except ProjectStop:
            raise
        except Exception:
            if not stream.submitting:
                raise ProjectStop("project_preflight") from None
            raise
        finally:
            self.untrack(owner, rid, stream)
        emit("done", text=answer[-3500:], turn_id=stream.turn)

    @staticmethod
    def waiting(request, emit):
        if request.get("interactive") is True:
            raise ProjectStop("steer_unavailable")
        emit("queued")

    def track(self, owner, rid, stream):
        with self.changed:
            self.streams[owner, rid] = stream
            self.changed.notify_all()

    def untrack(self, owner, rid, stream):
        stream.close()
        with self.changed:
            self.streams.pop((owner, rid), None)
            self.changed.notify_all()

    def steer(self, owner, catalog, rows, request, emit, active):
        """Deliver to the running writer, outside the FIFO held by its original task."""
        route, pairing, _ = owner
        rid, goal = request["request_id"], request.get("text")
        thread = request.get("thread", "")
        parent = request.get("parent_request", "")
        expected = request.get("expected_turn", "")
        require(isinstance(goal, str) and goal.strip() and len(goal) <= 16000
                and not request.get("branch_ref") and isinstance(expected, str)
                and isinstance(parent, str) and parent != rid, "project_invalid")

        def authorize():
            require(active(), "project_access_revoked")
            with self.lock:
                require(self.catalogs.get(owner, (None,))[0] == catalog, "project_stale")

        authorize()
        self.claim(route, pairing, rid)
        require(projects().claim_remote(route, pairing, rid), "project_unconfirmed")
        emit("received")
        if parent:
            # An immediate follow-up can overtake the first writer's preflight.
            with self.changed:
                key = (owner, parent)
                self.changed.wait_for(lambda: key in self.streams or
                                      (route, pairing, parent) not in self.delivering, timeout=12)
                stream = self.streams.get(key)
            require(stream and (not thread or thread == stream.thread), "steer_stale")
            require(stream.ready.wait(32), "steer_unavailable")
            require(not stream.closed and stream.turn and (not expected or expected == stream.turn), "steer_stale")
            thread, expected = stream.thread, stream.turn
        else:
            require(thread and expected, "steer_stale")
            with self.lock:
                stream = next((s for (key, _), s in self.streams.items() if key[:2] == owner[:2]
                               and s.thread == thread and s.turn == expected), None)
        chat = next((c for c in rows if c.thread == thread), None)
        require(chat and not chat.archived, "project_not_found")
        authorize()
        if stream is not None:
            require(not stream.closed and stream.turn == expected, "steer_stale")
        if stream and stream.server is not None:
            require(request.get("draft_mode", "phone") == "phone", "native_draft_mode")
            with stream.steering:
                server = stream.server
                require(server and not stream.closed and stream.turn == expected, "steer_stale")
                steer_turn(server._request, thread, expected, goal, authorize)
        else:
            require(self.composer and not chat.private_chat, "steer_unavailable")
            self.composer.steer(self.reader, NativeThread(thread, chat.created), expected, goal, authorize,
                                mode=request.get("draft_mode", "phone"))
        authorize()
        emit("steered", turn_id=expected)

    def claim(self, route, pairing, rid):
        with self.lock:
            now = time.monotonic()
            self.sent = {k: t for k, t in self.sent.items() if now - t < 300}
            key = (route, pairing, rid)
            require(key not in self.sent, "project_unconfirmed")
            self.sent[key] = now

    def create(self, rows, sidebar, goal, emit, active, owner, rid):
        require(isinstance(goal, str) and goal.strip() and len(goal) <= 16000, "project_invalid")

        def authorize():
            require(active(), "project_access_revoked")

        with project_server(local_access=True, new_chat=True) as server:
            authorize()
            # Never run new conversations in the packaged backend or in an existing checkout.
            home = Path(server.env.get("USERPROFILE") or server.env.get("HOME") or Path.home())
            cwd = home / "Documents" / "GalaxySSI" / time.strftime("%Y-%m-%d") / ("chat-" + uuid.uuid4().hex[:12])
            cwd.mkdir(parents=True, exist_ok=False)
            row = server._request("thread/start", dict(cwd=str(cwd), ephemeral=False), 30)["thread"]
            project = Project.identify(row)
            require(Path(project.cwd) == cwd and row.get("originator") == "galaxyssi-remote-chat", "project_changed")
            authorize()
            name = _label(goal)[:60] or "New chat"
            server._request("thread/name/set", dict(threadId=project.thread, name=name), 10)
            chat = replace(Conversation.from_row(dict(row, name=name), False), private_chat=True)
            with self.lock:
                rows.append(chat)
            entry = sidebar.entry(chat)

            def publish(op, **fields):
                emit(op, created=entry, **fields)

            stream = server.remote_stream = ReplyStream(chat, publish)
            self.track(owner, rid, stream)
            try:
                publish("created")
                answer = continue_project(server, project, goal, authorize,
                    lambda: publish("running", turn_id=stream.turn),
                    checkpoint=lambda _, __, turn: stream.checkpoint(dict(turn=turn)), just_created=True)
                publish("done", text=answer[-3500:], turn_id=stream.turn)
            finally:
                self.untrack(owner, rid, stream)


remote = RemoteCodex(NativeComposer(listener=submit_if_listening) if os.name == "nt" else None)

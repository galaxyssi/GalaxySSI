"""Process-local Codex navigation index. No prompts, bodies, image tokens or grants."""
from dataclasses import dataclass
import hashlib
import json
import logging
import threading
import time

from codex_voice_project import ProjectStop, require
from remote_codex_sidebar import Sidebar
from voice_project_catalog import Conversation, inventory

log = logging.getLogger(__name__)


def _revision(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True, ensure_ascii=False).encode()).hexdigest()[:24]


def state_delta(sidebar, request, states, recent):
    known = request.get("known")
    require(isinstance(known, dict) and len(known) <= 24, "project_invalid")
    changes = []
    for row in states:
        if request.get("details") is True:
            token = row["state_rev"] = _revision(row)
        else:
            token = row["state"]
        if known.get(row["thread"]) != token:
            changes.append(row)
    result = dict(states=changes)
    if request.get("recent") is True:
        current = {row["thread"]: _revision(row) for row in recent}
        # Suppress entries only against a revision echoed by the phone. Losing
        # a packet must never make the next request assume it was delivered.
        previous = sidebar.recent_versions
        if request.get("recent_rev") != _revision(previous):
            previous = {}
        result["recent"] = [r for r in recent if previous.get(r["thread"]) != current[r["thread"]]]
        result["recent_rev"] = _revision(current)
        sidebar.recent_versions = current
    return result


@dataclass(frozen=True)
class Snapshot:
    rows: tuple
    roots: object
    sidebar: Sidebar

    def session(self):
        return list(self.rows), self.roots, self.sidebar.for_session()


def front_page(rows, sidebar):
    """Keep every pin and reserve space for recents even with thousands of project threads."""
    pinned, projects, recent, rest = [], [], [], []
    for chat in rows:
        if chat.thread in sidebar.pins:
            pinned.append(chat)
        elif sidebar.membership(chat):
            (projects if len(projects) < 24 else rest).append(chat)
        else:
            (recent if len(recent) < 30 else rest).append(chat)
    first = pinned + projects + recent
    return first + rest, len(first)


class CatalogIndex:
    """One publisher for the local account. Readers never wait for the full scan."""

    def __init__(self, reader, roots):
        self.reader = reader
        self.roots = roots
        self.condition = threading.Condition()
        self.snapshot = None
        self.building = False
        self.next_refresh = 0
        self.full_at = 0
        self.marks = {}

    def refresh(self, active):
        with self.condition:
            if self.building or time.monotonic() < self.next_refresh:
                return
            self.building = True
        threading.Thread(target=self._update, args=(active,), daemon=True,
                         name="remote-codex-index").start()

    def get(self, active):
        self.refresh(active)
        with self.condition:
            self.condition.wait_for(lambda: self.snapshot is not None or not self.building, timeout=8)
            snapshot = self.snapshot
        require(active(), "project_access_revoked")
        require(snapshot is not None, "project_busy")
        return snapshot.session()

    def ready(self):
        with self.condition:
            return self.snapshot is not None and not self.snapshot.sidebar.indexing

    def _publish(self, rows, roots, sidebar, active):
        ordered = tuple(sorted(rows, key=sidebar.order))
        require(active(), "project_access_revoked")
        with self.condition:
            self.snapshot = Snapshot(ordered, roots, sidebar)
            self.condition.notify_all()

    @staticmethod
    def _page(server, archived, **args):
        return server._request("thread/list", dict(archived=archived, modelProviders=[],
            sourceKinds=["cli", "vscode", "appServer"], useStateDbOnly=True, **args), 20)

    def _preview(self, server, roots, active):
        sidebar = Sidebar(server, active)
        sidebar.indexing = True
        rows = {c.thread: c for c in sidebar.pinned_chats}
        try:
            page = self._page(server, False, sortKey="recency_at", limit=64)
        except RuntimeError:
            # Older App Servers may support only the updated-at sort.
            page = self._page(server, False, sortKey="updated_at", limit=64)
        for row in page["data"]:
            try:
                chat = Conversation.from_row(row, False)
            except ProjectStop:
                continue
            rows[chat.thread] = chat
            sidebar.observe(row, (page.get("readStates") or {}).get(chat.thread))
        self._publish((c.located(roots) for c in rows.values()), roots, sidebar, active)

    def _changes(self, server, previous, sidebar, roots, active):
        # Read through the previous high water mark, including ties. Preserve
        # the immutable snapshot while a changed row moves between sections.
        rows = {c.thread: c for c in previous.rows}
        sidebar.labels = {**previous.sidebar.labels, **sidebar.labels}
        changed = (sidebar.projects != previous.sidebar.projects or sidebar.pins != previous.sidebar.pins
                   or sidebar.roots != previous.sidebar.roots or sidebar.assigned != previous.sidebar.assigned
                   or sidebar.unassigned != previous.sidebar.unassigned)
        for archived in (False, True):
            cursor = None
            seen = set()
            while True:
                require(active(), "project_access_revoked")
                page = self._page(server, archived, sortKey="updated_at", limit=32,
                                  **({"cursor": cursor} if cursor else {}))
                older = False
                for row in page["data"]:
                    if (row.get("updatedAt") or 0) < self.marks.get(archived, 0):
                        older = True
                    try:
                        chat = Conversation.from_row(row, archived)
                    except ProjectStop:
                        continue
                    chat = chat.located(roots)
                    sidebar.observe(row, (page.get("readStates") or {}).get(chat.thread))
                    if (rows.get(chat.thread) != chat or
                            previous.sidebar.labels.get(chat.thread) != sidebar.labels[chat.thread]):
                        rows[chat.thread] = chat
                        changed = True
                cursor = page.get("nextCursor")
                if not cursor or older:
                    break
                require(cursor not in seen, "project_incomplete_index")
                seen.add(cursor)
        return list(rows.values()) if changed else None

    def _update(self, active):
        ok = False
        started = time.monotonic()
        try:
            require(active(), "project_access_revoked")
            with self.reader.open() as server:
                roots = self.roots()
                previous = self.snapshot
                if previous is None:
                    self._preview(server, roots, active)
                    log.info("Codex sidebar preview rows=%d elapsed_ms=%d", len(self.snapshot.rows),
                             (time.monotonic() - started) * 1000)
                sidebar = Sidebar(server, active)
                # Reconcile hard deletions periodically. Regular refreshes only
                # query the updated heads and never restart a running scan.
                full = not previous or previous.sidebar.indexing or time.monotonic() - self.full_at >= 3600
                if full:
                    rows = [c.located(roots) for c in inventory(server, active, all_providers=True,
                                                              observe=sidebar.observe)]
                else:
                    rows = self._changes(server, previous, sidebar, roots, active)
                if rows is not None:
                    self._publish(rows, roots, sidebar, active)
                    self.marks = {a: max((c.updated for c in rows if c.archived == a), default=0)
                                  for a in (False, True)}
                    if full:
                        self.full_at = time.monotonic()
                        log.info("Codex sidebar indexed rows=%d elapsed_ms=%d", len(rows),
                                 (self.full_at - started) * 1000)
                ok = True
        except Exception as error:
            log.warning("Codex index unavailable (%s)", type(error).__name__)
        finally:
            with self.condition:
                self.next_refresh = time.monotonic() + (25 if ok else 2)
                self.building = False
                self.condition.notify_all()

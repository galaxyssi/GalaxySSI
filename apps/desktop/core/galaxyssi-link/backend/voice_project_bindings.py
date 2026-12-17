"""Local-only target selection and single-use phone permissions for Codex continuity."""
from collections import deque
from contextlib import closing
from dataclasses import dataclass
from functools import lru_cache
import hashlib
from pathlib import Path
import secrets
import sqlite3
import threading
import time

from codex_voice_project import (Project, ProjectStop, continue_project, pending_reply, project_directory,
                                 project_server, require, saved_reply)


@dataclass(frozen=True)
class VoiceOwner:
    route: str
    pairing: str
    chat: str


def _label(value):
    return " ".join("".join(c for c in str(value or "") if c.isprintable()).split())[:110]


def eligible_owner(route, pairing, chat):
    from mqtt_bridge import _receipt_binding_for_client
    from pairing_access import grant_binding, has_full_executor
    from pairing_state import get_client

    phone = get_client(route)
    if (not phone or not has_full_executor(phone) or phone.get("revoked_at")
            or _receipt_binding_for_client(phone) != pairing):
        return None
    owner = VoiceOwner(route, pairing + ":" + grant_binding(phone), chat)
    return owner, _label(phone.get("display_name") or phone.get("device_name")) + " / " + chat[:8]


def live_phones():
    from codex_realtime_voice import calls

    with calls.lock:
        peers = [(route, call.binding, call.project_chat) for route, call in calls.calls.items()
                 if call.project_chat and call.handoff and call.expires > time.monotonic()
                 and not call.stopped.is_set() and not call.meeting]
    return dict(item for peer in peers if (item := eligible_owner(*peer)))


class VoiceProjects:
    def __init__(self, path, *, phones=live_phones, server=project_server):
        self.path = Path(path)
        self.phones = phones
        self.server = server
        self.changed = threading.Condition()
        self._options = {}
        self.tickets = {}
        self.queues = {}
        self.states = {}

    def _db(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        db = sqlite3.connect(self.path, isolation_level=None)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("""CREATE TABLE IF NOT EXISTS projects (
            id TEXT PRIMARY KEY, route TEXT, pairing TEXT, chat TEXT, phone TEXT,
            thread TEXT UNIQUE, cwd TEXT, directory_id TEXT, created INTEGER, title TEXT,
            UNIQUE(route, pairing, chat))""")
        db.execute("""CREATE TABLE IF NOT EXISTS document_access (
            project TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE)""")
        return db

    def bindings(self):
        if not self.path.exists():
            return []
        with self.changed, closing(self._db()) as db:
            return [dict(id=row["id"], phone=row["phone"], cwd=row["cwd"], title=row["title"],
                         suffix=row["thread"][-8:], state=self.states.get(row["id"], "idle"),
                         documents=row["project"] is not None, pending=len(self.queues.get(row["thread"], ())))
                    for row in db.execute("SELECT * FROM projects LEFT JOIN document_access ON project=id ORDER BY phone")]

    def _choice(self, value):
        key = secrets.token_hex(16)
        self._options[key] = (time.monotonic() + 300, value)
        return key

    def choices(self, query=""):
        phones = self.phones()
        require(phones, "project_no_phone")
        with self.server() as server:
            response = server._request("thread/list", {
                "archived": False, "limit": 80, "sortKey": "updated_at",
                "sourceKinds": ["cli", "vscode", "appServer"],
                **({"searchTerm": query} if query else {})}, 20)
        with self.changed:
            self._options.clear()
            options = []
            for row in response.get("data", [])[:80]:
                try:
                    project = Project.identify(row)
                except ProjectStop:
                    continue
                title = _label(row.get("name"))
                options.append(dict(choice=self._choice((project, title)), cwd=project.cwd, title=title,
                                    suffix=project.thread[-8:], updated=row.get("updatedAt")))
            return {"phones": [{"choice": self._choice(key), "label": name} for key, name in phones.items()],
                    "projects": options, "more": bool(response.get("nextCursor"))}

    def bind(self, phone, target, *, documents=False):
        # The renderer can only submit opaque choices from this process's current inventory.
        with self.changed:
            deadline, peer = self._options.pop(phone, (0, None))
            expires, selection = self._options.pop(target, (0, None))
        require(isinstance(peer, VoiceOwner) and isinstance(selection, tuple)
                and min(deadline, expires) > time.monotonic(), "project_stale")
        project, title = selection
        with self.server() as server:
            project.check(server._request("thread/read", {"threadId": project.thread, "includeTurns": False}, 20))
        phones = self.phones()
        require(peer in phones, "project_no_phone")
        with self.changed, closing(self._db()) as db:
            require(not self.queues.get(project.thread), "project_in_use")
            key = secrets.token_hex(16)
            try:
                db.execute("BEGIN")
                db.execute("INSERT INTO projects VALUES (?,?,?,?,?,?,?,?,?,?)",
                           (key, peer.route, peer.pairing, peer.chat, phones[peer],
                            project.thread, project.cwd, project.directory_id, project.created, title))
                if documents is True:
                    db.execute("INSERT INTO document_access VALUES (?)", (key,))
                db.commit()
            except sqlite3.IntegrityError:
                raise ProjectStop("project_in_use") from None

    def document_access(self, peer, expected=None):
        """Opaque binding only on the phone. Resolve the actual root again for each native step."""
        if not self.path.exists() or not peer.chat:
            return None
        with self.changed, closing(self._db()) as db:
            row = db.execute("""SELECT id,cwd,directory_id FROM projects JOIN document_access ON project=id
                                WHERE route=? AND pairing=? AND chat=?""",
                             (peer.route, peer.pairing, peer.chat)).fetchone()
        if row is None or (expected is not None and row["id"] != expected):
            return None
        if expected is None:
            return row["id"]
        path = project_directory(row["cwd"])
        info = path.stat()
        require(info.st_ino and f"{info.st_dev}:{info.st_ino}" == row["directory_id"])
        return path

    def revoke(self, key):
        with self.changed, closing(self._db()) as db:
            db.execute("DELETE FROM projects WHERE id=?", (key,))
            self.states.pop(key, None)
            self.tickets = {token: row for token, row in self.tickets.items() if row[1] != key}
            self.changed.notify_all()

    def ticket(self, peer, proposal, goal):
        if not self.path.exists() or not peer.chat:
            return None
        with self.changed, closing(self._db()) as db:
            row = db.execute("SELECT id FROM projects WHERE route=? AND pairing=? AND chat=?",
                             (peer.route, peer.pairing, peer.chat)).fetchone()
            if not row:
                return None
            now = time.monotonic()
            self.tickets = {k: v for k, v in self.tickets.items() if v[0] > now}
            if len(self.tickets) >= 256 or any(v[2:4] == (peer, proposal) for v in self.tickets.values()):
                return None
            ticket = secrets.token_hex(32)
            self.tickets[ticket] = (now + 90, row["id"], peer, proposal, hashlib.sha256(goal.encode()).digest())
            return ticket

    def pinned(self, key, pairing):
        if self.path.exists():
            with self.changed, closing(self._db()) as db:
                row = db.execute("SELECT * FROM projects WHERE id=? AND pairing=?", (key, pairing)).fetchone()
                if row:
                    return Project(row["thread"], row["cwd"], row["directory_id"], row["created"])
        return None

    def recover(self, locator, pairing):
        """No resume, no turn/start. Only an already verified reply from the exact bound thread."""
        project = self.pinned(locator["pin"], pairing)
        require(project)
        with self.server() as server:
            row = project.read(server._request)
            answer = saved_reply(row, locator["turn"], locator["client"], locator["goal_sha256"])
        require(self.pinned(locator["pin"], pairing) == project)
        return answer

    def recover_pending(self, pending, pairing):
        project = self.pinned(pending["pin"], pairing)
        require(project)
        work = {}
        with self.server() as server:
            turn, answer, status = pending_reply(project.read(server._request), pending, work=work)
        require(self.pinned(pending["pin"], pairing) == project)
        locator = {name: pending[name] for name in ("pin", "client", "proposal", "goal_sha256")}
        return dict(locator, turn=turn), answer, work, status

    def execute(self, *, route, pairing, conversation, ticket, proposal, goal, active, started, waiting=None,
                locator=None, work=None, checkpoint=None):
        peer = VoiceOwner(route, pairing, hashlib.sha256(conversation.encode()).hexdigest())
        require(isinstance(goal, str) and goal.strip() == goal and 0 < len(goal) <= 480 and goal.isprintable(),
                "project_stale")
        with self.changed, closing(self._db()) as db:
            grant = self.tickets.get(ticket)
            require(grant and grant[0] > time.monotonic()
                    and grant[2:] == (peer, proposal, hashlib.sha256(goal.encode()).digest()), "project_stale")
            key = grant[1]
            row = db.execute("SELECT * FROM projects WHERE id=?", (key,)).fetchone()
            require(row, "project_stale")
            project = Project(row["thread"], row["cwd"], row["directory_id"], row["created"])
            del self.tickets[ticket]
            fifo = self.queues.setdefault(project.thread, deque())
            fifo.append(ticket)
            self.states.setdefault(key, "queued")
            self.changed.notify_all()

        last_wait = None

        def queued(reason):
            nonlocal last_wait
            if waiting and last_wait != reason:
                last_wait = reason
                waiting(reason)
                self.changed.notify_all()

        def authorize():
            require(active(), "project_stopped")
            with self.changed:
                require(key in self.states, "project_stopped")

        def on_start():
            with self.changed:
                require(key in self.states, "project_unconfirmed")
                self.states[key] = "running"
            started()

        def location(turn_id, message_id):
            return dict(pin=key, turn=turn_id, client=message_id, proposal=proposal,
                        goal_sha256=hashlib.sha256(goal.encode()).hexdigest())

        def stage(message_id, anchor, turn_id):
            checkpoint({**location(turn_id, message_id), **anchor})

        def verified(turn_id, message_id):
            if locator is not None:
                locator.update(location(turn_id, message_id))

        try:
            with self.changed:
                while fifo[0] != ticket:
                    authorize()
                    queued("ahead")
                    self.changed.wait(0.5)
            delay = 2
            while True:
                authorize()
                try:
                    with self.server() as server:
                        return continue_project(server, project, goal, authorize, on_start, verified=verified,
                                                work=work, checkpoint=stage if checkpoint is not None else None)
                except ProjectStop as error:
                    if str(error) not in ("project_busy", "project_occupied"):
                        raise
                    with self.changed:
                        authorize()
                        queued("active" if str(error) == "project_busy" else "occupied")
                        self.states[key] = "waiting"
                        self.changed.notify_all()
                        deadline = time.monotonic() + delay
                        while (remaining := deadline - time.monotonic()) > 0:
                            self.changed.wait(min(remaining, 0.5))
                            authorize()
                        delay = min(delay * 2, 20)
        finally:
            with self.changed:
                head = fifo[0] == ticket
                fifo.remove(ticket)
                if not fifo:
                    self.queues.pop(project.thread, None)
                    self.states.pop(key, None)
                elif head and key in self.states:
                    self.states[key] = "queued"
                self.changed.notify_all()


@lru_cache(maxsize=1)
def projects():
    from pairing_state import DATA_DIR
    return VoiceProjects(Path(DATA_DIR) / "voice_projects.sqlite3")

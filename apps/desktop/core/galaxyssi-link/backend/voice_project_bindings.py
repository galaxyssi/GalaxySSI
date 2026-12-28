"""Local-only target selection and single-use phone permissions for Codex continuity."""
from collections import deque
from contextlib import closing
from dataclasses import dataclass
from functools import lru_cache
import hashlib
import json
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time
import unicodedata

from codex_voice_project import (NativeThread, Project, ProjectStop, continue_project, pending_reply, project_directory,
                                 project_server, require, saved_reply)


@dataclass(frozen=True)
class VoiceOwner:
    route: str
    pairing: str
    chat: str


def _label(value):
    return " ".join("".join(c for c in str(value or "") if c.isprintable()).split())[:110]


def _spoken(value):
    value = unicodedata.normalize("NFKC", value).casefold()
    value = re.sub(r"第?([一二三四五六七八九十]|\d+)号", lambda m:
                   m[1] if m[1].isdigit() else str("零一二三四五六七八九十".index(m[1])), value)
    return "".join(c for c in value if c.isalnum())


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
        if db.execute("PRAGMA user_version").fetchone()[0] < 5:
            # SQLite cannot drop the old single-chat UNIQUE constraint in place.
            try:
                db.execute("BEGIN IMMEDIATE")
                old = db.execute("PRAGMA table_info(projects)").fetchall()
                if old and "alias" not in {r["name"] for r in old}:
                    grants = db.execute("SELECT project FROM document_access").fetchall()
                    db.execute("DROP TABLE document_access")
                    db.execute("ALTER TABLE projects RENAME TO single_projects")
                else:
                    old = None
                db.execute("""CREATE TABLE IF NOT EXISTS projects (
                    id TEXT PRIMARY KEY, route TEXT, pairing TEXT, chat TEXT, phone TEXT,
                    thread TEXT UNIQUE, cwd TEXT, directory_id TEXT, created INTEGER, title TEXT,
                    alias TEXT NOT NULL DEFAULT '')""")
                db.execute("""CREATE TABLE IF NOT EXISTS document_access (
                    project TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE)""")
                if old:
                    db.execute("INSERT INTO projects SELECT *, '' FROM single_projects")
                    db.execute("DROP TABLE single_projects")
                    db.executemany("INSERT INTO document_access VALUES (?)", grants)
                db.execute("""CREATE TABLE IF NOT EXISTS local_access (
                    project TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE)""")
                # Receipt recovery needs an exact destination, not a permanent access grant.
                db.execute("""CREATE TABLE IF NOT EXISTS voice_receipt_targets (
                    id TEXT PRIMARY KEY, pairing TEXT, thread TEXT, cwd TEXT, directory_id TEXT, created INTEGER)""")
                if "previous_cwd" not in {r["name"] for r in db.execute("PRAGMA table_info(voice_receipt_targets)")}:
                    db.execute("ALTER TABLE voice_receipt_targets ADD COLUMN previous_cwd TEXT")
                db.execute("PRAGMA user_version=5")
                db.commit()
            except Exception:
                db.rollback()
                db.close()
                raise
        return db

    def bindings(self):
        if not self.path.exists():
            return []
        with self.changed, closing(self._db()) as db:
            return [dict(id=row["id"], phone=row["phone"], cwd=row["cwd"], title=row["title"], alias=row["alias"],
                         suffix=row["thread"][-8:], state=self.states.get(row["id"], "idle"),
                         documents=bool(row["docs"]), local_access=bool(row["native"]),
                         pending=len(self.queues.get(row["thread"], ())))
                    for row in db.execute("""SELECT *, id IN (SELECT project FROM document_access) AS docs,
                        id IN (SELECT project FROM local_access) AS native FROM projects ORDER BY phone""")]

    def _choice(self, value):
        key = secrets.token_hex(16)
        self._options[key] = (time.monotonic() + 300, value)
        return key

    def choices(self, query=""):
        phones = self.phones()
        require(phones, "project_no_phone")
        with self.server() as server:
            response = server._request("thread/list", {
                "archived": False, "limit": 80, "sortKey": "updated_at", "useStateDbOnly": True,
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

    def bind(self, phone, target, *, documents=False, alias="", local_access=False):
        # The renderer can only submit opaque choices from this process's current inventory.
        with self.changed:
            deadline, peer = self._options.pop(phone, (0, None))
            expires, selection = self._options.pop(target, (0, None))
        require(isinstance(peer, VoiceOwner) and isinstance(selection, tuple)
                and min(deadline, expires) > time.monotonic(), "project_stale")
        project, title = selection
        alias = alias.strip()
        require(not alias or len(alias) <= 40 and alias.isprintable() and _spoken(alias), "project_alias")
        with self.server() as server:
            project.check(server._request("thread/read", {"threadId": project.thread, "includeTurns": False}, 20))
        phones = self.phones()
        require(peer in phones, "project_no_phone")
        with self.changed, closing(self._db()) as db:
            require(not self.queues.get(project.thread), "project_in_use")
            key = secrets.token_hex(16)
            try:
                db.execute("BEGIN IMMEDIATE")
                existing = self._owned(db, peer)
                if alias:
                    require(all(_spoken(alias) not in (_spoken(r["alias"]), _spoken(r["title"]))
                                for r in existing), "project_alias")
                # Document search has no thread selector. Never silently widen its scope.
                if documents:
                    require(not any(r["documents"] for r in existing), "project_documents_in_use")
                db.execute("INSERT INTO projects VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                           (key, peer.route, peer.pairing, peer.chat, phones[peer],
                            project.thread, project.cwd, project.directory_id, project.created, title, alias))
                if documents is True:
                    db.execute("INSERT INTO document_access VALUES (?)", (key,))
                if local_access is True:
                    db.execute("INSERT INTO local_access VALUES (?)", (key,))
                db.commit()
            except sqlite3.IntegrityError:
                raise ProjectStop("project_in_use") from None

    @staticmethod
    def _owned(db, peer):
        return db.execute("""SELECT p.*, d.project IS NOT NULL AS documents FROM projects p
            LEFT JOIN document_access d ON p.id=d.project WHERE route=? AND pairing=? AND chat=?
            ORDER BY p.rowid""", (peer.route, peer.pairing, peer.chat)).fetchall()

    def targets(self, peer):
        if not self.path.exists() or not peer.chat:
            return []
        with self.changed, closing(self._db()) as db:
            return [dict(key=r["id"], alias=r["alias"], title=r["title"], suffix=r["thread"][-8:],
                         folder=Path(r["cwd"]).name, state=self.states.get(r["id"], "linked"),
                         pending=len(self.queues.get(r["thread"], ()))) for r in self._owned(db, peer)]

    def select(self, peer, target, *, focus=None):
        rows = self.targets(peer)
        require(rows, "project_not_linked")
        name = _spoken(target)
        if target.strip():
            require(name, "project_not_linked")
            exact = [r for r in rows if name in {_spoken(r[f]) for f in ("alias", "title", "suffix")}]
            if name.isdigit():
                exact = [r for r in rows if r in exact or re.search(r"[#＃]\s*" + re.escape(name) + r"$", r["title"])]
            rows = exact or [r for r in rows if name == _spoken(r["folder"])]
        elif focus:
            rows = [r for r in rows if r["key"] == focus]
        require(rows, "project_not_linked")
        require(len(rows) == 1, "project_ambiguous")
        return rows[0]

    def latest(self, peer, key):
        # Do not resume, steer, subscribe to or write a turn when the caller asks for status.
        project = self.pinned(key, peer.pairing)
        require(project and any(r["key"] == key for r in self.targets(peer)), "project_stale")
        with self.server() as server:
            row = project.check(server._request("thread/read", {"threadId": project.thread, "includeTurns": False}, 20))
            require(not row.get("archived"), "project_changed")
            turns = server._request("thread/turns/list", {"threadId": project.thread, "limit": 1,
                                    "sortDirection": "desc", "itemsView": "summary"}, 20).get("data")
        require(isinstance(turns, list), "project_unavailable")
        target = next((r for r in self.targets(peer) if r["key"] == key), None)
        require(target and self.pinned(key, peer.pairing) == project, "project_stale")
        turn = turns[0] if turns else {}
        snapshot = {"updated_at": row.get("updatedAt"), "last_turn": turn.get("status", "unknown"),
                    "server_state": (row.get("status") or {}).get("type", "unknown")}
        # A second App Server may see an interrupted persisted turn while the owner is still running.
        snapshot["activity_evidence"] = ("active" if snapshot["server_state"] == "active"
                                         else "last_saved_only")
        if turn.get("status") == "completed":
            text = "\n".join(item["text"] for item in turn.get("items", [])
                             if item.get("type") == "agentMessage" and item.get("phase") in (None, "final_answer")
                             and isinstance(item.get("text"), str))
            if text:
                snapshot.update(last_reply=text[:4000], excerpt=len(text) > 4000)
        return {**target, **snapshot}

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

    def revoke_documents(self, key):
        with self.changed, closing(self._db()) as db:
            db.execute("DELETE FROM document_access WHERE project=?", (key,))

    def revoke(self, key):
        with self.changed, closing(self._db()) as db:
            db.execute("DELETE FROM projects WHERE id=?", (key,))
            self.states.pop(key, None)
            self.tickets = {token: row for token, row in self.tickets.items() if row[1] != key}
            self.changed.notify_all()

    def ticket(self, peer, proposal, goal, *, key=None):
        if not self.path.exists() or not peer.chat:
            return None
        with self.changed, closing(self._db()) as db:
            rows = [row for row in self._owned(db, peer) if key is None or row["id"] == key]
            if len(rows) != 1:
                return None
            row = rows[0]
            return self._issue(peer, proposal, goal, row["id"], None)

    def continuation_ticket(self, peer, proposal, goal, project):
        require(peer.chat and isinstance(project, (Project, NativeThread)), "project_stale")
        if isinstance(project, NativeThread):
            identity = (peer.route, peer.pairing, peer.chat, "native", project.thread, project.created)
        else:
            identity = (peer.route, peer.pairing, peer.chat, project.thread, project.cwd,
                        project.directory_id, project.created, project.previous_cwd)
        key = hashlib.sha256(json.dumps(identity).encode()).hexdigest()[:32]
        with self.changed:
            return self._issue(peer, proposal, goal, key, project)

    def _issue(self, peer, proposal, goal, key, project):
        now = time.monotonic()
        self.tickets = {k: v for k, v in self.tickets.items() if v[0] > now}
        if len(self.tickets) >= 256 or any(v[2:4] == (peer, proposal) for v in self.tickets.values()):
            return None
        ticket = secrets.token_hex(32)
        self.tickets[ticket] = (now + 90, key, peer, proposal, hashlib.sha256(goal.encode()).digest(), project)
        return ticket

    def pinned(self, key, pairing):
        if self.path.exists():
            with self.changed, closing(self._db()) as db:
                row = db.execute("SELECT * FROM projects WHERE id=? AND pairing=?", (key, pairing)).fetchone()
                if not row:
                    row = db.execute("SELECT * FROM voice_receipt_targets WHERE id=? AND pairing=?",
                                     (key, pairing)).fetchone()
                if row:
                    return Project(row["thread"], row["cwd"], row["directory_id"], row["created"],
                                   row["previous_cwd"] if "previous_cwd" in row.keys() else None)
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

    def claim_remote(self, route, pairing, request_id):
        # A delivery may arrive again over the fallback transport, even after a restart.
        token = hashlib.sha256(json.dumps([route, pairing, request_id]).encode()).digest()
        with self.changed, closing(self._db()) as db:
            db.execute("CREATE TABLE IF NOT EXISTS remote_submissions (token BLOB PRIMARY KEY)")
            return db.execute("INSERT OR IGNORE INTO remote_submissions VALUES (?)", (token,)).rowcount == 1

    def execute(self, *, route, pairing, conversation, ticket, proposal, goal, active, started, waiting=None,
                locator=None, work=None, checkpoint=None, remote_stream=None, native_dispatch=None,
                private_chat=False):
        peer = VoiceOwner(route, pairing, hashlib.sha256(conversation.encode()).hexdigest())
        if remote_stream is None:
            require(isinstance(goal, str) and goal.strip() == goal and 0 < len(goal) <= 480 and goal.isprintable(),
                    "project_stale")
        else:
            require(isinstance(goal, str) and goal.strip() and len(goal) <= 16000, "project_invalid")
        with self.changed, closing(self._db()) as db:
            grant = self.tickets.get(ticket)
            require(grant and grant[0] > time.monotonic()
                    and grant[2:5] == (peer, proposal, hashlib.sha256(goal.encode()).digest()), "project_stale")
            key = grant[1]
            project = grant[5]
            if remote_stream is not None:
                require(project and project.thread == remote_stream.thread, "project_stale")
            # A native editor ticket can never become a resumable filesystem grant.
            require((native_dispatch is not None) == isinstance(project, NativeThread), "project_invalid")
            if isinstance(project, NativeThread):
                require(remote_stream is not None and not private_chat, "project_invalid")
            elif project is not None:
                local_access = True
                db.execute("""INSERT OR IGNORE INTO voice_receipt_targets
                           (id,pairing,thread,cwd,directory_id,created,previous_cwd) VALUES (?,?,?,?,?,?,?)""",
                           (key, pairing, project.thread, project.cwd, project.directory_id,
                            project.created, project.previous_cwd))
            else:
                row = db.execute("SELECT * FROM projects WHERE id=?", (key,)).fetchone()
                require(row, "project_stale")
                local_access = bool(db.execute("SELECT 1 FROM local_access WHERE project=?", (key,)).fetchone())
                project = Project(row["thread"], row["cwd"], row["directory_id"], row["created"])
            del self.tickets[ticket]
            fifo = self.queues.setdefault(project.thread, deque())
            fifo.append((ticket, key))
            self.states.setdefault(key, "queued")
            self.changed.notify_all()

        last_wait, last_notice = None, 0

        def queued(reason):
            nonlocal last_wait, last_notice
            if waiting and (last_wait != reason or
                            (remote_stream is not None and time.monotonic() - last_notice >= 15)):
                last_wait = reason
                last_notice = time.monotonic()
                waiting(reason)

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
                while fifo[0][0] != ticket:
                    authorize()
                    queued("ahead")
                    self.changed.wait(0.5)
            if native_dispatch is not None:
                require(remote_stream is not None, "project_invalid")
                authorize()
                # Never fall back to a second writer after handing the command to the desktop.
                return native_dispatch(authorize, on_start, queued)
            delay = 2
            while True:
                authorize()
                try:
                    with (self.server(local_access=True, new_chat=True) if private_chat else
                          self.server(local_access=True) if local_access else self.server()) as server:
                        if remote_stream is not None:
                            server.remote_stream = remote_stream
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
                head = fifo[0][0] == ticket
                fifo.remove((ticket, key))
                if not fifo:
                    self.queues.pop(project.thread, None)
                if not any(owner == key for _, owner in fifo):
                    self.states.pop(key, None)
                if head and fifo and fifo[0][1] in self.states:
                    self.states[fifo[0][1]] = "queued"
                self.changed.notify_all()


@lru_cache(maxsize=1)
def projects():
    from pairing_state import DATA_DIR
    return VoiceProjects(Path(DATA_DIR) / "voice_projects.sqlite3")

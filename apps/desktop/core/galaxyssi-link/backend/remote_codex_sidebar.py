"""Read-only projection of Codex desktop's navigation. Never send paths or state files."""
from copy import copy
import hashlib
import json
from pathlib import Path

from codex_voice_project import ProjectStop, require
from remote_codex_content import ImageIndex
from remote_codex_native import row_fields
from voice_project_bindings import _label
from voice_project_catalog import Conversation
from voice_project_roots import directory


def _pages(server, active, method, **args):
    seen = set()
    while True:
        require(active(), "project_access_revoked")
        page = server._request(method, dict(args, limit=100), 20)
        yield from page["data"]
        cursor = page.get("nextCursor")
        if not cursor:
            break
        require(cursor not in seen, "project_incomplete_index")
        seen.add(cursor)
        args["cursor"] = cursor


def _desktop_assignments(home):
    # Older desktop projects may not yet have migrated their thread memberships.
    if not home:
        return {}, set()
    path = Path(home) / ".codex-global-state.json"
    try:
        if path.stat().st_size > 16 * 1024 * 1024:
            return {}, set()
        state = json.loads(path.read_bytes())
        mappings = state.get("app-server-project-id-by-legacy-project-id-by-host", {})
        aliases = mappings.get("local:" + str(Path(home)), {})
        hosts = state.get("thread-project-membership-host-ids", {})
        assignments = {}
        for thread, value in state.get("thread-project-assignments", {}).items():
            if hosts.get(thread, "local") == "local" and value.get("projectKind") == "local":
                key = value.get("projectId")
                assignments[thread] = aliases.get(key, key)
        return assignments, set(state.get("projectless-thread-ids", []))
    except (OSError, ValueError, TypeError, AttributeError):
        return {}, set()


class Sidebar:
    def __init__(self, server, active):
        self.projects = []
        self.refs = {}
        self.roots = {}
        self.pins = {}
        self.pinned_chats = []
        self.indexing = False
        self.recent_versions = {}
        self.labels = {}
        env = server.env
        home = env.get("USERPROFILE") or env.get("HOME")
        codex_home = env.get("CODEX_HOME") or (Path(home) / ".codex" if home else None)
        self.assigned, self.unassigned = _desktop_assignments(codex_home)
        self.memberships = {}
        self.images = ImageIndex()
        try:
            for project in _pages(server, active, "project/list", sortKey="position"):
                key = project["id"]
                ref = "p" + hashlib.sha256(key.encode()).hexdigest()[:16]
                self.refs[key] = ref
                self.projects.append(dict(ref=ref, name=_label(project["name"])))
                for root in project.get("roots", []):
                    try:
                        self.roots.setdefault(directory(root["path"]), set()).add(ref)
                    except ProjectStop:
                        continue
            sections = _pages(server, active, "threadSection/list")
            pinned = next((s for s in sections if s["name"].casefold() in ("pinned", "置顶")), None)
            if pinned:
                rows = _pages(server, active, "thread/list", sectionId=pinned["id"],
                              sortKey="section_position", sortDirection="asc", modelProviders=[],
                              useStateDbOnly=True, archived=False, sourceKinds=["cli", "vscode", "appServer"])
                for row in rows:
                    try:
                        chat = Conversation.from_row(row, False)
                    except ProjectStop:
                        continue
                    self.pins[chat.thread] = len(self.pins)
                    self.pinned_chats.append(chat)
                    self.observe(row, None)
        except ProjectStop:
            raise
        except RuntimeError as error:
            # Older CLI versions can still supply the flat user history.
            if "-32601" not in str(error) and "unknown method" not in str(error).lower():
                raise

    def observe(self, row, receipt):
        self.labels[row["id"]] = row_fields(row, receipt)

    def for_session(self):
        # Index metadata is shared, but a preview capability must belong to exactly one catalog.
        fork = copy(self)
        fork.images = ImageIndex()
        fork.labels = self.labels.copy()
        fork.memberships = self.memberships.copy()
        fork.recent_versions = {}
        return fork

    def recent(self, server, active, roots, rows):
        # Query the native head instead of rescanning thousands of conversations
        # on each foreground poll. Keep previously issued page offsets stable.
        try:
            result = server._request("thread/list", dict(
                limit=12, archived=False, modelProviders=[], useStateDbOnly=True,
                sourceKinds=["cli", "vscode", "appServer"], sortKey="recency_at"), 8)
        except (TimeoutError, RuntimeError):
            return []
        positions = {c.thread: index for index, c in enumerate(rows)}
        entries = []
        for row in result["data"]:
            require(active(), "project_access_revoked")
            try:
                chat = Conversation.from_row(row, False)
            except ProjectStop:
                continue
            position = positions.get(chat.thread)
            if position is not None:
                existing = rows[position]
                if existing.archived or existing.private_chat or existing.created != chat.created:
                    continue
                if (existing.directory, existing.title, existing.project_id) != (
                        chat.directory, chat.title, chat.project_id):
                    chat = chat.located(roots)
                    rows[position] = chat
                    self.memberships.pop(chat.thread, None)
                else:
                    chat = existing
            else:
                chat = chat.located(roots)
                positions[chat.thread] = len(rows)
                rows.append(chat)
            self.observe(row, (result.get("readStates") or {}).get(chat.thread))
            entries.append(self.entry(chat))
        return entries

    def membership(self, chat):
        if chat.thread not in self.memberships:
            self.memberships[chat.thread] = self._membership(chat)
        return self.memberships[chat.thread]

    def _membership(self, chat):
        # Explicit repository moves are display aliases, never a checkout for execution.
        if chat.root and not chat.checkout:
            refs = self.roots.get(directory(chat.root), set())
            if len(refs) == 1:
                return next(iter(refs))
            # A project may be manually assigned in Codex with no matching root.
            assigned = self.refs.get(chat.project_id or self.assigned.get(chat.thread))
            if assigned and any(p["ref"] == assigned and p["name"] == chat.folder for p in self.projects):
                return assigned
            return ""
        if chat.project_id:
            return self.refs.get(chat.project_id, "")
        if chat.thread in self.assigned:
            return self.refs.get(self.assigned[chat.thread], "")
        if chat.thread in self.unassigned:
            return ""
        # Match a registered project root, never arbitrary leaf directory names.
        for path in (Path(chat.directory), *Path(chat.directory).parents):
            refs = self.roots.get(str(path))
            if refs:
                return next(iter(refs)) if len(refs) == 1 else ""
        return ""

    def entry(self, chat):
        ref = self.membership(chat)
        record = chat.public()
        if chat.private_chat:
            record["private_chat"] = True
        # A branch is display metadata here. Only the voice workflow asks for a checkout.
        record.pop("branch_required", None)
        record.update(self.labels.get(chat.thread, {}))
        fallback = chat.folder if chat.root and not chat.checkout else ""
        record.update(thread=chat.thread, project_ref=ref,
                      folder=next((p["name"] for p in self.projects if p["ref"] == ref), fallback))
        if not chat.archived and chat.thread in self.pins:
            record["pin"] = self.pins[chat.thread]
        return record

    def order(self, chat):
        stamp = self.labels.get(chat.thread, {}).get("updated_at") or chat.updated
        return (chat.archived, self.pins.get(chat.thread, len(self.pins)),
                not self.membership(chat), -stamp, chat.thread)

    def filter(self, rows, view, query):
        require(view in ("active", "archived", "all") and isinstance(query, str) and len(query) <= 500,
                "project_invalid")
        query = query.strip().casefold()
        names = {p["ref"]: p["name"] for p in self.projects}
        for chat in rows:
            if view != "all" and chat.archived != (view == "archived"):
                continue
            if query and not any(query in part.casefold() for part in (
                    chat.thread, self.labels.get(chat.thread, {}).get("title", chat.title),
                    names.get(self.membership(chat), ""),
                    chat.checkout.branch if chat.checkout else "")):
                continue
            yield chat

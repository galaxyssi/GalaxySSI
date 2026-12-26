"""Per-call, metadata-only inventory of existing user Codex conversations."""
from dataclasses import dataclass, replace
import hashlib
from pathlib import Path
import re
from typing import Optional

from codex_voice_project import Project, ProjectStop, require
from voice_project_bindings import _label, _spoken
from voice_project_roots import Checkout, directory


@dataclass(frozen=True)
class Conversation:
    thread: str
    created: int
    directory: str
    title: str
    updated: int
    archived: bool
    root: Optional[str] = None
    checkout: Optional[Checkout] = None
    project_id: Optional[str] = None
    private_chat: bool = False

    @classmethod
    def from_row(cls, row, archived):
        Project.check_identity(row)
        return cls(row["id"], row["createdAt"], directory(row.get("cwd")), _label(row.get("name")),
                   row.get("updatedAt") or row["createdAt"], archived, project_id=row.get("projectId"))

    def located(self, roots):
        root, checkout = roots.find(self.directory, self.title)
        return replace(self, root=root, checkout=checkout) if root else self

    @property
    def folder(self):
        return Path(self.root or self.directory).name

    @property
    def group(self):
        return "p" + hashlib.sha256(directory(self.root or self.directory).encode()).hexdigest()[:10]

    @property
    def suffix(self):
        return self.thread[-8:]

    def public(self):
        data = dict(title=self.title, folder=self.folder, project_ref=self.group, suffix=self.suffix,
                    updated_at=self.updated, archived=self.archived)
        if self.root:
            data.update(branch=self.checkout.branch if self.checkout else None,
                        branch_required=self.checkout is None)
        return data

    def read(self, server):
        row = server._request("thread/read", {"threadId": self.thread, "includeTurns": False}, 20)["thread"]
        current = Conversation.from_row(row, self.archived)
        require((current.thread, current.created, current.directory, current.title) ==
                (self.thread, self.created, self.directory, self.title), "project_changed")
        return row


def inventory(server, allowed, *, all_providers=False, observe=None):
    # Do not stat every directory or retain previews, prompts or absolute paths in tool output.
    rows = {}
    for archived in (False, True):
        seen = set()
        args = {"archived": archived, "limit": 100, "sortKey": "updated_at", "useStateDbOnly": True,
                "sourceKinds": ["cli", "vscode", "appServer"]}
        if all_providers:
            # Omitting the filter would hide threads indexed under a previous provider.
            args["modelProviders"] = []
        while True:
            require(allowed(), "project_access_revoked")
            response = server._request("thread/list", dict(args), 20)
            require(isinstance(response.get("data"), list), "project_unavailable")
            for row in response["data"]:
                try:
                    chat = Conversation.from_row(row, archived)
                except ProjectStop:
                    continue
                if chat.thread not in rows:
                    rows[chat.thread] = chat
                    if observe is not None:
                        observe(row, (response.get("readStates") or {}).get(chat.thread))
            cursor = response.get("nextCursor")
            if not cursor:
                break
            require(isinstance(cursor, str) and cursor not in seen, "project_incomplete_index")
            seen.add(cursor)
            args["cursor"] = cursor
    return sorted(rows.values(), key=lambda c: (c.archived, not c.title, -c.updated, c.thread))


def _number(title):
    match = re.search(r"[#＃]\s*(\d+)$", title)
    return match[1] if match else ""


def _match(rows, target):
    name = _spoken(target)
    require(name, "project_invalid")
    exact = [c for c in rows if name == c.suffix or c.title and
             (name == _spoken(c.title) or name == _number(c.title))]
    if exact:
        return exact
    # A spoken short title such as "GalaxySSI 一号" may omit the middle of "GalaxySSI 项目开发 #1".
    numbered = re.fullmatch(r"(.+?\D)(\d+)", name)
    if numbered:
        return [c for c in rows if c.title and _number(c.title) == numbered[2] and
                (_spoken(c.title).startswith(numbered[1]) or _spoken(c.folder) == numbered[1])]
    if name.isdigit():
        return []
    return [c for c in rows if name == _spoken(c.folder) or name in _spoken(c.title)]


def matches(rows, args):
    scope = args.get("scope", "all")
    require(scope in ("all", "active", "archived"), "project_invalid")
    if scope != "all":
        rows = [c for c in rows if c.archived == (scope == "archived")]
    if "project" in args:
        name = _spoken(args["project"])
        require(name, "project_invalid")
        if re.fullmatch("p[0-9a-f]{10}", name):
            rows = [c for c in rows if name == c.group]
        else:
            # Desktop titles can identify a project even when several share the same checkout.
            rows = [c for c in rows if c.title and _spoken(c.title).startswith(name)
                    or name == _spoken(c.folder)]
    if "target" in args:
        rows = _match(rows, args["target"])
    return rows


def listing(rows, page, *, folders=False):
    require(type(page) is int and page >= 1, "project_invalid")
    offset = (page - 1) * 20
    result = {"page": page, "chats": len(rows)}
    if folders:
        groups = {}
        for c in rows:
            group = groups.setdefault(c.group, {"folder": c.folder, "project_ref": c.group,
                                      "count": 0, "recent_titles": [], "updated_at": c.updated})
            group["count"] += 1
            if c.title and len(group["recent_titles"]) < 3:
                group["recent_titles"].append(c.title)
            group["updated_at"] = max(group["updated_at"], c.updated)
        items = list(groups.values())
        result.update(projects=len(items), entries=items[offset:offset+20])
    else:
        items = rows
        result["entries"] = [c.public() for c in rows[offset:offset+20]]
    if offset + 20 < len(items):
        result["next_page"] = page + 1
    return result


def snapshot(server, chat, row):
    turns = server._request("thread/turns/list", {"threadId": chat.thread, "limit": 1,
                            "sortDirection": "desc", "itemsView": "summary"}, 20).get("data")
    require(isinstance(turns, list), "project_unavailable")
    turn = turns[0] if turns else {}
    state = (row.get("status") or {}).get("type", "unknown")
    result = dict(chat.public(), updated_at=row.get("updatedAt", chat.updated),
                  last_turn=turn.get("status", "unknown"), server_state=state,
                  activity_evidence="active" if state == "active" else "last_saved_only")
    if turn.get("status") == "completed":
        text = "\n".join(item["text"] for item in turn.get("items", [])
                         if item.get("type") == "agentMessage" and item.get("phase") in (None, "final_answer")
                         and isinstance(item.get("text"), str))
        if text:
            result.update(last_reply=text[:4000], excerpt=len(text) > 4000)
    return result

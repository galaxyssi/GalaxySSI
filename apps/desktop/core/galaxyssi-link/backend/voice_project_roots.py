"""Local repository moves. A retired path identifies history, never a checkout to run in."""
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

from codex_voice_project import ProjectStop, project_directory, require


def directory(value):
    require(isinstance(value, str) and value and Path(value).is_absolute())
    return os.path.normcase(os.path.normpath(value.removeprefix("\\\\?\\")))


def _git(root, *args):
    try:
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
        return subprocess.run(
            ["git", "-C", str(project_directory(root)), *args], check=True, timeout=12,
            env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)
        ).stdout.decode("utf-8", "strict")
    except (OSError, ValueError, subprocess.SubprocessError):
        raise ProjectStop("project_checkout_unavailable") from None


@dataclass(frozen=True)
class Checkout:
    root: str
    path: str
    branch: str

    def reference(self, thread):
        key = (thread, directory(self.root), directory(self.path), self.branch)
        return hashlib.sha256(json.dumps(key).encode()).hexdigest()[:16]

    def verify(self):
        # Recheck the live worktree, including after waiting behind another turn.
        lines = _git(self.path, "rev-parse", "--path-format=absolute", "--show-toplevel",
                     "--git-common-dir", "--symbolic-full-name", "HEAD").splitlines()
        require(len(lines) == 3 and directory(lines[0]) == directory(self.path)
                and directory(lines[1]) == directory(str(Path(self.root) / ".git"))
                and lines[2] == "refs/heads/" + self.branch, "project_branch_changed")


def _worktrees(root):
    records = _git(root, "worktree", "list", "--porcelain", "-z").split("\0\0")
    result = {}
    for index, record in enumerate(records):
        if not record:
            continue
        fields = dict(field.partition(" ")[::2] for field in record.split("\0"))
        path, ref = fields.get("worktree"), fields.get("branch", "")
        if index == 0:
            require(directory(path) == directory(root), "project_checkout_unavailable")
        if "prunable" in fields or "bare" in fields or not ref.startswith("refs/heads/"):
            continue
        result[directory(path)] = Checkout(root, path, ref[len("refs/heads/"):])
    return result


class ProjectRoots:
    """One catalog snapshot. No mapping of a phone, permission, or thread to a branch."""
    def __init__(self, path):
        self.previous = {}
        self.checkouts = {}
        self.unavailable = set()
        try:
            rules = path.read_text(encoding="utf-8")
        except FileNotFoundError:
            return
        for rule in json.loads(rules):
            key = (directory(rule["previous"]), rule["title"])
            root = rule["root"]
            require(key not in self.previous and directory(root) != key[0], "project_invalid")
            self.previous[key] = root
        for root in set(self.previous.values()):
            try:
                self.checkouts.update(_worktrees(root))
            except ProjectStop:
                # A disconnected drive must not re-enable execution in the obsolete directory.
                self.unavailable.add(root)

    def find(self, cwd, title):
        prefix = re.sub(r"\s*[#＃]\s*\d+$", "", title)
        root = self.previous.get((cwd, prefix))
        if root:
            return root, None
        checkout = self.checkouts.get(cwd)
        return (checkout.root, checkout) if checkout else (None, None)

    def choices(self, chat, query, page):
        require(chat.root and chat.root not in self.unavailable, "project_checkout_unavailable")
        require(type(page) is int and page > 0, "project_invalid")
        options = [c for c in self.checkouts.values() if c.root == chat.root
                   and query.casefold() in c.branch.casefold()]
        offset = (page - 1) * 10
        result = dict(chat.public(), page=page, branches=len(options), entries=[
            {"branch": c.branch, "branch_ref": c.reference(chat.thread)}
            for c in options[offset:offset+10]])
        if offset + 10 < len(options):
            result["next_page"] = page + 1
        return result

    def selected(self, chat, ref):
        require(chat.root not in self.unavailable, "project_checkout_unavailable")
        if chat.checkout:
            require(not ref or ref == chat.checkout.reference(chat.thread), "project_branch_changed")
            return chat.checkout
        if not ref:
            return None
        hits = [c for c in self.checkouts.values() if c.root == chat.root and c.reference(chat.thread) == ref]
        require(len(hits) == 1, "project_branch_changed")
        return hits[0]

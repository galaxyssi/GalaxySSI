"""Public activity, read receipts and conversation-bound image previews."""
from collections import Counter, OrderedDict
from dataclasses import dataclass
import base64
import hashlib
import io
import json
from pathlib import Path

from PIL import Image, ImageOps
from codex_generated_images import MAX_IMAGE_BYTES, _read_image, _image_extension
from codex_voice_project import ProjectStop, require
from remote_codex_native import native_turns, row_fields


def thread_state(row, latest=None, native=None):
    status = row.get("status") or {}
    flags = status.get("activeFlags") or []
    if "waitingOnApproval" in flags:
        return "approval"
    if "waitingOnUserInput" in flags:
        return "input"
    if status.get("type") == "systemError":
        return "failed"
    turn = (latest or {}).get("status")
    if turn == "inProgress" and latest.get("waitingOnUserInput"):
        return "input"
    same_turn = bool(native and native.get("id") and native["id"] == (latest or {}).get("id"))
    if (same_turn and native.get("waitingOnUserInput") and status.get("type") != "idle"
            and turn in ("inProgress", "interrupted") and latest.get("completedAt") is None):
        return "input"
    if status.get("type") == "active" or turn == "inProgress":
        return "running"
    if turn == "interrupted" and latest.get("completedAt") is None:
        # A separate reader synthesizes an interruption for an open desktop
        # turn. Never borrow a previous (or a different) turn's status.
        if same_turn:
            if native["status"] == "inProgress" and status.get("type") != "idle":
                return "running"
            if native.get("completedAt") is not None and native["status"] in ("completed", "interrupted", "failed"):
                return native["status"]
        return "unknown"
    return turn if turn in ("failed", "interrupted", "completed") else ""


def visible_states(server, ids, active, *, details=False):
    result = server._request("thread/list", dict(includedThreadIds=ids, limit=len(ids),
                             archived=False, modelProviders=[], useStateDbOnly=True,
                             sourceKinds=["cli", "vscode", "appServer"]), 12)
    receipts = result.get("readStates") or {}
    native = native_turns(server, ids)
    states = []
    for item in result["data"]:
        key = item["id"]
        if key not in ids:
            continue
        require(active(), "project_access_revoked")
        state = thread_state(item)
        observed = native.get(key)
        if state == "running" and observed and observed.get("waitingOnUserInput"):
            state = thread_state(item, observed)
        elif not state and observed and (item.get("status") or {}).get("type") == "notLoaded":
            if observed["status"] == "inProgress" or (
                type(observed["completedAt"]) is int and observed["completedAt"] >= (item.get("updatedAt") or 0)
            ):
                state = thread_state(item, observed)
        if not state:
            try:
                # An independent App Server often reports notLoaded for a live desktop tab.
                page = server._request("thread/turns/list", dict(threadId=key, limit=1,
                    sortDirection="desc", itemsView="notLoaded"), 5)
                if page.get("data"):
                    state = thread_state(item, page["data"][0], observed)
            except (TimeoutError, RuntimeError):
                state = "unknown"
        record = dict(thread=key, state=state)
        if details:
            record.update(row_fields(item, receipts.get(key)))
        elif key in receipts:
            record["unread"] = bool(receipts[key].get("firstUnread"))
        states.append(record)
    return states


def work_summary(items):
    counts = Counter()
    files = set()
    for item in items:
        kind = item.get("type")
        if kind not in ("commandExecution", "fileChange", "webSearch", "mcpToolCall", "dynamicToolCall"):
            continue
        status = item.get("status")
        if status in ("failed", "error") or item.get("exitCode") not in (None, 0) or item.get("success") is False:
            counts["failed"] += 1
        elif status in ("declined", "interrupted", "cancelled"):
            counts["declined"] += 1
        elif status in ("inProgress", "running"):
            counts["running"] += 1
        elif kind == "webSearch":
            counts["searches"] += 1
        elif status in ("completed", "success"):
            if kind == "commandExecution":
                counts["commands"] += 1
            elif kind == "fileChange":
                files.update(c["path"] for c in item.get("changes", []) if c.get("path"))
            else:
                counts["tools"] += 1
    if files:
        counts["files"] = len(files)
    return json.dumps(counts, separators=(",", ":")) if counts else ""


@dataclass(frozen=True)
class SavedImage:
    thread: str
    turn: str
    item: str
    index: int
    generated: bool
    path: str
    cursor: str
    inline: bool

    def saved_content(self, server):
        # Some CLI builds advertise thread/images/read but only implement full turn pages.
        params = dict(threadId=self.thread, itemsView="full", sortDirection="desc", limit=8)
        if self.cursor:
            params["cursor"] = self.cursor
        turns = server._request("thread/turns/list", params, 20)["data"]
        for turn in turns:
            if turn["id"] != self.turn:
                continue
            for index, item in enumerate(turn.get("items", [])):
                if (item.get("id") or str(index)) != self.item:
                    continue
                if self.generated and item.get("type") == "imageGeneration":
                    return item.get("result")
                if not self.generated and item.get("type") == "userMessage":
                    parts = [c for c in item.get("content", []) if c.get("type") in ("image", "localImage")]
                    if self.index < len(parts):
                        return parts[self.index].get("url")
        raise ProjectStop("image_unavailable")

    def read(self, server):
        home = Path(server.env.get("CODEX_HOME") or
                    Path(server.env.get("USERPROFILE") or server.env.get("HOME") or Path.home()) / ".codex")
        encoded = self.saved_content(server) if self.inline else None
        if not encoded and not self.path:
            try:
                response = server._request("thread/images/read", dict(threadId=self.thread, turnId=self.turn,
                                           itemId=self.item, index=self.index), 15)
                encoded = response.get("result") if self.generated else response.get("url")
            except RuntimeError:
                pass
        if encoded:
            require(isinstance(encoded, str) and (self.generated or encoded.startswith("data:image/")),
                    "image_unavailable")
            return _read_image(dict(result=encoded), self.thread, self.item, home)
        if self.generated:
            return _read_image(dict(savedPath=self.path), self.thread, self.item, home)
        # A localImage in saved history is not permission to read arbitrary local files.
        # Only attachment copies in Codex's own store are eligible for this fallback.
        source = Path(self.path)
        require(source.is_absolute() and source.suffix.lower() in (".png", ".jpg", ".jpeg", ".webp")
                and not source.is_symlink() and source.resolve(strict=True) == source
                and source.is_relative_to(home / "attachments"), "image_unavailable")
        with source.open("rb") as stream:
            return stream.read(MAX_IMAGE_BYTES + 1)


class ImageIndex:
    def __init__(self):
        self.records = OrderedDict()

    def add(self, thread, turn, item, index, generated=False, path="", cursor="", inline=False):
        image = SavedImage(thread, turn, item, index, generated, path or "", cursor, inline)
        key = hashlib.sha256(json.dumps([thread, turn, item, index, generated]).encode()).hexdigest()
        self.records[key] = image
        self.records.move_to_end(key)
        if len(self.records) > 1024:
            self.records.popitem(last=False)
        return key

    def lookup(self, thread, key):
        image = self.records.get(key) if isinstance(key, str) else None
        require(image and image.thread == thread, "image_unavailable")
        return image


def preview(data):
    _image_extension(data)
    with Image.open(io.BytesIO(data)) as src:
        src.thumbnail((1600, 1600), Image.Resampling.LANCZOS)
        image = ImageOps.exif_transpose(src).convert("RGBA")
        rgb = Image.new("RGB", image.size, "white")
        rgb.paste(image, mask=image.getchannel("A"))
        for width, quality in ((1600, 90), (1280, 83), (960, 76), (720, 70), (480, 60)):
            rgb.thumbnail((width, width), Image.Resampling.LANCZOS)
            buffer = io.BytesIO()
            rgb.save(buffer, format="JPEG", quality=quality, optimize=True)
            if buffer.tell() <= 150 * 1024:
                return base64.b64encode(buffer.getvalue()).decode("ascii")
    raise ProjectStop("image_unavailable")

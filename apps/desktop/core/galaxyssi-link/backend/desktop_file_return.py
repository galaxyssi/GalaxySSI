"""Short-lived, task-bound selections for returning a document to its requesting phone."""

import hashlib
import os
import re
import stat
import threading
import uuid
from collections import OrderedDict
from dataclasses import dataclass
from pathlib import Path

from artifact_delivery import ARTIFACT_CHUNK_BYTES, PreparedArtifact, _artifact_uri, _guess_mime_type


MAX_BYTES = 16 * 1024 * 1024
FORMATS = {".pdf", ".txt", ".md", ".csv", ".docx", ".xlsx", ".pptx", ".png", ".jpg", ".jpeg"}
SELECTION_RULES = ("highest_version", "latest_modified")

# Only compare versions within one unambiguous filename family, never a year or a copy number.
_VERSION = re.compile(r"(.+[ ._-])([vV]|[rR][eE][vV]|版本)([0-9]{1,8}(?:\.[0-9]{1,8}){0,3})(\.[a-zA-Z0-9]+)")


def leading_matches(items, rows, rule, partial):
    """Only complete, comparable matches may compete for a phone-side choice."""
    if partial or len(rows) != len(items):
        return []
    matches = [i for i, row in enumerate(rows) if row.get("candidate_id")]
    if rule is None:
        return matches
    ranks = {}
    family = None
    for index in matches:
        item = items[index]
        if rule == "latest_modified":
            stamp = rows[index].get("modified_at")
            if type(stamp) is not int or stamp <= 0:
                return []
            ranks[index] = stamp
        elif rule == "highest_version":
            parsed = _VERSION.fullmatch(item["relative_path"])
            if not parsed:
                return []
            prefix, marker, version, suffix = parsed.groups()
            current = (item["root"], prefix, marker.lower(), suffix.lower())
            if family is not None and current != family:
                return []
            family = current
            parts = tuple(map(int, version.split(".")))
            ranks[index] = parts + (0,) * (4 - len(parts))
        else:
            return []
    best = max(ranks.values(), default=None)
    return [index for index, rank in ranks.items() if rank == best]


def select_match(items, rows, rule, partial):
    winners = leading_matches(items, rows, rule, partial)
    return winners[0] if len(winners) == 1 else -1


@dataclass(frozen=True)
class _PhoneChoice:
    group: str
    keys: frozenset


_PENDING = object()


def _identity(info):
    return (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def _eligible(path, info):
    return (stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and
            not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT and
            0 < info.st_size <= MAX_BYTES and path.suffix.lower() in FORMATS)


class DesktopFileSelections:
    def __init__(self, now):
        self.now = now
        self._items = OrderedDict()
        self._lock = threading.Lock()

    def offer(self, scope, root_id, root, path, info):
        relative = path.relative_to(root).as_posix()
        if (not _eligible(path, info) or len(relative) > 512 or
                any(ord(c) < 32 or c in "\\:\u2028\u2029\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069"
                    for c in relative)):
            return {}
        key = self._register((scope, root_id, root, relative, _identity(info), self.now() + 600), "")
        return {"candidate_id": key}

    def _register(self, selection, digest):
        key = uuid.uuid4().hex
        with self._lock:
            # A checked item cannot be returned until every sibling has been evaluated.
            self._items[key] = (selection, digest, _PENDING if digest else None)
            while len(self._items) > 512:
                self._items.popitem(last=False)
        return key

    def require_comparison(self, output, clue=None):
        """Seal the whole candidate set; only message-derived lookups have a mandatory text clue."""
        rows = output["files"]
        keys = frozenset(row["candidate_id"] for row in rows if "candidate_id" in row)
        with self._lock:
            if (output["truncated"] or output["unreadable"] or output.get("depth_limited")
                    or len(rows) > 4 or len(keys) != len(rows)
                    or not keys.issubset(self._items)):
                for row in rows:
                    self._items.pop(row.pop("candidate_id", None), None)
                return
            if clue is None and len(keys) == 1:
                return
            for key in keys:
                selection, digest, _ = self._items[key]
                self._items[key] = (selection, digest, (keys, clue.casefold() if clue is not None else None))

    def finish_comparison(self, rows, leaders, offer_pick):
        checked = {i: row["candidate_id"] for i, row in enumerate(rows) if "candidate_id" in row}
        eligible = frozenset(checked[i] for i in leaders)
        choice = _PhoneChoice(uuid.uuid4().hex, eligible) if offer_pick and len(eligible) > 1 else None
        with self._lock:
            if any(key not in self._items or self._items[key][2] is not _PENDING or
                   self._items[key][0][-1] <= self.now() for key in checked.values()):
                for key in checked.values():
                    self._items.pop(key, None)
                raise ValueError("Comparison expired")
            for key in checked.values():
                if key not in eligible or (len(eligible) > 1 and not choice):
                    del self._items[key]
                else:
                    selection, digest, _ = self._items[key]
                    self._items[key] = (selection, digest, choice)
        return choice.group if choice else None

    def _snapshot(self, scope, arguments, known_roots, comparison=None, picked_group=None):
        key = arguments["candidate_id"]
        with self._lock:
            item = self._items.get(key)
            if item is None:
                raise ValueError("Selection unavailable")
            selection, expected_digest, requirement = item
            if isinstance(requirement, _PhoneChoice):
                if (comparison is not None or picked_group != requirement.group or
                        not requirement.keys.issubset(self._items)):
                    raise ValueError("Missing or stale phone choice")
            elif picked_group is not None or requirement is _PENDING:
                raise ValueError("Invalid phone choice")
            elif requirement is not None:
                keys, clue = requirement
                if (comparison is None or keys != {row["candidate_id"] for row in comparison["files"]}
                        or (clue is not None and clue not in {
                            term.strip().casefold() for term in comparison["required_terms"]})):
                    raise ValueError("Review all matching files together before returning one")
            owner, folder, root, relative, identity, expires = selection
            if (owner != scope or self.now() >= expires or arguments["root"] != folder or
                    arguments["relative_path"] != relative or arguments["size_bytes"] != identity[2]):
                raise ValueError("Selection mismatch")
            # Consume before reading; retransmission uses the receipt, never reopens a path.
            if isinstance(requirement, _PhoneChoice):
                for sibling in requirement.keys:
                    del self._items[sibling]
            else:
                del self._items[key]
        source = root / relative
        if (folder not in known_roots or Path(known_roots[folder]).expanduser().resolve(strict=True) != root or
                source.resolve(strict=True) != source or _identity(source.lstat()) != identity):
            raise ValueError("File changed")
        with source.open("rb") as stream:
            info = os.fstat(stream.fileno())
            if not _eligible(source, info) or _identity(info) != identity:
                raise ValueError("File changed")
            data = stream.read(info.st_size + 1)
            if len(data) != info.st_size or _identity(os.fstat(stream.fileno())) != identity:
                raise ValueError("File changed")
        digest = hashlib.sha256(data).hexdigest()
        if expected_digest and digest != expected_digest:
            raise ValueError("Reviewed bytes changed")
        return selection, source, data, digest

    def compare(self, scope, arguments, known_roots, inspect, comparison=None, *, offer_pick=False):
        selection, source, data, digest = self._snapshot(scope, arguments, known_roots, comparison)
        evidence = inspect(source.suffix.lower(), data)
        if evidence["status"] == "matches_text" and self.now() < selection[-1]:
            if comparison and (comparison.get("selection") == "latest_modified" or offer_pick):
                # Snapshot metadata validated against the opened file, not a model-supplied timestamp.
                evidence["modified_at"] = selection[4][3] // 1_000_000
            # A new ID binds any subsequent approved return to exactly the checked bytes.
            evidence["candidate_id"] = self._register(selection, digest)
            evidence["sha256"] = digest
        return evidence

    def prepare(self, scope, task_id, arguments, known_roots, *, picked_group=None):
        key = arguments["candidate_id"]
        _, source, data, digest = self._snapshot(scope, arguments, known_roots, picked_group=picked_group)
        name = source.name
        # No source path, original directory or model-supplied destination on the wire.
        relative_name = "return/" + key + "/" + name
        uri = _artifact_uri(task_id, relative_name)
        return PreparedArtifact(
            artifact_id=hashlib.sha256(f"{uri}\0{digest}".encode()).hexdigest(),
            task_id=task_id, name=name, relative_path=relative_name, artifact_uri=uri,
            mime_type=_guess_mime_type(name), size_bytes=len(data), sha256=digest,
            original_size_bytes=len(data), original_sha256=digest,
            chunk_count=(len(data) + ARTIFACT_CHUNK_BYTES - 1) // ARTIFACT_CHUNK_BYTES,
            source_path=source, transport_bytes=data,
        )

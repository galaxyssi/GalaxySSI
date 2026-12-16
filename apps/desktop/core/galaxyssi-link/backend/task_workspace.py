"""Isolated filesystem workspaces for user-initiated Agent tasks."""
from __future__ import annotations

import json
import filecmp
import os
import re
import shutil
import time
import uuid
from pathlib import Path
from pathlib import PurePosixPath
from urllib.parse import unquote, urlparse
from blob_protocol import MAX_FILE_BYTES


BACKEND_DIR = Path(__file__).resolve().parent
DEFAULT_WORKSPACE_ROOT = Path.home() / "GalaxySSI_Workspace"
TASK_SUBDIRECTORIES = ("outputs", "scripts", "downloads", "screenshots", "logs", "temp")
MAX_IMPORTED_ARTIFACT_BYTES = MAX_FILE_BYTES
INTERNAL_ARTIFACT_SUFFIXES = (
    ".idsig",
    ".sig",
    ".sha256",
    ".sha512",
)
MARKDOWN_TARGET = re.compile(r"!?\[[^\]]*\]\(\s*<?([^>\r\n)]+)>?\s*\)")
WINDOWS_ARTIFACT_PATH = re.compile(
    r"/?[A-Za-z]:[\\/][^\r\n<>\"|?*]+?\.[A-Za-z0-9]{1,12}(?=$|[\s>)\],;\uFF0C\u3002])",
    re.IGNORECASE,
)
RELATIVE_ARTIFACT_PATH = re.compile(
    r"(?<![A-Za-z0-9_.-])((?:outputs|downloads|screenshots)[\\/]"
    r"[^\r\n<>\"|?*]+?\.[A-Za-z0-9]{1,12})"
    r"(?=$|[\s>)\],;\"'}\uFF0C\u3002])",
    re.IGNORECASE,
)


def workspace_root() -> Path:
    configured = os.environ.get("GALAXYSSI_WORKSPACE_ROOT", "").strip()
    candidate = Path(configured).expanduser() if configured else DEFAULT_WORKSPACE_ROOT
    candidate = candidate.resolve()
    if _inside_protected_tree(candidate):
        candidate = DEFAULT_WORKSPACE_ROOT.resolve()
    candidate.mkdir(parents=True, exist_ok=True)
    return candidate


def _task_directory(task_id: str) -> tuple[Path, Path]:
    from codex_experiment_registry import registered_workspace
    registered = registered_workspace(task_id)
    if registered is not None:
        return registered.parent, registered
    tasks_root = (workspace_root() / "tasks").resolve()
    return tasks_root, (tasks_root / _safe_component(task_id)).resolve()


def existing_task_workspace(task_id: str) -> Path | None:
    """Resolve an existing task without creating a workspace for text-only requests."""
    if not _safe_component(task_id):
        return None
    tasks_root, directory = _task_directory(task_id)
    if not _is_within(directory, tasks_root):
        raise ValueError("Task workspace escaped the configured workspace root")
    return directory if directory.is_dir() else None


def task_workspace(task_id: str = "", agent_id: str = "") -> Path:
    safe_id = _safe_component(task_id) or f"adhoc-{uuid.uuid4()}"
    tasks_root, directory = _task_directory(task_id if _safe_component(task_id) else safe_id)
    if not _is_within(directory, tasks_root):
        raise ValueError("Task workspace escaped the configured workspace root")
    directory.mkdir(parents=True, exist_ok=True)
    for name in TASK_SUBDIRECTORIES:
        (directory / name).mkdir(exist_ok=True)
    metadata = directory / ".galaxyssi-task.json"
    if not metadata.exists():
        metadata.write_text(
            json.dumps(
                {
                    "task_id": task_id or safe_id,
                    "agent_id": agent_id,
                    "created_at": int(time.time() * 1000),
                },
                ensure_ascii=True,
                indent=2,
            ),
            encoding="utf-8",
        )
    return directory


def cleanup_task_temporary_files(task_ids: list[str] | set[str]) -> list[str]:
    from codex_experiment_registry import registered_workspace
    tasks_root = (workspace_root() / "tasks").resolve()
    cleaned: list[str] = []
    for task_id in task_ids:
        if registered_workspace(task_id) is not None:
            continue
        safe_id = _safe_component(task_id)
        if not safe_id:
            continue
        directory = (tasks_root / safe_id).resolve()
        if not _is_within(directory, tasks_root) or not directory.exists():
            continue
        for name in ("temp", "logs"):
            target = (directory / name).resolve()
            if _is_within(target, directory) and target.exists():
                shutil.rmtree(target, ignore_errors=True)
        cleaned.append(safe_id)
    return cleaned


def cleanup_task_workspace(task_id: str, *, missing_ok: bool = False) -> bool:
    """Remove one GalaxySSI-owned task workspace after phone handoff."""
    from codex_experiment_registry import registered_workspace
    if registered_workspace(task_id) is not None:
        return False  # Private experiment artifacts require explicit host retention decisions.
    safe_id = _safe_component(task_id)
    if not safe_id:
        return False
    tasks_root = (workspace_root() / "tasks").resolve()
    directory = (tasks_root / safe_id).resolve()
    if not _is_within(directory, tasks_root):
        return False
    if not directory.exists():
        return missing_ok
    shutil.rmtree(directory, ignore_errors=True)
    return not directory.exists()


def task_artifact_path(task_id: str, relative_path: str) -> Path | None:
    safe_id = _safe_component(task_id)
    if not safe_id:
        return None
    candidate = PurePosixPath(str(relative_path or "").replace("\\", "/").strip("/"))
    if (
        len(candidate.parts) < 2
        or candidate.parts[0].lower() not in {"outputs", "downloads", "screenshots"}
        or any(part in {"", ".", ".."} for part in candidate.parts)
    ):
        return None
    tasks_root, directory = _task_directory(task_id)
    source = (directory / Path(*candidate.parts)).resolve()
    if (
        not _is_within(directory, tasks_root)
        or not _is_within(source, directory)
        or not source.is_file()
        or source.is_symlink()
    ):
        return None
    return source


def task_artifacts(task_id: str, limit: int = 50) -> list[dict]:
    safe_id = _safe_component(task_id)
    if not safe_id:
        return []
    tasks_root, directory = _task_directory(task_id)
    if not _is_within(directory, tasks_root) or not directory.exists():
        return []
    artifacts: list[dict] = []
    for category in ("outputs", "downloads", "screenshots"):
        category_root = (directory / category).resolve()
        if not _is_within(category_root, directory) or not category_root.exists():
            continue
        for file_path in category_root.rglob("*"):
            if not file_path.is_file() or file_path.is_symlink():
                continue
            relative = file_path.relative_to(directory).as_posix()
            if relative.lower().startswith(("downloads/input/", "downloads/context/")):
                continue
            if not _is_user_visible_artifact(file_path):
                continue
            artifacts.append({
                "name": file_path.name,
                "relative_path": relative,
                "category": category,
                "size": file_path.stat().st_size,
            })
            if len(artifacts) >= max(1, min(limit, 100)):
                return artifacts
    return artifacts


def _is_user_visible_artifact(file_path: Path) -> bool:
    name = file_path.name.lower()
    if name.startswith(".") or name.endswith(INTERNAL_ARTIFACT_SUFFIXES):
        return False
    return not any(part.lower() == "__pycache__" for part in file_path.parts)


def voice_output_files(items: list[dict]) -> list[dict]:
    """Only the declared handoff directory is a return channel, including on replay."""
    result = []
    for item in items:
        if not isinstance(item, dict):
            continue
        path = PurePosixPath(str(item.get("relative_path") or "").replace("\\", "/"))
        if (len(path.parts) > 1 and path.parts[0] == "outputs"
                and not any(part.startswith(".") for part in path.parts)):
            result.append(item)
    return result


def select_reply_artifacts(
    content: str, artifacts: list[dict], task_id: str, *, discover_unlisted: bool = False,
) -> list[dict]:
    """Research summaries select exact files; ordinary unlinked replies keep outputs."""
    from research_delivery import research_summary
    summary = research_summary(content)
    fallback = artifacts if summary is None else []
    if not artifacts and not discover_unlisted:
        return fallback
    if not _safe_component(task_id):
        return fallback
    root = _task_directory(task_id)[1]
    references = _reply_artifact_references(
        content if summary is None else summary, task_id, discover_unlisted=discover_unlisted,
    )
    if not references:
        return fallback
    selected: dict[Path, dict] = {}
    for item in artifacts:
        if not isinstance(item, dict):
            continue
        source = task_artifact_path(task_id, str(item.get("relative_path") or ""))
        if source is not None and source.resolve() in references:
            selected.setdefault(source.resolve(), item)
    if discover_unlisted:
        # Directory inventory is bounded; explicit final links are not inventory entries.
        # Only delivery/persistence callers opt in, never the rich-output renderer.
        for source in references:
            if source in selected:
                continue
            descriptor = _reply_artifact_descriptor(root, source, task_id)
            if descriptor is not None:
                selected[source] = descriptor
    return [selected[source] for source in references if source in selected] or fallback


def _reply_artifact_references(content: str, task_id: str, *, discover_unlisted: bool) -> dict[Path, int]:
    root = _task_directory(task_id)[1]
    references: dict[Path, int] = {}
    for match in MARKDOWN_TARGET.finditer(str(content or "")):
        value = unquote(match.group(1).strip().strip("<>"))
        if not value or value.startswith("#"):
            continue
        try:
            parsed = urlparse(value)
        except ValueError:
            continue
        if parsed.scheme in {"http", "https"}:
            continue
        if parsed.scheme == "galaxyssi-artifact":
            if parsed.netloc != task_id:
                continue
            value = parsed.path.lstrip("/")
        elif parsed.scheme == "file":
            if parsed.netloc not in {"", "localhost"}:
                continue
            value = unquote(parsed.path)
        elif value.startswith("sandbox:"):
            value = value.removeprefix("sandbox:").lstrip("/")
        elif parsed.scheme and not re.match(r"^[A-Za-z]:[\\/]", value):
            continue
        if re.match(r"^/[A-Za-z]:[\\/]", value):
            value = value[1:]
        value = value.replace("\\", "/")
        if value.startswith(("/outputs/", "/downloads/", "/screenshots/")):
            value = value.lstrip("/")
        try:
            candidate = root / value
            if discover_unlisted:
                relative = candidate.relative_to(root)
                if ".." in relative.parts or any(
                    (root / Path(*relative.parts[:index])).is_symlink()
                    for index in range(1, len(relative.parts) + 1)
                ):
                    continue
            candidate = candidate.resolve()
            candidate.relative_to(root)
            references.setdefault(candidate, len(references))
        except (OSError, ValueError):
            continue
    return references


def missing_research_deliverables(content: str, selected: list[dict], task_id: str) -> list[str]:
    from research_delivery import research_summary
    summary = research_summary(content)
    if summary is None or not _safe_component(task_id):
        return []
    root = _task_directory(task_id)[1]
    references = _reply_artifact_references(summary, task_id, discover_unlisted=True)
    delivered = {(root / item["relative_path"]).resolve() for item in selected}
    return [source.relative_to(root).as_posix() for source in references if source not in delivered]


def _reply_artifact_descriptor(root: Path, source: Path, task_id: str) -> dict | None:
    try:
        relative = source.relative_to(root)
        parts = relative.parts
        if len(parts) < 2 or parts[0].lower() not in {"outputs", "downloads", "screenshots"}:
            return None
        if parts[0].lower() == "downloads" and parts[1].lower() in {"input", "context"}:
            return None
        if any(part.startswith(".") for part in parts) or not _is_user_visible_artifact(source):
            return None
        if task_artifact_path(task_id, relative.as_posix()) != source:
            return None
        return {"name": source.name, "relative_path": relative.as_posix(),
                "category": parts[0], "size": source.stat().st_size}
    except (OSError, ValueError):
        return None


def referenced_task_artifact_paths(content: str, limit: int = 20) -> list[Path]:
    """Resolve only existing files inside GalaxySSI-owned task output areas."""
    text = str(content or "")
    candidates = [match.group(1) for match in MARKDOWN_TARGET.finditer(text)]
    candidates.extend(match.group(0) for match in WINDOWS_ARTIFACT_PATH.finditer(text))
    tasks_root = (workspace_root() / "tasks").resolve()
    resolved: list[Path] = []
    seen: set[str] = set()
    for raw in candidates:
        value = unquote(str(raw or "").strip().strip("<>"))
        if value.lower().startswith("file:"):
            parsed = urlparse(value)
            value = unquote(parsed.path or "")
        if re.match(r"^/[A-Za-z]:[\\/]", value):
            value = value[1:]
        try:
            source = Path(value).expanduser().resolve()
            relative = source.relative_to(tasks_root)
        except (OSError, ValueError):
            continue
        if len(relative.parts) < 3:
            continue
        category = relative.parts[1].lower()
        if category not in {"outputs", "downloads", "screenshots"}:
            continue
        if (
            category == "downloads"
            and len(relative.parts) > 2
            and relative.parts[2].lower() in {"input", "context"}
        ):
            continue
        if not source.is_file() or source.is_symlink() or source.stat().st_size > MAX_IMPORTED_ARTIFACT_BYTES:
            continue
        key = str(source).casefold()
        if key in seen:
            continue
        seen.add(key)
        resolved.append(source)
        if len(resolved) >= max(1, min(limit, 50)):
            break
    return resolved


def referenced_relative_artifact_paths(content: str, limit: int = 20) -> list[PurePosixPath]:
    """Extract bounded GalaxySSI-owned relative artifact paths from model output."""
    resolved: list[PurePosixPath] = []
    seen: set[str] = set()
    for match in RELATIVE_ARTIFACT_PATH.finditer(str(content or "")):
        value = str(match.group(1) or "").replace("\\", "/").strip("/")
        candidate = PurePosixPath(value)
        if len(candidate.parts) < 2 or any(part in {"", ".", ".."} for part in candidate.parts):
            continue
        category = candidate.parts[0].lower()
        if category not in {"outputs", "downloads", "screenshots"}:
            continue
        if category == "downloads" and candidate.parts[1].lower() in {"input", "context"}:
            continue
        key = candidate.as_posix().casefold()
        if key in seen:
            continue
        seen.add(key)
        resolved.append(candidate)
        if len(resolved) >= max(1, min(limit, 50)):
            break
    return resolved


def import_referenced_task_artifacts(
    task_id: str,
    content: str,
    limit: int = 20,
    source_task_ids: list[str] | tuple[str, ...] = (),
) -> list[dict]:
    """Copy referenced artifacts from an earlier turn into the current task."""
    current_root = task_workspace(task_id).resolve()
    output_root = (current_root / "outputs").resolve()
    for source in referenced_task_artifact_paths(content, limit=limit):
        if _is_within(source, current_root):
            continue
        _copy_artifact_to_output(source, output_root)

    tasks_root = (workspace_root() / "tasks").resolve()
    safe_sources = list(dict.fromkeys(_safe_component(value) for value in source_task_ids))
    for relative in referenced_relative_artifact_paths(content, limit=limit):
        current_source = (current_root / Path(*relative.parts)).resolve()
        if (
            _is_within(current_source, current_root)
            and current_source.is_file()
            and not current_source.is_symlink()
        ):
            continue
        for safe_source_id in safe_sources:
            if not safe_source_id or safe_source_id == current_root.name:
                continue
            source_root = (tasks_root / safe_source_id).resolve()
            source = (source_root / Path(*relative.parts)).resolve()
            if (
                not _is_within(source_root, tasks_root)
                or not _is_within(source, source_root)
                or not source.is_file()
                or source.is_symlink()
                or source.stat().st_size > MAX_IMPORTED_ARTIFACT_BYTES
            ):
                continue
            _copy_artifact_to_output(source, output_root)
            break
    return task_artifacts(task_id)


def _copy_artifact_to_output(source: Path, output_root: Path) -> Path:
    target = output_root / source.name
    serial = 2
    while target.exists():
        if target.is_file() and filecmp.cmp(target, source, shallow=False):
            return target
        target = output_root / f"{source.stem}-{serial}{source.suffix}"
        serial += 1
    shutil.copy2(source, target)
    return target


def _safe_component(value: str) -> str:
    normalized = re.sub(r"[^A-Za-z0-9._-]+", "-", str(value or "").strip())
    normalized = normalized.strip(".-")[:96]
    return normalized if normalized not in {"", ".", ".."} else ""


def _inside_protected_tree(candidate: Path) -> bool:
    protected = [BACKEND_DIR]
    current = BACKEND_DIR
    for parent in (current, *current.parents):
        if (parent / ".git").exists():
            protected.append(parent.resolve())
            break
    return any(_is_within(candidate, root) for root in protected)


def _is_within(candidate: Path, root: Path) -> bool:
    try:
        candidate.relative_to(root)
        return True
    except ValueError:
        return False

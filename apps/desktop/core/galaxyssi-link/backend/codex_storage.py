"""Storage boundary for GalaxySSI-owned Codex processes, including CLI fallbacks."""

import os
import sqlite3
from contextlib import closing
from pathlib import Path


def private_home(env=None):
    env = os.environ if env is None else env
    profile = Path(env.get("USERPROFILE") or env.get("HOME") or Path.home())
    if env.get("GALAXYSSI_TEST_ROOT"):
        return Path(env["GALAXYSSI_TEST_ROOT"]) / "codex-private"
    return Path(env.get("LOCALAPPDATA") or profile) / "GalaxySSI" / "codex-private"


def private_environment(env):
    """Never inherit the native session database, app-server socket or client identity."""
    target = private_home(env)
    profile = Path(env.get("USERPROFILE") or env.get("HOME") or Path.home())
    native = Path(env.get("CODEX_HOME") or profile / ".codex")
    if not target.is_absolute() or target.resolve() != target:
        raise RuntimeError("Invalid GalaxySSI Codex home")
    for shared in (profile / ".codex", native):
        if target.is_relative_to(shared.resolve()) or shared.resolve().is_relative_to(target):
            raise RuntimeError("Overlapping Codex storage")
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    for child in ("sessions", "archived_sessions", "auth.json", "config.toml", "session_index.jsonl",
                  *(p.name for p in target.glob("state_*.sqlite*"))):
        path = target / child
        if path.is_symlink() or path.resolve() != path or (path.is_file() and path.stat().st_nlink > 1):
            raise RuntimeError("Linked GalaxySSI Codex storage")
    result = {key: value for key, value in env.items() if key.upper() not in {
        "CODEX_HOME", "CODEX_SQLITE_HOME", "CODEX_THREAD_ID", "CODEX_INTERNAL_ORIGINATOR_OVERRIDE",
        "CODEX_APP_SERVER_URL", "CODEX_APP_SERVER_SOCKET", "CODEX_SESSION_ID", "CODEX_LOG_DIR",
    }}
    result.update(CODEX_HOME=str(target), CODEX_SQLITE_HOME=str(target))
    return result


def mobile_chat_ids(home):
    """The local server rejects thread/list.originators even when its schema lists it."""
    db = home / "state_5.sqlite"
    if not db.is_file() or db.resolve() != db:
        return []
    try:
        with closing(sqlite3.connect(db.as_uri() + "?mode=ro", uri=True, timeout=1)) as con:
            return [row[0] for row in con.execute(
                "SELECT id FROM threads WHERE archived=0 AND originator=? ORDER BY updated_at DESC",
                ("galaxyssi-remote-chat",))]
    except sqlite3.Error:
        return []

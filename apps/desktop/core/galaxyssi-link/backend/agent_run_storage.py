"""Shared storage paths and transaction ownership for Desktop Run data."""

from __future__ import annotations

import os
from pathlib import Path
import sqlite3

import runtime_test_isolation  # Select storage before importing a task store.


RUN_KERNEL_DATABASE_NAME = "agent-run-events-v1.sqlite3"


def desktop_state_root() -> Path:
    configured = os.environ.get("GALAXYSSI_STATE_DIR", "").strip()
    return Path(configured) if configured else Path(os.environ.get("APPDATA") or Path.home()) / "GalaxySSI"


def run_kernel_database_path() -> Path:
    return desktop_state_root() / RUN_KERNEL_DATABASE_NAME


def open_run_database_keepalive(path: Path) -> sqlite3.Connection:
    """Keep WAL open without holding a transaction or sharing a worker connection.

    Short-lived worker connections still commit independently. Keeping one idle
    connection avoids a last-connection checkpoint on every progress update;
    SQLite's normal automatic checkpoints and crash recovery remain enabled.
    """
    connection = sqlite3.connect(path, timeout=30.0, isolation_level=None)
    try:
        connection.execute("PRAGMA journal_mode = WAL").fetchone()
        connection.execute("SELECT name FROM sqlite_master LIMIT 1").fetchall()
        return connection
    except BaseException:
        connection.close()
        raise


def require_shared_transaction(connection: sqlite3.Connection, path: Path) -> None:
    if not connection.in_transaction:
        raise ValueError("Run persistence requires an active caller-owned transaction")
    databases = connection.execute("PRAGMA database_list").fetchall()
    main = next((row[2] for row in databases if row[1] == "main"), "")
    if not main or Path(main).resolve() != Path(path).resolve():
        raise ValueError("Run persistence transaction belongs to another database")

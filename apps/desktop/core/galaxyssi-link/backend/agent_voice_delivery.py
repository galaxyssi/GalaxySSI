"""Local performance lab: correlate voice task status with durable phone receipts."""

from contextlib import closing
from datetime import datetime
from pathlib import Path
import sqlite3

from agent_task_recovery_query import IDENTITY_FIELDS, STATUSES, TASK_FIELDS
from agent_task_result_archive import TERMINAL_STATUSES, TaskResultArchive


def recent_voice_tasks(path: Path, archive: TaskResultArchive, window: dict) -> list[dict]:
    start = window["started_at"]
    since = int(datetime.fromisoformat(start).timestamp() * 1000) if start else 0
    until = int(datetime.fromisoformat(window["ended_at"]).timestamp() * 1000)
    # Bound JSON work to the indexed recent activity window. Never load prompts or output chunks.
    try:
        uri = path.resolve().as_uri() + "?mode=ro"
        with closing(sqlite3.connect(uri, uri=True, timeout=0.1)) as db:
            db.row_factory = sqlite3.Row
            rows = db.execute("""
                WITH recent AS (
                    SELECT task_id, source_message_id, status, created_at,
                           CASE WHEN json_valid(payload) THEN payload END AS item
                    FROM agent_tasks ORDER BY updated_at DESC, task_id DESC LIMIT 100
                )
                SELECT task_id, source_message_id, status, created_at,
                       json_extract(item, '$.agent_id') AS agent_id,
                       json_extract(item, '$.client_route_id') AS client_route_id,
                       json_extract(item, '$.client_conversation_id') AS client_conversation_id,
                       json_extract(item, '$.client_turn_id') AS client_turn_id,
                       json_extract(item, '$.contact_id') AS contact_id,
                       CASE WHEN json_type(item, '$.execution_generation') IS NULL THEN 1
                            WHEN json_type(item, '$.execution_generation') = 'integer'
                            THEN json_extract(item, '$.execution_generation') END AS execution_generation
                FROM recent
                WHERE created_at BETWEEN ? AND ? AND created_at > 0
                  AND client_turn_id GLOB 'rtvoice-direct-?*' AND agent_id = 'codex'
                ORDER BY created_at DESC, task_id DESC LIMIT 8
            """, (since, until)).fetchall()
    except (OSError, sqlite3.Error):
        return []

    summaries, requests, terminal = [], [], []
    for row in rows:
        if row["status"] not in STATUSES or type(row["created_at"]) is not int:
            continue
        summary = dict(created_at=row["created_at"], status=row["status"], delivery=None)
        summaries.append(summary)
        if row["status"] in TERMINAL_STATUSES:
            request = {key: row[field] for key, field in zip(IDENTITY_FIELDS, TASK_FIELDS)}
            requests.append(dict(request, execution_generation=row["execution_generation"]))
            terminal.append(summary)
    for summary, state in zip(terminal, archive.receipt_states(requests)):
        summary["delivery"] = {True: "received", False: "pending", None: "unknown"}[state]
    return summaries

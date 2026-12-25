"""Read-only native sidebar, turn and structured input metadata."""
from contextlib import closing
import json
import os
from pathlib import Path
import re
import sqlite3

from voice_project_bindings import _label


REPLY_OPEN = "<send_user_message_question_reply>"
REPLY_CLOSE = "</send_user_message_question_reply>"


def question_replies(text):
    """None means ordinary text. Never display a damaged native reply envelope."""
    raw = text.strip()
    if not raw.startswith(REPLY_OPEN):
        return None
    if not raw.endswith(REPLY_CLOSE):
        return []
    try:
        rows = json.loads(raw[len(REPLY_OPEN):-len(REPLY_CLOSE)])
    except (ValueError, RecursionError):
        return []
    if not isinstance(rows, list):
        return []
    return [r for r in rows if isinstance(r, dict) and isinstance(r.get("answer"), str)]


def public_user_text(text):
    replies = question_replies(text)
    if replies is None:
        return text
    return "\n\n".join(r["answer"] for r in replies if r["answer"].strip())


def display_title(row):
    if name := _label(row.get("name")):
        return name
    # Codex uses the first 80 display characters in unnamed conversation rows.
    # Never keep the source message in the catalog or use the label for routing.
    preview = row.get("preview")
    if not isinstance(preview, str):
        return ""
    short = re.sub(r"(?m)^[ \t]*(?:[-*+] |#{1,6} |>\s?)", "", preview[:2000])
    short = _label(" ".join(short.split()))
    return short if len(short) <= 80 else short[:79] + "\u2026"


def row_fields(row, receipt):
    fields = dict(title=display_title(row),
                  updated_at=row.get("recencyAt") or row.get("updatedAt") or row.get("createdAt"))
    if isinstance(receipt, dict):
        fields["unread"] = bool(receipt.get("firstUnread"))
    return fields


def _has_writer(home, thread):
    # The Windows writer locks byte zero. The file can survive the writer, so
    # existence alone does not prove anything. Never take a competing lock.
    if os.name != "nt" or not re.fullmatch(r"[0-9a-f-]{36}", thread):
        return False
    try:
        with (home / "thread-writer-locks" / (thread + ".lock")).open("rb", buffering=0) as handle:
            try:
                handle.read(1)
            except PermissionError:
                return True
    except OSError:
        pass
    return False


def _waiting_for_input(con, thread, turn):
    # Async questions can coexist with a running turn and no activeFlags.
    # Keep ordinary user text inside SQLite; only structured replies need parsing.
    pending = set()
    tentative = None
    try:
        rows = con.execute("""
            SELECT item_id, item_type,
                CASE WHEN item_type='agentMessage' AND json_extract(item_json,'$.delivery')='async'
                     THEN json_array_length(item_json,'$.questions') END,
                CASE WHEN item_type='userMessage' AND
                          instr(json_extract(item_json,'$.content[0].text'),?)=1
                     THEN json_extract(item_json,'$.content[0].text') END,
                CASE WHEN item_type='userMessage' THEN EXISTS (
                    SELECT 1 FROM json_each(item_json,'$.content')
                    WHERE json_extract(value,'$.type')='text'
                      AND substr(ltrim(json_extract(value,'$.text'),char(9,10,13,32)),1,1) NOT IN ('','<')
                ) END
            FROM thread_items WHERE thread_id=? AND turn_id=?
              AND item_type IN ('userMessage','agentMessage','commandExecution','fileChange',
                                'webSearch','mcpToolCall','dynamicToolCall','imageGeneration')
            ORDER BY rollout_ordinal
        """, (REPLY_OPEN, thread, turn))
        for item, kind, count, reply, ordinary in rows:
            # Free text has no question ID. Only retire a single inferred prompt
            # once Codex produces a subsequent message or starts new work.
            if kind != "userMessage" and tentative is not None:
                pending.discard(tentative)
                tentative = None
            if count:
                pending.update((item, i) for i in range(count))
            if ordinary and reply is None and len(pending) == 1:
                tentative = next(iter(pending))
            if not pending or not isinstance(reply, str):
                continue
            for answer in question_replies(reply) or ():
                try:
                    kind, call, index = json.loads(answer["questionItemId"])
                except (ValueError, KeyError, TypeError, RecursionError):
                    continue
                if kind == "request_user_input_async" and isinstance(call, str) and type(index) is int:
                    pending.discard((call, index))
    except sqlite3.Error:
        # Older installations may have the turn projection but no item index.
        return False
    return bool(pending)


def native_turns(server, ids):
    env = getattr(server, "env", {})
    profile = env.get("USERPROFILE") or env.get("HOME")
    path = env.get("CODEX_HOME") or (Path(profile) / ".codex" if profile else None)
    if not path:
        return {}
    home = Path(path)
    db = home / "thread_history_1.sqlite"
    result = {}
    try:
        with closing(sqlite3.connect(db.as_uri() + "?mode=ro", uri=True, timeout=0.1)) as con:
            con.execute("PRAGMA query_only=ON")
            for thread in ids:
                row = con.execute(
                    "SELECT turn_id,status,started_at,completed_at FROM thread_turns "
                    "WHERE thread_id=? ORDER BY rollout_ordinal DESC LIMIT 1", (thread,)
                ).fetchone()
                if not row:
                    continue
                turn, status, started, finished = row
                if status == "inProgress" and (finished is not None or not _has_writer(home, thread)):
                    continue
                result[thread] = dict(id=turn, status=status, startedAt=started, completedAt=finished)
                if status == "inProgress" and _waiting_for_input(con, thread, turn):
                    result[thread]["waitingOnUserInput"] = True
    except (sqlite3.Error, ValueError, OSError):
        # Other app versions may have no projection, or a different schema.
        return {}
    return result

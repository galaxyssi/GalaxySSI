"""Durable idempotency records for GalaxySSI Link Protocol v1."""
from __future__ import annotations

import hashlib
import json
import logging
import sqlite3
import threading
import time
from pathlib import Path

from pairing_state import DATA_DIR
from secure_state import (
    decrypt_text,
    encrypt_text,
    seal_identifier,
    unseal_identifier,
)

DB_PATH = Path(DATA_DIR) / "galaxyssi_link_delivery.db"
_lock = threading.RLock()
OUTBOUND_RETENTION_SECONDS = 7 * 24 * 60 * 60
OUTBOUND_RETRY_BASE_SECONDS = 5.0
OUTBOUND_RETRY_MAX_SECONDS = 300.0
OUTBOUND_MAX_ATTEMPTS = 6
FILE_RETRY_MAX_SECONDS = 24.0
OUTBOUND_PRIORITY_NORMAL = 50
SECURE_STORAGE_VERSION = "1"
# Bump when this module or either delegated schema initializer gains a migration.
INITIALIZATION_VERSION = "3"
ROUTE_PURPOSE = "link-delivery-route"


def _connect() -> sqlite3.Connection:
    path = Path(DB_PATH)
    path.parent.mkdir(parents=True, exist_ok=True)
    with _lock:
        deadline = time.monotonic() + 10
        while True:
            db = sqlite3.connect(path, timeout=max(0, deadline - time.monotonic()))
            try:
                return _initialize_connection(db)
            except BaseException as error:
                db.close()
                code = getattr(error, "sqlite_errorcode", 0)
                remaining = deadline - time.monotonic()
                if (not isinstance(error, sqlite3.OperationalError)
                        or (code & 0xFF) not in (sqlite3.SQLITE_BUSY, sqlite3.SQLITE_LOCKED)
                        or remaining <= 0):
                    raise
                # WAL activation may fail immediately despite SQLite's busy timeout.
                # Retry only initialization, before a caller can write a message.
                time.sleep(min(0.05, remaining))


def _initialize_connection(db: sqlite3.Connection) -> sqlite3.Connection:
    if str(db.execute("PRAGMA journal_mode").fetchone()[0]).lower() != "wal":
        db.execute("PRAGMA journal_mode=WAL")
    db.execute("PRAGMA synchronous=FULL")
    # Reopen is frequent on the live delivery path. A schema-cookie-bound marker
    # avoids repeating migrations; external DDL and contract upgrades invalidate it.
    schema_version = db.execute("PRAGMA schema_version").fetchone()[0]
    if db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='delivery_metadata'").fetchone():
        metadata = dict(db.execute("SELECT key,value FROM delivery_metadata WHERE key IN "
                                   "('secure_storage_version','initialized_schema',"
                                   "'task_result_queue_schema','receive_active_usage_v1')"))
        if (metadata.get("secure_storage_version") == SECURE_STORAGE_VERSION
                and metadata.get("task_result_queue_schema") == "1"
                and metadata.get("receive_active_usage_v1") == "1"
                and metadata.get("initialized_schema") == _schema_marker(schema_version)):
            return db
    db.execute(
        """CREATE TABLE IF NOT EXISTS inbound_messages (
            client_route_id TEXT NOT NULL,
            message_id TEXT NOT NULL,
            received_at REAL NOT NULL,
            status TEXT NOT NULL,
            acknowledgement TEXT NOT NULL DEFAULT '{}',
            dispatch_state TEXT NOT NULL DEFAULT 'stored',
            dispatch_token TEXT NOT NULL DEFAULT '',
            dispatch_admission_token TEXT NOT NULL DEFAULT '',
            dispatch_attempts INTEGER NOT NULL DEFAULT 0,
            dispatch_updated_at REAL NOT NULL DEFAULT 0,
            dispatch_retry_at REAL NOT NULL DEFAULT 0,
            dispatch_error TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (client_route_id, message_id)
        )"""
    )
    db.execute(
        """CREATE TABLE IF NOT EXISTS inbound_content_hashes (
            client_route_id TEXT NOT NULL,
            message_id TEXT NOT NULL,
            content_hash TEXT NOT NULL,
            received_at REAL NOT NULL,
            PRIMARY KEY (client_route_id, message_id)
        )"""
    )
    dispatch_columns = {
        "dispatch_state": "TEXT NOT NULL DEFAULT 'stored'",
        "dispatch_token": "TEXT NOT NULL DEFAULT ''",
        "dispatch_admission_token": "TEXT NOT NULL DEFAULT ''",
        "dispatch_attempts": "INTEGER NOT NULL DEFAULT 0",
        "dispatch_updated_at": "REAL NOT NULL DEFAULT 0",
        "dispatch_retry_at": "REAL NOT NULL DEFAULT 0",
        "dispatch_error": "TEXT NOT NULL DEFAULT ''",
    }
    columns = {str(row[1]) for row in db.execute("PRAGMA table_info(inbound_messages)")}
    if not dispatch_columns.keys() <= columns:
        db.execute("BEGIN IMMEDIATE")
        columns = {str(row[1]) for row in db.execute("PRAGMA table_info(inbound_messages)")}
        lacks_dispatch_proof = "dispatch_state" not in columns
        for column, definition in dispatch_columns.items():
            if column not in columns:
                db.execute(f"ALTER TABLE inbound_messages ADD COLUMN {column} {definition}")
        if lacks_dispatch_proof:
            # Historical ACK-only rows cannot prove whether side effects ran.
            db.execute("UPDATE inbound_messages SET dispatch_state='uncertain', "
                       "dispatch_error='legacy_record_without_dispatch_proof'")
        db.commit()
    db.execute("""CREATE INDEX IF NOT EXISTS inbound_dispatch_pending ON inbound_messages(dispatch_retry_at,received_at)
                  WHERE dispatch_state IN ('stored','retry','running')""")
    db.execute(
        """CREATE TABLE IF NOT EXISTS inbound_ciphertexts (
            client_route_id TEXT NOT NULL,
            ciphertext_digest TEXT NOT NULL,
            message_id TEXT NOT NULL,
            received_at REAL NOT NULL,
            receipt_hash TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (client_route_id, ciphertext_digest)
        )"""
    )
    db.execute(
        """CREATE TABLE IF NOT EXISTS outbound_messages (
            client_route_id TEXT NOT NULL,
            message_id TEXT NOT NULL,
            topic TEXT NOT NULL,
            wire_payload TEXT NOT NULL,
            created_at REAL NOT NULL,
            updated_at REAL NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL,
            priority INTEGER NOT NULL DEFAULT 50,
            receipt_proof TEXT NOT NULL DEFAULT '',
            file_source TEXT NOT NULL DEFAULT '',
            file_group TEXT NOT NULL DEFAULT '',
            file_part INTEGER NOT NULL DEFAULT -1,
            transport_traffic TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (client_route_id, message_id)
        )"""
    )
    outbound_columns = {
        str(row[1])
        for row in db.execute("PRAGMA table_info(outbound_messages)").fetchall()
    }
    if "priority" not in outbound_columns:
        db.execute("BEGIN IMMEDIATE")
        # Another process may have completed this migration while we waited.
        outbound_columns = {str(row[1]) for row in db.execute("PRAGMA table_info(outbound_messages)")}
        if "priority" not in outbound_columns:
            db.execute(
                "ALTER TABLE outbound_messages ADD COLUMN priority INTEGER NOT NULL DEFAULT 50"
            )
        db.commit()
    for table, column in (("outbound_messages", "receipt_proof"), ("inbound_ciphertexts", "receipt_hash"),
                          ("outbound_messages", "transport_traffic"), ("outbound_messages", "file_source"),
                          ("outbound_messages", "file_group"), ("outbound_messages", "file_part")):
        columns = {str(row[1]) for row in db.execute(f"PRAGMA table_info({table})")}
        if column not in columns:
            db.execute("BEGIN IMMEDIATE")
            if column not in {str(row[1]) for row in db.execute(f"PRAGMA table_info({table})")}:
                definition = "INTEGER NOT NULL DEFAULT -1" if column == "file_part" else "TEXT NOT NULL DEFAULT ''"
                db.execute(f"ALTER TABLE {table} ADD COLUMN {column} {definition}")
            db.commit()
    db.execute("CREATE INDEX IF NOT EXISTS inbound_ciphertext_message ON inbound_ciphertexts(client_route_id,message_id,received_at)")
    db.execute("CREATE INDEX IF NOT EXISTS outbound_messages_status_route ON outbound_messages(status,client_route_id)")
    db.execute("CREATE INDEX IF NOT EXISTS outbound_file_group ON outbound_messages(client_route_id,file_group,status)")
    db.execute(
        """CREATE TABLE IF NOT EXISTS delivery_metadata (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )"""
    )
    db.execute(
        """CREATE TABLE IF NOT EXISTS task_result_outbox (
            task_id TEXT PRIMARY KEY,
            client_route_id TEXT NOT NULL,
            wire_payload TEXT NOT NULL,
            payload TEXT NOT NULL,
            created_at REAL NOT NULL,
            updated_at REAL NOT NULL
        )"""
    )
    secure_version = db.execute(
        "SELECT value FROM delivery_metadata WHERE key='secure_storage_version'"
    ).fetchone()
    if secure_version is None or str(secure_version[0]) != SECURE_STORAGE_VERSION:
        db.execute("BEGIN IMMEDIATE")
        secure_version = db.execute(
            "SELECT value FROM delivery_metadata WHERE key='secure_storage_version'"
        ).fetchone()
        if secure_version is None or str(secure_version[0]) != SECURE_STORAGE_VERSION:
            # Recheck under the writer lock: concurrent first-open must not
            # discard rows committed by another process during initialization.
            db.execute("DELETE FROM inbound_messages")
            db.execute("DELETE FROM inbound_content_hashes")
            db.execute("DELETE FROM inbound_ciphertexts")
            db.execute("DELETE FROM outbound_messages")
            db.execute("DELETE FROM task_result_outbox")
            db.execute("DELETE FROM delivery_metadata")
            db.execute(
                "INSERT INTO delivery_metadata(key,value) VALUES('secure_storage_version',?)",
                (SECURE_STORAGE_VERSION,),
            )
        db.commit()
    from file_outbox import migrate
    migrate(db)
    from task_result_outbox import ensure_schema
    ensure_schema(db)
    from signal_receive_handoff import ensure_schema as ensure_receive_schema
    ensure_receive_schema(db)
    db.execute("INSERT INTO delivery_metadata(key,value) VALUES('initialized_schema',?) "
               "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
               (_schema_marker(db.execute("PRAGMA schema_version").fetchone()[0]),))
    db.commit()
    return db


def _schema_marker(schema_version: int) -> str:
    return f"{INITIALIZATION_VERSION}:{SECURE_STORAGE_VERSION}:{schema_version}"


def _route(value: str) -> str:
    return seal_identifier(DB_PATH, str(value or ""), purpose=ROUTE_PURPOSE)


def _unroute(value: str) -> str:
    return unseal_identifier(DB_PATH, value, purpose=ROUTE_PURPOSE)


def _protect(value: str, field: str) -> str:
    return encrypt_text(
        DB_PATH,
        str(value or ""),
        purpose=f"link-delivery-{field}",
    )


def _reveal(value: str, field: str) -> str:
    return decrypt_text(
        DB_PATH,
        value,
        purpose=f"link-delivery-{field}",
    )


def ensure_transport_epoch(epoch: str) -> bool:
    """Clear obsolete broker-bound outbox entries once when the MQTT session epoch changes."""
    normalized = str(epoch or "").strip()
    if not normalized:
        raise ValueError("transport epoch is required")
    with _lock:
        db = _connect()
        try:
            row = db.execute(
                "SELECT value FROM delivery_metadata WHERE key='transport_epoch'"
            ).fetchone()
            if row and str(row[0]) == normalized:
                return False
            db.execute("DELETE FROM outbound_messages")
            db.execute(
                """INSERT INTO delivery_metadata(key,value) VALUES('transport_epoch',?)
                   ON CONFLICT(key) DO UPDATE SET value=excluded.value""",
                (normalized,),
            )
            db.commit()
            return True
        finally:
            db.close()


class InboundContentConflict(ValueError):
    """An authenticated sender reused a logical message ID for different content."""


def bind_message_content(client_route_id: str, message_id: str, envelope: dict) -> str:
    """Bind immutable authenticated content before any payload-specific side effect.

    This is part of the existing delivery database, not a task claim or RX_STORED
    receipt. Callers must separately persist the complete message before ACKing.
    """
    if (not isinstance(client_route_id, str) or not client_route_id.strip() or len(client_route_id) > 512
            or not isinstance(message_id, str) or not message_id or len(message_id) > 128
            or not isinstance(envelope, dict) or envelope.get("message_id") != message_id):
        raise ValueError("Invalid authenticated content binding")
    canonical = json.dumps(envelope, ensure_ascii=False, sort_keys=True,
                           separators=(",", ":"), allow_nan=False).encode("utf-8")
    if len(canonical) > 2 * 1024 * 1024:
        raise ValueError("Authenticated envelope exceeds content limit")
    digest = hashlib.sha256(canonical).hexdigest()
    route = _route(client_route_id)
    with _lock:
        db = _connect()
        try:
            db.execute("BEGIN IMMEDIATE")
            db.execute(
                """INSERT OR IGNORE INTO inbound_content_hashes
                   (client_route_id,message_id,content_hash,received_at) VALUES(?,?,?,?)""",
                (route, message_id, digest, time.time()),
            )
            row = db.execute(
                "SELECT content_hash FROM inbound_content_hashes WHERE client_route_id=? AND message_id=?",
                (route, message_id),
            ).fetchone()
            if row is None or str(row[0]) != digest:
                raise InboundContentConflict("Message ID is bound to different authenticated content")
            db.commit()
        finally:
            db.close()
    return digest


def claim_message(client_route_id: str, message_id: str) -> bool:
    """Atomically claim a message. False means it was already received."""
    with _lock:
        db = _connect()
        try:
            cursor = db.execute(
                "INSERT OR IGNORE INTO inbound_messages(client_route_id,message_id,received_at,status) VALUES(?,?,?,?)",
                (_route(client_route_id), message_id, time.time(), "received"),
            )
            db.commit()
            return cursor.rowcount == 1
        finally:
            db.close()


def bind_ciphertext(client_route_id: str, ciphertext_digest: str, message_id: str, *, receipt_hash: str = "") -> None:
    """Persist the logical message behind a Signal ciphertext for pre-decrypt replay checks."""
    with _lock:
        db = _connect()
        try:
            db.execute(
                """INSERT OR IGNORE INTO inbound_ciphertexts
                   (client_route_id,ciphertext_digest,message_id,received_at)
                   VALUES(?,?,?,?)""",
                (_route(client_route_id), ciphertext_digest, message_id, time.time()),
            )
            row = db.execute(
                """SELECT message_id FROM inbound_ciphertexts
                   WHERE client_route_id=? AND ciphertext_digest=?""",
                (_route(client_route_id), ciphertext_digest),
            ).fetchone()
            if row is None or str(row[0]) != message_id:
                raise ValueError("Signal ciphertext digest is already bound to another message")
            if receipt_hash:
                from mqtt_delivery_envelope import HASH
                if not HASH.fullmatch(receipt_hash):
                    raise ValueError("Invalid durable wire receipt digest")
                db.execute("""UPDATE inbound_ciphertexts SET receipt_hash=?
                              WHERE client_route_id=? AND ciphertext_digest=? AND (receipt_hash='' OR receipt_hash=?)""",
                           (receipt_hash, _route(client_route_id), ciphertext_digest, receipt_hash))
                saved = db.execute("SELECT receipt_hash FROM inbound_ciphertexts WHERE client_route_id=? AND ciphertext_digest=?",
                                   (_route(client_route_id), ciphertext_digest)).fetchone()
                if not saved or saved[0] != receipt_hash:
                    raise ValueError("Conflicting durable wire receipt digest")
            db.commit()
        finally:
            db.close()


def message_for_ciphertext(client_route_id: str, ciphertext_digest: str) -> str | None:
    """Return a previously decrypted message ID without advancing the Signal ratchet."""
    with _lock:
        db = _connect()
        try:
            row = db.execute(
                """SELECT message_id FROM inbound_ciphertexts
                   WHERE client_route_id=? AND ciphertext_digest=?""",
                (_route(client_route_id), ciphertext_digest),
            ).fetchone()
        finally:
            db.close()
    return str(row[0]) if row else None


def stored_wire_receipt(client_route_id: str, message_id: str) -> str:
    with _lock:
        db = _connect()
        try:
            row = db.execute("""SELECT receipt_hash FROM inbound_ciphertexts
                              WHERE client_route_id=? AND message_id=? AND receipt_hash<>''
                              ORDER BY received_at DESC, rowid DESC LIMIT 1""",
                             (_route(client_route_id), message_id)).fetchone()
            return str(row[0]) if row else ""
        finally:
            db.close()


def complete_message(client_route_id: str, message_id: str, status: str, acknowledgement: dict | None = None) -> None:
    with _lock:
        db = _connect()
        try:
            db.execute(
                "UPDATE inbound_messages SET status=?, acknowledgement=? WHERE client_route_id=? AND message_id=?",
                (
                    status,
                    _protect(
                        json.dumps(acknowledgement or {}, ensure_ascii=False),
                        "acknowledgement",
                    ),
                    _route(client_route_id),
                    message_id,
                ),
            )
            db.commit()
        finally:
            db.close()


def previous_acknowledgement(client_route_id: str, message_id: str) -> dict:
    with _lock:
        db = _connect()
        try:
            row = db.execute(
                "SELECT acknowledgement,status FROM inbound_messages WHERE client_route_id=? AND message_id=?",
                (_route(client_route_id), message_id),
            ).fetchone()
        finally:
            db.close()
    if not row:
        return {}
    try:
        value = json.loads(_reveal(row[0], "acknowledgement") or "{}")
    except (json.JSONDecodeError, RuntimeError):
        value = {}
    value.setdefault("status", row[1])
    return value


def protect_file_source(binding, envelope):
    return _protect(json.dumps({"binding": binding, "envelope": envelope},
                               ensure_ascii=False, separators=(",", ":")), "file-source")


def queue_outbound(
    client_route_id: str,
    message_id: str,
    topic: str,
    wire_payload: str,
    *,
    priority: int = OUTBOUND_PRIORITY_NORMAL,
    receipt_binding: str = "",
    transport_traffic: str = "message",
    file_envelope: dict | None = None,
) -> None:
    from mqtt_multipath_policy import Traffic
    transport_traffic = Traffic(transport_traffic).value
    now = time.time()
    proof = ""
    source = ""
    file_group, file_part = "", -1
    if file_envelope is not None:
        from file_outbox import metadata
        from mqtt_delivery_envelope import HASH
        if (transport_traffic != "chunk" or wire_payload or not HASH.fullmatch(receipt_binding)
                or file_envelope.get("message_id") != message_id
                or file_envelope.get("payload", {}).get("type") != "artifact_chunk"):
            raise ValueError("Invalid deferred file")
        file_group, file_part = metadata(file_envelope)
        source = protect_file_source(receipt_binding, file_envelope)
    elif receipt_binding:
        from mqtt_delivery_envelope import HASH, content_hash
        if not HASH.fullmatch(receipt_binding):
            raise ValueError("Invalid outbound receipt binding")
        proof = json.dumps({"message_id": message_id, "binding": receipt_binding, "content_hash": content_hash(json.loads(wire_payload))},
                           separators=(",", ":"))
    with _lock:
        db = _connect()
        try:
            if file_group:
                db.execute("BEGIN IMMEDIATE")
                if db.execute("""SELECT 1 FROM outbound_messages WHERE client_route_id=? AND file_group=?
                        AND (status IN ('paused','failed') OR file_part=?) LIMIT 1""",
                        (_route(client_route_id), file_group, file_part)).fetchone():
                    return
            db.execute(
                """INSERT OR IGNORE INTO outbound_messages
                   (client_route_id,message_id,topic,wire_payload,created_at,updated_at,attempts,status,priority,
                    receipt_proof,transport_traffic,file_source,file_group,file_part)
                   VALUES(?,?,?,?,?,?,0,'queued',?,?,?,?,?,?)""",
                (
                    _route(client_route_id),
                    message_id,
                    _protect(topic, "topic"),
                    _protect(wire_payload, "wire-payload"),
                    now,
                    now,
                    int(priority),
                    _protect(proof, "receipt-proof") if proof else "",
                    transport_traffic,
                    source,
                    file_group,
                    file_part,
                ),
            )
            db.commit()
        finally:
            db.close()


def prepare_file_wire(pending, binding, sender, target, encrypt, *, on_prepare=None):
    """Serialize one reserved block with the current Signal session, outside queue locks."""
    from mqtt_delivery_envelope import content_hash
    from link_protocol import validate_envelope
    route, message = pending["client_route_id"], pending["message_id"]
    key = (_route(route), message, pending["attempts"] + 1)
    with _lock:
        db = _connect()
        try:
            row = db.execute("""SELECT file_source,receipt_proof FROM outbound_messages
                WHERE client_route_id=? AND message_id=? AND attempts=? AND status='sending'
                  AND transport_traffic='chunk'""", key).fetchone()
        finally:
            db.close()
    if not row:
        return None  # Revoked or already confirmed during batch dispatch.
    source = json.loads(_reveal(row[0], "file-source"))
    if source["binding"] != binding:
        raise ValueError("File owner changed")
    envelope = validate_envelope(source["envelope"])
    if (envelope["message_id"] != message or envelope["source_id"] != sender or envelope["target_id"] != target
            or envelope["payload"].get("type") != "artifact_chunk"):
        raise ValueError("File owner changed")
    if on_prepare is not None:
        on_prepare(route, message, envelope["payload"])
    proofs = json.loads(_reveal(row[1], "receipt-proof")) if row[1] else []
    # Local admission refusal does not consume a physical attempt or a new Signal seal.
    if (pending["status"] == "queued" and pending["wire_payload"]
            and len(proofs) > pending["attempts"]):
        return pending["wire_payload"]
    if len(proofs) >= OUTBOUND_MAX_ATTEMPTS:
        raise ValueError("File proof limit reached")
    sealed = encrypt(envelope, remote_name=target)
    wire = json.dumps(sealed, ensure_ascii=False, separators=(",", ":"))
    proofs.append({"message_id": message, "binding": binding, "content_hash": content_hash(sealed)})
    protected = _protect(wire, "wire-payload")
    receipt = _protect(json.dumps(proofs, separators=(",", ":")), "receipt-proof")
    with _lock:
        db = _connect()
        try:
            changed = db.execute("""UPDATE outbound_messages SET wire_payload=?,receipt_proof=?
                WHERE client_route_id=? AND message_id=? AND attempts=? AND status='sending'
                  AND receipt_proof=? AND file_source=?""", (protected, receipt, *key, row[1], row[0])).rowcount
            db.commit()
            return wire if changed else None
        finally:
            db.close()


def outbound_retry_delay_seconds(attempts: int) -> float:
    exponent = max(0, min(int(attempts or 0) - 1, 10))
    return min(
        OUTBOUND_RETRY_MAX_SECONDS,
        max(30.0, OUTBOUND_RETRY_BASE_SECONDS * (2 ** exponent)),
    )


def mark_outbound_sending(client_route_id: str, message_id: str) -> None:
    mark_outbound_batch_sending([(client_route_id, message_id)])


def mark_outbound_batch_sending(keys: list[tuple[str, str]]) -> None:
    """Commit a selected batch before any packet is handed to MQTT."""
    if not keys:
        return
    observed_at = time.time()
    rows = [(observed_at, _route(route), message) for route, message in dict.fromkeys(keys)]
    with _lock:
        db = _connect()
        try:
            db.executemany(
                """UPDATE outbound_messages
                   SET status='sending', attempts=attempts+1, updated_at=?
                   WHERE client_route_id=? AND message_id=? AND status IN ('queued','sending','published')""",
                rows,
            )
            db.commit()
        finally:
            db.close()


def mark_outbound_published(client_route_id: str, message_id: str) -> None:
    with _lock:
        db = _connect()
        try:
            db.execute(
                """UPDATE outbound_messages SET status='published', updated_at=?
                   WHERE client_route_id=? AND message_id=? AND status IN ('queued','sending','published')""",
                (time.time(), _route(client_route_id), message_id),
            )
            db.commit()
        finally:
            db.close()


def mark_outbound_retryable(client_route_id: str, message_id: str) -> None:
    with _lock:
        db = _connect()
        try:
            db.execute(
                """UPDATE outbound_messages SET status='queued', updated_at=?
                   WHERE client_route_id=? AND message_id=? AND status IN ('queued','sending','published')""",
                (time.time(), _route(client_route_id), message_id),
            )
            db.commit()
        finally:
            db.close()


def mark_outbound_deferred(client_route_id: str, message_id: str) -> None:
    """Release an unsent selection without consuming the physical retry budget."""
    with _lock:
        db = _connect()
        try:
            db.execute(
                """UPDATE outbound_messages
                   SET status='queued', attempts=MAX(0, attempts-1), updated_at=?
                   WHERE client_route_id=? AND message_id=? AND status='sending'""",
                (time.time(), _route(client_route_id), message_id),
            )
            db.commit()
        finally:
            db.close()


def fail_exhausted_outbound(
    max_attempts: int = OUTBOUND_MAX_ATTEMPTS,
    *,
    now: float | None = None,
    active_messages: set[tuple[str, str]] | None = None,
    before_quarantine=None,
) -> list[dict]:
    """Quarantine exhausted ciphertexts without affecting other routes."""
    normalized_max = max(1, int(max_attempts))
    observed_at = time.time() if now is None else float(now)
    active = active_messages or set()
    with _lock:
        db = _connect()
        try:
            rows = db.execute(
                """SELECT client_route_id,message_id,attempts,status,updated_at,file_group
                   FROM outbound_messages
                   WHERE attempts>=? AND status IN ('queued','sending','published')
                   ORDER BY created_at""",
                (normalized_max,),
            ).fetchall()
            rows = [row for row in rows
                    if (_unroute(row[0]), str(row[1])) not in active
                    and _outbound_retry_due(str(row[3]), int(row[2]), float(row[4]), observed_at,
                                            FILE_RETRY_MAX_SECONDS if row[5] else None)]
            if rows:
                if before_quarantine is not None:
                    projected = []
                    for row in rows:
                        try:
                            before_quarantine(_unroute(row[0]), str(row[1]))
                        except Exception as error:
                            logging.getLogger(__name__).warning("Outbound failure projection deferred (%s)", type(error).__name__)
                        else:
                            projected.append(row)
                    rows = projected
                db.executemany(
                    """UPDATE outbound_messages SET status='failed', updated_at=?
                       WHERE client_route_id=? AND message_id=?""",
                    [(observed_at, row[0], row[1]) for row in rows],
                )
                db.executemany("""UPDATE outbound_messages SET status='paused',updated_at=?
                    WHERE client_route_id=? AND file_group=?""",
                    {(observed_at, row[0], row[5]) for row in rows if row[5]})
                db.commit()
        finally:
            db.close()
    return [
        {
            "client_route_id": _unroute(row[0]),
            "message_id": str(row[1]),
            "attempts": int(row[2]),
            **({"file_group": row[5]} if row[5] else {}),
        }
        for row in rows
    ]


def outbound_statuses(keys: list[tuple[str, str]]) -> dict[tuple[str, str], str]:
    """Bounded UI reconciliation; absent rows are never delivery evidence."""
    if len(keys) > 2_000:
        raise ValueError("Outbound status query exceeds page limit")
    grouped: dict[str, set[str]] = {}
    for route, message in keys:
        grouped.setdefault(route, set()).add(message)
    result = {}
    with _lock:
        db = _connect()
        try:
            for route, messages in grouped.items():
                sealed = _route(route)
                values = list(messages)
                for offset in range(0, len(values), 400):
                    batch = values[offset:offset + 400]
                    marks = ",".join("?" for _ in batch)
                    for message, status in db.execute(
                        f"SELECT message_id,status FROM outbound_messages WHERE client_route_id=? AND message_id IN ({marks})",
                        (sealed, *batch),
                    ):
                        result[(route, message)] = status
        finally:
            db.close()
    return result


def acknowledge_outbound(client_route_id: str, message_id: str) -> bool:
    """Local discard only. Network receipts must use acknowledge_verified_outbound."""
    with _lock:
        db = _connect()
        try:
            cursor = db.execute(
                "DELETE FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                (_route(client_route_id), message_id),
            )
            db.commit()
            return cursor.rowcount > 0
        finally:
            db.close()


def acknowledge_verified_outbound(client_route_id: str, payload: dict, receipt_binding: str, *, before_retire=None) -> bool:
    """Commit an idempotent local projection before removing verified retry state."""
    from mqtt_delivery_envelope import HASH, parse_stored_receipt
    try:
        message_id, digest = parse_stored_receipt(payload)
    except (ValueError, TypeError):
        return False
    if not isinstance(receipt_binding, str) or not HASH.fullmatch(receipt_binding):
        return False
    with _lock:
        db = _connect()
        try:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT receipt_proof,file_source<>'' FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                             (_route(client_route_id), message_id)).fetchone()
            if not row or not row[0]:
                return False
            proof = json.loads(_reveal(row[0], "receipt-proof"))
            # A late receipt for a prior attempt of this identical file block is valid.
            expected = {"message_id": message_id, "binding": receipt_binding, "content_hash": digest}
            if row[1]:
                if not isinstance(proof, list) or expected not in proof:
                    return False
            elif proof != expected:
                return False
            if before_retire is not None:
                before_retire(message_id)
            db.execute("DELETE FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                       (_route(client_route_id), message_id))
            db.commit()
            return True
        finally:
            db.close()


def discard_route(client_route_id: str) -> dict[str, int]:
    """Remove transient delivery state owned by a revoked client route."""
    normalized_route_id = str(client_route_id or "").strip()
    if not normalized_route_id:
        return {
            "inbound_messages": 0,
            "inbound_ciphertexts": 0,
            "outbound_messages": 0,
            "task_results": 0,
        }
    sealed_route_id = _route(normalized_route_id)
    tables = {
        "inbound_messages": "inbound_messages",
        "inbound_ciphertexts": "inbound_ciphertexts",
        "outbound_messages": "outbound_messages",
        "task_results": "task_result_outbox",
    }
    removed: dict[str, int] = {}
    with _lock:
        db = _connect()
        try:
            from signal_receive_handoff import discard_route_in_transaction
            db.execute("BEGIN IMMEDIATE")
            discard_route_in_transaction(db, sealed_route_id)
            db.execute("DELETE FROM inbound_content_hashes WHERE client_route_id=?", (sealed_route_id,))
            for result_key, table_name in tables.items():
                cursor = db.execute(
                    f"DELETE FROM {table_name} WHERE client_route_id=?",
                    (sealed_route_id,),
                )
                removed[result_key] = max(0, int(cursor.rowcount or 0))
            removed["task_results"] += max(0, db.execute(
                "DELETE FROM task_result_queue WHERE client_route_id=?", (sealed_route_id,),
            ).rowcount)
            db.commit()
        finally:
            db.close()
    return removed


def outbound_status(client_route_id: str, message_id: str) -> str | None:
    """Return the durable delivery state without making the message replayable."""
    with _lock:
        db = _connect()
        try:
            row = db.execute(
                "SELECT status FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                (_route(client_route_id), message_id),
            ).fetchone()
        finally:
            db.close()
    return str(row[0]) if row else None


def queue_task_result(
    task_id: str,
    client_route_id: str,
    wire_payload: dict,
    payload: dict,
    *,
    replay: bool = False,
) -> dict | None:
    return _task_results().enqueue(task_id, client_route_id, wire_payload, payload, replay=replay)


def _task_results():
    from task_result_outbox import TaskResultOutbox
    return TaskResultOutbox(DB_PATH, _connect)


def pending_task_results(*, limit: int = 32) -> list[dict]:
    return _task_results().pending(limit=limit)


def task_result_is_current(record: dict) -> bool:
    return _task_results().current(record)


def remove_task_result(record: dict) -> bool:
    """Retire only the observed revision after durable transport takes ownership."""
    return _task_results().hand_off(record)


def _outbound_retry_due(status: str, attempts: int, updated_at: float, now: float,
                        file_grace: float | None = None) -> bool:
    if file_grace is not None and (status == "published" or (status == "queued" and attempts > 0)):
        # A physical receipt is not a verified application receipt.
        delay = min(FILE_RETRY_MAX_SECONDS, max(5.0, file_grace) * 2 ** min(5, max(0, attempts - 1)))
        return now >= updated_at + delay
    if status == "queued":
        return attempts <= 0 or now >= updated_at + outbound_retry_delay_seconds(attempts)
    return now >= updated_at + outbound_retry_delay_seconds(attempts)


def outbound_inflight_count(
    now: float | None = None,
    *,
    client_route_id: str = "",
    priority: int | None = None,
    exclude_priority: int | None = None,
    active_messages: set[tuple[str, str]] | None = None,
    awaiting_broker_only: bool = False,
    active_priorities: dict[tuple[str, str], int] | None = None,
    file_grace: float | None = None,
) -> int:
    observed_at = time.time() if now is None else float(now)
    normalized_route_id = str(client_route_id or "").strip()
    broker_owned = {key for key in (active_messages or ())
                    if not normalized_route_id or key[0] == normalized_route_id}
    def matches(value: int) -> bool:
        return (priority is None or value == priority) and (exclude_priority is None or value != exclude_priority)

    with _lock:
        db = _connect()
        try:
            if awaiting_broker_only:
                return _broker_inflight_count(db, normalized_route_id, broker_owned,
                                              active_priorities or {}, observed_at, matches)
            query = "SELECT status,attempts,updated_at,client_route_id,message_id,priority FROM outbound_messages WHERE status IN ('sending','published')"
            arguments = []
            if normalized_route_id:
                query += " AND client_route_id=?"
                arguments.append(_route(normalized_route_id))
            rows = db.execute(query, arguments).fetchall()
            seen = set()
            count = 0
            for status, attempts, updated_at, route, message, row_priority in rows:
                key = (normalized_route_id or _unroute(route), str(message))
                seen.add(key)
                awaiting_receipt = not awaiting_broker_only or str(status) == "sending"
                if matches(int(row_priority)) and (key in broker_owned or (awaiting_receipt and not _outbound_retry_due(
                        str(status), int(attempts), float(updated_at), observed_at, file_grace))):
                    count += 1
            # A peer receipt can delete the durable row before Paho receives PUBACK.
            # The physical packet still owns capacity; missing metadata uses the ordinary lane.
            for route, message in broker_owned - seen:
                row = db.execute("SELECT priority FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                                 (_route(route), message)).fetchone()
                if matches((active_priorities or {}).get((route, message), int(row[0]) if row else 50)):
                    count += 1
            return count
        finally:
            db.close()


def _broker_inflight_count(db, route_id, broker_owned, priorities, observed_at, matches) -> int:
    # PUBACK receipt debt can contain thousands of rows. Only physical owners and
    # recent orphaned sends occupy slots; do not decrypt that unrelated backlog.
    owners = {(_route(route), message): (route, message) for route, message in broker_owned}
    count = 0
    for sealed_key, key in owners.items():
        row = db.execute("SELECT status,priority FROM outbound_messages WHERE client_route_id=? AND message_id=?",
                         sealed_key).fetchone()
        priority = (int(row[1]) if row and row[0] in {"sending", "published"}
                    else priorities.get(key, int(row[1]) if row else OUTBOUND_PRIORITY_NORMAL))
        if matches(priority):
            count += 1
    query = "SELECT client_route_id,message_id,attempts,updated_at,priority FROM outbound_messages WHERE status='sending'"
    params = ()
    if route_id:
        query += " AND client_route_id=?"
        params = (_route(route_id),)
    for route, message, attempts, updated_at, priority in db.execute(query, params):
        if ((route, message) not in owners and matches(int(priority))
                and not _outbound_retry_due("sending", int(attempts), float(updated_at), observed_at)):
            count += 1
    return count


def pending_outbound(
    max_attempts: int | None = None,
    *,
    limit: int | None = None,
    now: float | None = None,
    client_route_id: str = "",
    artifact_priority: int | None = None,
    artifact_limit: int = 0,
    file_grace: float | None = None,
    active_messages: set[tuple[str, str]] | None = None,
) -> list[dict]:
    retry_limit = OUTBOUND_MAX_ATTEMPTS if max_attempts is None else max(1, int(max_attempts))
    observed_at = time.time() if now is None else float(now)
    normalized_route_id = str(client_route_id or "").strip()
    batch_limit = None if limit is None else max(0, int(limit))
    if batch_limit == 0 and not artifact_limit:
        return []
    selected = []
    artifacts = []
    blocked = set()
    with _lock:
        db = _connect()
        try:
            db.execute(
                "DELETE FROM outbound_messages WHERE created_at < ?",
                (time.time() - OUTBOUND_RETENTION_SECONDS,),
            )
            if normalized_route_id:
                candidates = db.execute(
                    """SELECT client_route_id,message_id,attempts,updated_at,status,priority
                       ,file_group,created_at FROM outbound_messages
                       WHERE client_route_id=? AND status IN ('queued','sending','published')
                       ORDER BY priority DESC, CASE WHEN priority=? AND ? THEN 0
                           WHEN attempts=0 THEN 0 ELSE 1 END, created_at""",
                    (_route(normalized_route_id), artifact_priority, file_grace is not None),
                )
            else:
                candidates = db.execute(
                    """SELECT client_route_id,message_id,attempts,updated_at,status,priority
                       ,file_group,created_at FROM outbound_messages
                       WHERE status IN ('queued','sending','published')
                       ORDER BY priority DESC, CASE attempts WHEN 0 THEN 0 ELSE 1 END, created_at"""
                )
            # Inspect only small scheduling fields until the batch is selected.
            # Decrypting the whole backlog under the caller's publish lock stalls
            # unrelated routes, even when only a handful of packets can be sent.
            try:
                file_rows = []
                for route, message, attempts, updated_at, status, priority, group_key, created in candidates:
                    # A file backlog or its retry timer must not consume the
                    # candidate budget for a command on the same connection.
                    is_artifact = priority == artifact_priority
                    lane = artifacts if is_artifact else selected
                    capacity = artifact_limit if is_artifact else batch_limit
                    if is_artifact in blocked or (capacity is not None and len(lane) >= capacity):
                        continue
                    owned = active_messages and (normalized_route_id or _unroute(route), message) in active_messages
                    due = int(attempts) < retry_limit and _outbound_retry_due(
                        str(status), int(attempts), float(updated_at), observed_at,
                        file_grace if is_artifact else None,
                    )
                    if is_artifact and normalized_route_id and group_key:
                        busy = bool(owned) or (status in ("sending", "published") and not due)
                        file_rows.append((group_key, (route, message), created, updated_at, attempts, busy, due and not owned))
                        continue
                    if owned:
                        continue
                    if due:
                        lane.append((route, message))
                    elif normalized_route_id and status == "queued" and not (is_artifact and file_grace is not None):
                        # Direct file blocks are independently identified and can arrive out of order.
                        # Keep ordered retries for commands and the existing MQTT fallback.
                        blocked.add(is_artifact)
                    if ((False in blocked or (batch_limit is not None and len(selected) >= batch_limit))
                            and (True in blocked or len(artifacts) >= artifact_limit)):
                        break
            finally:
                candidates.close()
            if file_rows:
                from file_outbox import select_files
                artifacts = (select_files(file_rows, artifact_limit, file_grace) + artifacts)[:artifact_limit]
            rows = [db.execute(
                """SELECT client_route_id,message_id,topic,
                          CASE WHEN status='queued' OR file_source='' THEN wire_payload END,attempts,created_at,
                          updated_at,status,priority,transport_traffic,file_source<>'' FROM outbound_messages
                   WHERE client_route_id=? AND message_id=?""", key,
            ).fetchone() for key in selected + artifacts]
            db.commit()
        finally:
            db.close()
    return [
        {
            "client_route_id": _unroute(row[0]),
            "message_id": row[1],
            "topic": _reveal(row[2], "topic"),
            "wire_payload": _reveal(row[3], "wire-payload") if row[3] is not None else "",
            "deferred_file": bool(row[10]),
            "attempts": row[4],
            "created_at": row[5],
            "updated_at": row[6],
            "status": row[7],
            "priority": int(row[8]),
            "transport_traffic": str(row[9] or "message"),
        }
        for row in rows
    ]

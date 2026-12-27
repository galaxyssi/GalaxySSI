"""File scheduling metadata. All mutations run on the delivery DB transaction."""
from collections import defaultdict
from contextlib import closing
import json
import math
import time
import uuid

import link_delivery as delivery
from secure_state import SecureStateError, seal_identifier, unseal_identifier

PURPOSE = "link-file-group"


def group(task, artifact):
    if not task or not artifact:
        return ""
    return seal_identifier(delivery.DB_PATH, json.dumps([task, artifact], separators=(",", ":")), purpose=PURPOSE)


def identity(key):
    return json.loads(unseal_identifier(delivery.DB_PATH, key, purpose=PURPOSE))


def metadata(envelope):
    payload = envelope["payload"]
    return group(payload.get("task_id"), payload.get("artifact_id")), int(payload.get("chunk_index", -1))


def migrate(db):
    """Index .121 sources once. Legacy ciphertext alone cannot be safely resealed."""
    if db.execute("SELECT 1 FROM delivery_metadata WHERE key='file_groups_v1'").fetchone():
        return
    db.execute("BEGIN IMMEDIATE")
    try:
        if not db.execute("SELECT 1 FROM delivery_metadata WHERE key='file_groups_v1'").fetchone():
            db.execute("""UPDATE outbound_messages SET status='paused'
                WHERE transport_traffic='chunk' AND priority=90 AND file_source=''
                AND status IN ('queued','sending','published','failed')""")
            for row, source in db.execute("""SELECT rowid,file_source FROM outbound_messages
                    WHERE file_source<>'' AND file_group=''"""):
                try:
                    envelope = json.loads(delivery._reveal(source, "file-source"))["envelope"]
                    key, index = metadata(envelope)
                except (SecureStateError, KeyError, TypeError, ValueError):
                    db.execute("UPDATE outbound_messages SET status='paused' WHERE rowid=?", (row,))
                    continue
                db.execute("UPDATE outbound_messages SET file_group=?,file_part=? WHERE rowid=?", (key, index, row))
            # No broker token from a previous process can still be in flight here.
            db.execute("""UPDATE outbound_messages SET status='published'
                WHERE file_group<>'' AND status='sending'""")
            # Snapshot failed groups before changing any member's status.
            failed = db.execute("""SELECT DISTINCT client_route_id,file_group FROM outbound_messages
                WHERE file_group<>'' AND status='failed'""").fetchall()
            db.executemany("""UPDATE outbound_messages SET status='paused'
                WHERE client_route_id=? AND file_group=?""", failed)
            db.execute("INSERT INTO delivery_metadata VALUES('file_groups_v1','1')")
        db.commit()
    except BaseException:
        db.rollback()
        raise


def select_files(rows, capacity, grace):
    """Round-robin eligible files. A new file gets first credit; old retries cannot hog the next batch."""
    queues, newest, last, held = defaultdict(list), {}, {}, defaultdict(int)
    for key, row, created, updated, attempts, busy, due in rows:
        newest[key] = max(newest.get(key, 0), created)
        if attempts:
            last[key] = max(last.get(key, 0), updated)
        if busy:
            held[key] += 1
        elif due:
            queues[key].append(row)
    if not queues:
        return []
    share = max(1, math.ceil(capacity / len(queues)))
    batches = []
    for key in sorted(queues, key=lambda k: (last.get(k, 0), -newest[k])):
        # Preserve the transport's existing order within each file.
        room = max(0, share - held[key]) if grace is not None else capacity
        if room:
            batches.append(queues[key][:room])
    result = []
    for i in range(max(map(len, batches), default=0)):
        for batch in batches:
            if i < len(batch):
                result.append(batch[i])
                if len(result) == capacity:
                    return result
    return result


def state(route, task, artifact, count):
    """Legacy peer chunks used a deterministic token, not a persisted file identifier."""
    owner = delivery._route(route)
    key = group(task, artifact)
    if not key:
        return ""
    with delivery._lock, closing(delivery._connect()) as db:
        rows = db.execute("""SELECT status FROM outbound_messages
            WHERE client_route_id=? AND file_group=?""", (owner, key)).fetchall()
        if rows:
            return "paused" if any(s in ("paused", "failed") for s, in rows) else "active"
        legacy = {mid for mid, in db.execute("""SELECT message_id FROM outbound_messages
            WHERE client_route_id=? AND file_group='' AND status='paused'""", (owner,))}
        if legacy:
            tokens = [str(uuid.uuid5(uuid.NAMESPACE_URL, f"galaxyssi:peer-file:{route}:{artifact}:{i}"))
                      for i in range(count)]
            matching = [(key, i, owner, token) for i, token in enumerate(tokens) if token in legacy]
            if matching:
                db.executemany("""UPDATE outbound_messages SET file_group=?,file_part=?
                    WHERE client_route_id=? AND message_id=? AND file_group='' AND status='paused'""", matching)
                db.commit()
                return "paused"
    return ""


def resume(route, artifact, *, binding, sender, target, topic, common):
    """Reissue only unconfirmed parts of a verified snapshot, never its chat message."""
    from artifact_delivery import artifact_chunk_payloads
    from link_protocol import make_envelope
    from mqtt_delivery_envelope import HASH

    if not HASH.fullmatch(binding):
        raise ValueError("Invalid owner")
    owner = delivery._route(route)
    key = group(artifact.task_id, artifact.artifact_id)
    with closing(delivery._connect()) as db:
        parts = {}
        for token, index, source, proof in db.execute("""SELECT message_id,file_part,file_source,receipt_proof
                FROM outbound_messages WHERE client_route_id=? AND file_group=? AND status='paused'""", (owner, key)):
            record = (json.loads(delivery._reveal(source, "file-source")) if source else
                      json.loads(delivery._reveal(proof, "receipt-proof")))
            if (record.get("binding") != binding or not 0 <= index < artifact.chunk_count
                    or index in parts):
                raise ValueError("File owner or layout changed")
            parts[index] = token
        if not parts:
            return False

        # Stage only protected data, one block at a time, without locking the
        # live outbox. The private temp table disappears on close or rollback.
        db.execute("PRAGMA temp_store=FILE")
        db.execute("CREATE TEMP TABLE retries(old TEXT PRIMARY KEY, fresh TEXT, source TEXT)")
        indices = sorted(parts)
        for i in range(0, len(indices), 8):
            for payload in artifact_chunk_payloads(artifact, common=common, chunk_indices=indices[i:i + 8]):
                token = str(uuid.uuid4())
                payload["message_id"] = token
                envelope = make_envelope(payload, source_id=sender, target_id=target,
                                         conversation_id=common["conversation_id"], reply_to=artifact.task_id)
                source = delivery.protect_file_source(binding, envelope)
                db.execute("INSERT INTO retries VALUES(?,?,?)", (parts[payload["chunk_index"]], token, source))
        db.commit()

        # A late receipt or a competing retry invalidates the snapshot. Roll back
        # all replacements together instead of resurrecting a retired block.
        with delivery._lock:
            db.execute("BEGIN IMMEDIATE")
            now = time.time()
            protected_topic = delivery._protect(topic, "topic")
            empty = delivery._protect("", "wire-payload")
            changed = db.executemany("""UPDATE outbound_messages SET message_id=?,file_source=?,topic=?,
                wire_payload=?,receipt_proof='',attempts=0,status='queued',created_at=?,updated_at=?
                WHERE client_route_id=? AND file_group=? AND message_id=? AND status='paused'""",
                ((new, value, protected_topic, empty, now, now, owner, key, old)
                 for old, new, value in db.execute("SELECT old,fresh,source FROM retries")))
            if changed.rowcount != len(parts):
                return False
            db.commit()
    return True


def finish(route, task, artifact):
    if not task or not artifact:
        return
    with delivery._lock, closing(delivery._connect()) as db:
        db.execute("DELETE FROM outbound_messages WHERE client_route_id=? AND file_group=?",
                   (delivery._route(route), group(task, artifact)))
        db.commit()

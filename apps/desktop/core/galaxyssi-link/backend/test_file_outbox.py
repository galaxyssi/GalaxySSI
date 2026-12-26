"""Exercise upgrades, per-file pacing and explicit retry on disposable data."""
from contextlib import closing
import hashlib
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import artifact_delivery as artifacts
import file_outbox as files
import link_delivery as delivery
from link_protocol import make_envelope
from peer_chat_store import PeerChatStore
from peer_file_progress import PeerFiles


class OutboxTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.enterContext(patch.object(delivery, "DB_PATH", self.root / "delivery.db"))
        self.binding = "a" * 64
        self.task = str(uuid.uuid4())

    def enqueue(self, name, count, route="r"):
        ids = []
        for index in range(count):
            payload = dict(task_id=self.task, artifact_id=name, chunk_index=index, type="artifact_chunk",
                           peer_chat=True, chunk_size_bytes=3, size_bytes=3 * count)
            envelope = make_envelope(payload, source_id="desktop", target_id="phone")
            ids.append(envelope["message_id"])
            delivery.queue_outbound(route, ids[-1], "topic", "", priority=90, transport_traffic="chunk",
                                    receipt_binding=self.binding, file_envelope=envelope)
        return ids

    def pending(self, capacity=4, grace=8, ahead=0):
        return [row["message_id"] for row in delivery.pending_outbound(client_route_id="r",
                artifact_priority=90, artifact_limit=capacity, file_grace=grace, now=time.time() + ahead)]

    def upgrade(self):
        with closing(delivery._connect()) as db:
            db.execute("DELETE FROM delivery_metadata WHERE key IN ('file_groups_v1','initialized_schema')")
            db.execute("UPDATE outbound_messages SET file_group='',file_part=-1")
            db.commit()

    def legacy(self, artifact, count):
        tokens = []
        for i in range(count):
            token = str(uuid.uuid5(uuid.NAMESPACE_URL, f"galaxyssi:peer-file:r:{artifact}:{i}"))
            wire = '{"scheme":"signal","from":"desktop","to":"phone","body":"fixture"}'
            delivery.queue_outbound("r", token, "topic", wire, priority=90,
                                    transport_traffic="chunk", receipt_binding=self.binding)
            tokens.append(token)
        return tokens

    def test_upgrade_backlog_58_23_7_and_interactive_traffic(self):
        legacy = self.legacy("legacy", 58)
        old = self.enqueue("older", 23)
        delivery.mark_outbound_batch_sending([("r", token) for token in old])
        for token in old:
            delivery.mark_outbound_published("r", token)
        fresh = self.enqueue("fresh", 7)
        delivery.queue_outbound("r", "text", "topic", "hello")
        self.upgrade()
        self.assertEqual(["text"] + fresh[:4], self.pending())
        self.assertEqual("paused", files.state("r", self.task, "legacy", 58))
        self.assertEqual("active", files.state("r", self.task, "older", 23))
        self.assertEqual(["text", fresh[0], old[0], fresh[1], old[1]], self.pending(ahead=10))
        self.assertEqual(["text", fresh[0]], self.pending(capacity=1, grace=None, ahead=60))
        self.assertFalse(set(self.pending(100, ahead=1000)).intersection(legacy))

    def test_upgrade_freezes_entire_failed_group_and_releases_other_orphaned_slots(self):
        stalled = self.enqueue("broken", 4)
        interrupted = self.enqueue("ok", 3)
        with closing(delivery._connect()) as db:
            db.execute("UPDATE outbound_messages SET status='failed' WHERE message_id=?", (stalled[0],))
            db.execute("UPDATE outbound_messages SET status='sending',attempts=1 WHERE message_id=?", (interrupted[0],))
            db.commit()
        self.upgrade()
        self.assertEqual(interrupted[1:], self.pending())
        self.assertEqual(interrupted, self.pending(ahead=60))
        for token in stalled:
            self.assertEqual("paused", delivery.outbound_status("r", token))

    def test_newest_file_starts_first_and_exhaustion_pauses_only_its_own_group(self):
        old = self.enqueue("a", 5)
        new = self.enqueue("b", 5)
        other = self.enqueue("a", 1, route="other")
        self.assertEqual([new[0], old[0], new[1], old[1]], self.pending())
        delivery.mark_outbound_sending("r", old[0])
        delivery.mark_outbound_retryable("r", old[0])
        self.assertEqual(new[0], self.pending(1, None)[0])
        failed, = delivery.fail_exhausted_outbound(max_attempts=1, now=time.time() + 60)
        self.assertEqual([self.task, "a"], files.identity(failed["file_group"]))
        for token in old:
            delivery.mark_outbound_published("r", token)
            delivery.mark_outbound_retryable("r", token)
            self.assertEqual("paused", delivery.outbound_status("r", token))
        self.enqueue("a", 1)
        self.assertEqual(new, self.pending(20, ahead=1000))
        self.assertEqual("queued", delivery.outbound_status("other", other[0]))
        files.finish("r", self.task, "a")
        self.assertEqual("", files.state("r", self.task, "a", 5))
        self.assertEqual("active", files.state("r", self.task, "b", 5))

    def test_legacy_manual_retry_preserves_card_and_requeues_only_unconfirmed_indexes_once(self):
        import mqtt_bridge as bridge
        store = PeerChatStore(self.root / "peer.db")
        data = b"a" * (artifacts.ARTIFACT_CHUNK_BYTES * 9 + 17)
        digest = hashlib.sha256(data).hexdigest()
        key = "b" * 64
        file = artifacts.PreparedArtifact(key, self.task, "f", "f", "test://f", "application/octet-stream",
              len(data), digest, len(data), digest, 10, self.root / "f", transport_bytes=data)
        item = dict(name="f", artifact_id=key, artifact_uri=file.artifact_uri, sha256=digest, link_file=True)
        store.append(client_route_id="r", message_id=self.task, direction="outbound", content="original",
                     attachments=[item], delivery_status="file_failed")
        tokens = self.legacy(key, 10)
        delivery.acknowledge_outbound("r", tokens[1])
        self.upgrade()
        self.enterContext(patch("peer_chat_store.peer_chat_store", return_value=store))
        self.enterContext(patch.object(bridge, "get_client", return_value=dict(client_route_id="r", signal_name="phone")))
        self.enterContext(patch.object(bridge, "_topics_for_client", return_value=SimpleNamespace(send="topic")))
        self.enterContext(patch.object(bridge, "desktop_id", return_value="desktop"))
        self.enterContext(patch.object(bridge, "desktop_name", return_value="test"))
        self.enterContext(patch.object(bridge, "outbound_retry_wake_event"))
        self.enterContext(patch.object(artifacts, "artifact_for_redelivery", return_value=file))
        self.enterContext(patch.object(artifacts, "files_stored", return_value=False))
        self.assertEqual(0, bridge.retry_peer_files("other", self.task)["resumed"])
        with patch.object(bridge, "_receipt_binding_for_client", return_value="c" * 64):
            self.assertTrue(bridge.retry_peer_files("r", self.task)["unavailable"])
        self.assertEqual([], self.pending())
        with patch.object(bridge, "_receipt_binding_for_client", return_value=self.binding):
            self.assertEqual(1, bridge.retry_peer_files("r", self.task)["resumed"])
            self.assertEqual(0, bridge.retry_peer_files("r", self.task)["resumed"])
        card, = store.list_messages("r")
        self.assertEqual((self.task, "original", "sent"), (card["message_id"], card["content"], card["delivery_status"]))
        self.assertEqual(9, len(self.pending(20)))
        self.assertFalse(set(tokens).intersection(self.pending(20)))
        progress = PeerFiles()
        for block in delivery.pending_outbound(client_route_id="r", artifact_priority=90, artifact_limit=20):
            delivery.mark_outbound_sending("r", block["message_id"])
            delivery.prepare_file_wire(block, self.binding, "desktop", "phone",
                lambda e, remote_name: {"scheme":"signal","from":"desktop","to":"phone","body":"fixture"},
                on_prepare=progress.attach)
        self.assertEqual(set(range(10)) - {1}, {p[1] for p in progress.pending.values()})

    def test_paused_group_survives_restart_and_missing_chunk_requests_until_manual_retry(self):
        import mqtt_bridge as bridge
        store = PeerChatStore(self.root / "peer.db")
        name = "a" * 64
        tokens = self.enqueue(name, 3)
        store.append(client_route_id="r", message_id=self.task, direction="outbound", content="",
                     attachments=[dict(name="f", artifact_id=name, link_file=True)], delivery_status="sent")
        self.enterContext(patch("peer_chat_store.peer_chat_store", return_value=store))
        self.enterContext(patch.object(bridge, "peer_files", PeerFiles()))
        self.enterContext(patch.object(bridge, "list_clients", return_value=[]))
        self.enterContext(patch.object(bridge, "get_client", return_value={"client_route_id": "r"}))
        self.enterContext(patch.object(bridge.agent_task_manager, "get", return_value=None))
        with closing(delivery._connect()) as db:
            db.execute("UPDATE outbound_messages SET attempts=?,updated_at=0,status='published' WHERE message_id=?",
                       (delivery.OUTBOUND_MAX_ATTEMPTS, tokens[0]))
            db.commit()
        bridge.flush_outbound_messages(object())
        self.assertEqual("file_failed", store.get_message(self.task)["delivery_status"])
        artifact = SimpleNamespace(task_id=self.task, artifact_id=name, chunk_count=3)
        self.enterContext(patch.object(artifacts, "pending_artifacts_for_redelivery", return_value=[("r", artifact)]))
        with patch.object(artifacts, "artifact_chunk_payloads") as read:
            self.assertEqual(0, bridge.replay_pending_task_artifacts(object()))
            self.assertFalse(bridge._publish_task_artifacts(object(), {"_client_route_id": "r"}, [artifact],
                             common={"peer_chat": True}, chunk_indices=[1], durable=True))
            read.assert_not_called()
        self.assertEqual([], self.pending(ahead=500))

    def test_mismatched_task_or_digest_cannot_claim_a_stored_receipt(self):
        artifact = "a" * 64
        ledger = {artifacts._delivery_key(artifact, "r"): dict(task_id=self.task,
                  client_route_id="r", sha256="b"*64, state="pending")}
        with patch.object(artifacts, "_read_ledger", return_value=ledger):
            receipt = dict(task_id=self.task, artifact_id=artifact, sha256="b"*64, status="stored")
            for change in (dict(task_id="other"), dict(sha256="c"*64), dict(status="queued")):
                self.assertFalse(artifacts.acknowledge_artifact(dict(receipt, **change), client_route_id="r"))
            self.assertEqual("pending", next(iter(ledger.values()))["state"])

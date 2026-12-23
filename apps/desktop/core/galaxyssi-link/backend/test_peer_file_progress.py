from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

from artifact_delivery import _delivery_key
from peer_chat_store import PeerChatStore
from peer_delivery_status import project_files
from peer_file_progress import PeerFiles


class PeerFileTest(TestCase):
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.store = PeerChatStore(Path(root.name) / "peer.db")
        stub = patch("peer_chat_store.peer_chat_store", return_value=self.store)
        stub.start()
        self.addCleanup(stub.stop)
        self.progress = PeerFiles()

    def test_receipts_must_cover_card_and_each_file_on_same_route_in_either_order(self):
        files = [dict(name="item", artifact_id=c * 64, sha256=c * 64, link_file=True) for c in "ab"]
        for before in (True, False):
            message = self.store.append(client_route_id="r", direction="outbound", content="",
                                        attachments=files, delivery_status="queued")["message_id"]
            ledger = {_delivery_key(f["artifact_id"], "r"): dict(f, client_route_id="r", task_id=message,
                       state="stored") for f in files}
            with patch("artifact_delivery._read_ledger", return_value=ledger):
                if before:
                    self.assertEqual(project_files("r", message)["delivery_status"], "queued")
                self.store.mark_outbound_stored("r", message)
                entry = next(iter(ledger.values()))
                for key, value in (("state", "pending"), ("client_route_id", "other"), ("sha256", "bad")):
                    with patch.dict(entry, {key: value}):
                        self.assertEqual(project_files("r", message)["delivery_status"], "sent")
                self.assertEqual(project_files("r", message)["delivery_status"], "delivered")
                self.assertEqual(self.store.mark_outbound_stored("r", message)["delivery_status"], "delivered")

    def test_retry_does_not_inflate_progress_or_reuse_retired_replay_identity(self):
        p = dict(name="test", size_bytes=120, artifact_id="a"*64, chunk_index=0, chunk_size_bytes=100, task_id="t")
        first = self.progress.reserve("route", p)
        self.assertEqual(first, self.progress.reserve("route", p, repair=True))
        self.progress.path("route", first, "tail")
        self.progress.ack("other", first)
        self.assertEqual(0, self.progress.snapshot("route")[0]["received_bytes"])
        self.progress.ack("route", first)
        second = self.progress.reserve("route", p, repair=True)
        self.assertNotEqual(first, second)
        self.progress.path("route", second, "broker")
        self.progress.ack("route", second)
        sample, = self.progress.snapshot()
        self.assertEqual(sample["received_bytes"], 100)
        self.assertEqual(sample["path"], "Tailscale + MQTT")
        self.assertFalse(sample["complete"])

    def test_exhausted_file_reports_failure_then_late_receipt_recovers(self):
        item = dict(name="file", size_bytes=3, artifact_id="a"*64, sha256="b"*64, link_file=True)
        card = self.store.append(client_route_id="r", direction="outbound", content="",
                                 attachments=[item], delivery_status="queued")["message_id"]
        part = dict(item, chunk_index=0, chunk_size_bytes=3, task_id=card)
        token = self.progress.reserve("r", part)
        self.progress.exhausted(self.store, "r", token)
        self.assertEqual("file_failed_pending", self.store.get_message(card)["delivery_status"])
        self.assertEqual("file_failed", self.store.mark_outbound_stored("r", card)["delivery_status"])
        with patch("artifact_delivery.files_stored", return_value=True):
            self.assertEqual("delivered", project_files("r", card)["delivery_status"])

    def test_inbound_progress_is_scoped_and_deduplicated_until_import(self):
        p = dict(name="test", size_bytes=120, transfer_id="b"*64, chunk_index=1, chunk_size_bytes=100,
                 task_id="peer:1", type="input_attachment_chunk", conversation_id="peer:r")
        self.progress.inbound("other", p, "tail", False)
        self.assertFalse(self.progress.snapshot())
        for _ in range(2):
            self.progress.inbound("r", p, "tail", False)
        self.assertEqual(20, self.progress.snapshot()[0]["received_bytes"])
        self.progress.inbound("r", dict(p, chunk_index=0), "tail", True)
        self.assertTrue(self.progress.snapshot()[0]["complete"])
        self.progress.imported("r", [p])
        self.assertFalse(self.progress.snapshot())

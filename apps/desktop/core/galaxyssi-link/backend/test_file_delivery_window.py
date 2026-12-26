"""File outbox: isolated retry, receipt, upgrade and lane admission tests."""
import json
import socket
import tempfile
import time
import unittest
import uuid
from contextlib import closing
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import link_delivery as delivery
from link_protocol import make_envelope
from mqtt_delivery_envelope import content_hash, stored_receipt
from tailscale_link import TailServer


class FileWindowTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        db = patch.object(delivery, "DB_PATH", Path(directory.name) / "delivery.db")
        db.start()
        self.addCleanup(db.stop)
        self.binding = "a" * 64
        self.seals = []

    def enqueue(self):
        self.envelope = make_envelope({"type": "artifact_chunk", "data_b64": "test-marker"},
                                      source_id="desktop", target_id="phone")
        self.key = ("route", self.envelope["message_id"])
        delivery.queue_outbound(*self.key, "topic", "", priority=90, transport_traffic="chunk",
                                receipt_binding=self.binding, file_envelope=self.envelope)

    def pending(self, seconds=0, active=None):
        return delivery.pending_outbound(client_route_id="route", now=time.time() + seconds,
                                         artifact_priority=90, artifact_limit=4, file_grace=8,
                                         active_messages=active)

    def seal(self, envelope, remote_name):
        self.assertEqual(envelope, self.envelope)
        self.assertEqual(remote_name, "phone")
        packet = {"scheme": "signal", "from": "desktop", "to": remote_name, "body": str(len(self.seals))}
        self.seals.append(packet)
        return packet

    def reserve(self, seconds=0):
        block, = self.pending(seconds)
        self.assertTrue(block["deferred_file"])
        delivery.mark_outbound_sending(*self.key)
        return delivery.prepare_file_wire(block, self.binding, "desktop", "phone", self.seal)

    def test_lost_receipt_refreshes_signal_but_accepts_authenticated_late_ack_once(self):
        self.enqueue()
        with closing(delivery._connect()) as db:
            source, proof = db.execute("SELECT file_source,receipt_proof FROM outbound_messages").fetchone()
            self.assertNotIn("test-marker", source)
            self.assertFalse(proof)
        first = self.reserve()
        delivery.mark_outbound_published(*self.key)
        self.assertFalse(self.pending(6))
        self.assertFalse(self.pending(10, {self.key}))
        self.assertNotEqual(first, self.reserve(10))
        receipt = stored_receipt(self.key[1], content_hash(json.loads(first)))
        ack = delivery.acknowledge_verified_outbound
        self.assertFalse(ack("route", receipt, "b" * 64))
        self.assertFalse(ack("route", stored_receipt(self.key[1], "f" * 64), self.binding))
        self.assertTrue(ack("route", receipt, self.binding))
        self.assertFalse(ack("route", receipt, self.binding))
        self.assertFalse(self.pending(100))

    def test_admission_deferral_does_not_reseal_or_count_as_network_failure(self):
        self.enqueue()
        first = self.reserve()
        for _ in range(8):
            delivery.mark_outbound_deferred(*self.key)
            self.assertEqual(self.reserve(), first)
        self.assertEqual(len(self.seals), 1)
        delivery.mark_outbound_retryable(*self.key)
        self.assertNotEqual(first, self.reserve(10))

    def test_backoff_does_not_block_other_direct_chunks(self):
        self.enqueue()
        self.reserve()
        old = self.key
        delivery.mark_outbound_retryable(*old)
        self.enqueue()
        self.assertEqual([b["message_id"] for b in self.pending()], [self.key[1]])
        self.assertEqual([b["message_id"] for b in self.pending(10)], [old[1], self.key[1]])
        self.assertTrue(delivery._outbound_retry_due("published", 5, 0, 25, file_grace=8))
        self.assertFalse(delivery._outbound_retry_due("published", 5, 0, 25))

    def test_changed_pair_or_revocation_cannot_publish_reserved_file(self):
        self.enqueue()
        block, = self.pending()
        delivery.mark_outbound_sending(*self.key)
        with self.assertRaises(ValueError):
            delivery.prepare_file_wire(block, "b" * 64, "desktop", "phone", self.seal)
        self.assertFalse(self.seals)

        def revoke(envelope, remote_name):
            delivery.discard_route("route")
            return self.seal(envelope, remote_name)

        self.assertIsNone(delivery.prepare_file_wire(block, self.binding, "desktop", "phone", revoke))

    def test_old_marker_migrates_without_replacing_legacy_wire(self):
        delivery.queue_outbound("route", "old", "topic", "old-wire", priority=90, transport_traffic="chunk")
        with closing(delivery._connect()) as db:
            db.execute("ALTER TABLE outbound_messages DROP COLUMN file_source")
            db.execute("DELETE FROM delivery_metadata WHERE key='file_groups_v1'")
            version = db.execute("PRAGMA schema_version").fetchone()[0]
            db.execute("UPDATE delivery_metadata SET value=? WHERE key='initialized_schema'", (f"1:1:{version}",))
            db.commit()
        self.assertEqual([], self.pending())
        self.assertEqual(delivery.outbound_status("route", "old"), "paused")
        with closing(delivery._connect()) as db:
            wire, = db.execute("SELECT wire_payload FROM outbound_messages").fetchone()
            self.assertEqual(delivery._reveal(wire, "wire-payload"), "old-wire")
        self.enqueue()
        self.assertEqual(len(self.pending()), 1)

    def test_credits_adapt_to_lane_count_speed_and_ack_time(self):
        server = TailServer(None, None, None)
        lanes = {i: SimpleNamespace(ready=lambda: True, rate=0, ack_seconds=0) for i in range(4)}
        server.sessions["route"] = SimpleNamespace(ready=lambda: True, lanes=lanes)
        with patch.object(server, "current", return_value=True):
            self.assertEqual(server.file_budget("route"), (8, 8))
            for lane in lanes.values():
                lane.rate = 2_000_000
            self.assertEqual(server.file_budget("route"), (16, 8))
            for lane in lanes.values():
                lane.rate = 20_000
                lane.ack_seconds = 15
            self.assertEqual(server.file_budget("route"), (4, 24))
            lanes.clear()
            self.assertEqual(server.file_budget("route"), (1, 15))

    def test_live_pool_reserves_four_full_size_file_lanes_without_touching_control_socket(self):
        import mqtt_bridge as bridge
        from mqtt_peer_routes import PeerBinding, PeerRoutes
        from mqtt_pool_client import MqttPoolClient
        from tailscale_link import _Session
        from tests.mqtt_pool_fixture import ManualPool
        from tests.test_mqtt_durable_delivery import paired_client

        peer = paired_client("route")
        topic = bridge._topics_for_client(peer).send
        client = MqttPoolClient(classify_publication=lambda *_: None, pool_factory=ManualPool)
        self.addCleanup(client.disconnect)
        client.peer_routes = PeerRoutes(client)
        binding = PeerBinding(*bridge._chunk_peer_identity(peer), topic, frozenset({"up"}))
        client.peer_routes.replace([binding])
        parent = _Session(client.tail, self.enterContext(socket.socket()), binding, 1, b"test")
        parent.parallel = True
        client.tail.sessions["route"] = parent
        for i in range(4):
            lane = _Session(client.tail, self.enterContext(socket.socket()), binding, 1, b"test", parent, i)
            lane.parallel = lane.binary_down = True
            parent.lanes[i] = lane
        client._direct_changed()
        self.enterContext(patch.object(bridge, "list_clients", return_value=[peer]))
        self.enterContext(patch.object(bridge, "get_client", return_value=peer))
        self.enterContext(patch.object(bridge, "desktop_id", return_value="desktop"))
        self.enterContext(patch.object(bridge, "track_outbound_publish"))
        encrypt = self.enterContext(patch.object(bridge, "encrypt_signal_payload", return_value={
            "scheme": "signal", "from": "desktop", "to": peer["signal_name"], "body": "A" * 469000}))
        # A full old window is waiting for phone receipts, but every physical
        # lane is free. The next file must be able to use all four immediately.
        for i in range(8):
            token = str(uuid.uuid4())
            bridge._publish_to_registered_client(client, peer, dict(type="artifact_chunk",
                task_id="old", artifact_id="a"*64, chunk_index=i, message_id=token))
            delivery.mark_outbound_sending("route", token)
            delivery.mark_outbound_published("route", token)
        for i in range(6):
            bridge._publish_to_registered_client(client, peer, dict(type="artifact_chunk",
                task_id="new", artifact_id="b"*64, chunk_index=i))
        encrypt.assert_not_called()
        self.assertEqual(len(bridge.flush_outbound_messages(client)), 4)
        self.assertFalse(bridge.flush_outbound_messages(client))
        self.assertEqual(encrypt.call_count, 4)
        self.assertEqual({c.args[0]["payload"]["task_id"] for c in encrypt.call_args_list}, {"new"})
        self.assertTrue(parent.outbox.empty())
        for lane in parent.lanes.values():
            frame = lane.outbox.get_nowait()[2]
            self.assertEqual(frame[:1], b"B")
            self.assertEqual(len(frame), 11 + len(topic) + 524316)

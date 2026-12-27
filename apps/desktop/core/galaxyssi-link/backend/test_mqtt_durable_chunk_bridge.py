"""Actual Desktop ingress, pair AEAD and SQLite; Signal JNI is a durable fixture."""
import base64
import json
import struct
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import link_delivery
from link_protocol import seal_wire_packet
import mqtt_bridge as bridge
from mqtt_delivery_envelope import content_hash
from mqtt_durable_chunks import Chunk, DurableChunkAssembler
from mqtt_chunk_receipts import FIELD, Query
from tailscale_stream import STRIDE, StreamPacket
from mqtt_wire_chunking import encode_wire_payload
import test_mqtt_stored_dispatch as stored_fixture


class DurableChunkBridgeTest(unittest.TestCase):
    def setUp(self):
        self.base = stored_fixture.MqttStoredDispatchTest()
        self.base.setUp()
        self.addCleanup(self.base.doCleanups)
        self.base.wire["body"] = "x" * 700_000
        self.wire = json.dumps(self.base.wire, separators=(",", ":"))
        self.parts = [json.loads(value) for value in encode_wire_payload(self.wire)]
        self.store = DurableChunkAssembler(lambda: link_delivery._connect())
        self.base.stack.enter_context(patch.object(bridge, "inbound_chunk_assembler", self.store))
        self.scope = bridge._receipt_binding_for_client(self.base.paired)
        self.transfer = self.parts[0]["transfer_id"]

    def send(self, part, topic="current-receive-topic", broker="hivemq"):
        packet = SimpleNamespace(topic=topic, broker_id=broker, broker_generation=1,
            payload=seal_wire_packet(json.dumps(part), self.base.paired["link_secret"]).encode())
        bridge.on_message(object(), None, packet)

    def test_disconnect_and_topic_rotation_preserve_partial_then_handoff_once(self):
        self.send(self.parts[0])
        self.base.decrypt.assert_not_called()
        self.base.publish.assert_not_called()
        bridge._clear_mqtt_wire_transport_state()
        reopened = DurableChunkAssembler(lambda: link_delivery._connect())
        self.assertEqual((0,), reopened.stored_indices(self.scope, self.transfer))
        with patch.object(bridge, "inbound_chunk_assembler", reopened):
            self.send(self.parts[1], topic="next-receive-topic", broker="emqx")
        self.base.log.error.assert_not_called()
        self.base.decrypt.assert_called_once()
        self.base.handle.assert_called_once()
        self.assertEqual(content_hash(self.base.wire), link_delivery.stored_wire_receipt("pair", self.base.mid))
        self.assertEqual((), reopened.stored_indices(self.scope, self.transfer))
        for part in self.parts:
            self.send(part, broker="mosquitto")
        self.base.decrypt.assert_called_once()
        self.base.handle.assert_called_once()
        self.assertEqual(("dispatched", 1), self.base.state())

    def test_stream_ingress_resumes_on_mqtt_and_hands_off_once(self):
        parts = [json.loads(p) for p in encode_wire_payload(
            self.wire, direct_limit_bytes=60 * 1024, chunk_data_bytes=STRIDE)]
        first = Chunk.parse(parts[0])
        query = Query(first.transfer, first.manifest_hash, first.count, "b" * 32)
        client = Mock(spec=bridge.MqttPoolClient)
        routes = client.peer_routes = Mock()
        routes.handle_verified.return_value = False
        routes.accept_delivery_receipt.return_value = (False, False)
        routes.chunk_ingress.return_value = True
        header = json.dumps({FIELD: query.wire(), "from": "phone", "to": "desktop",
                             "total": len(self.wire), "first": 0}).encode()
        raw = struct.pack(">H", len(header)) + header + self.wire.encode()[:11 * STRIDE]
        sealed = seal_wire_packet(raw, self.base.paired["link_secret"])
        msg = SimpleNamespace(topic="up", broker_id="tail", broker_generation=1,
                              payload=StreamPacket(base64.urlsafe_b64decode(sealed + "==")))
        with patch.object(bridge, "_queue_inbound_message", return_value=True) as queue:
            self.assertTrue(bridge.on_mqtt_message(client, None, msg))
            queued = queue.call_args.args[2]
            msg.broker_id = "emqx"
            self.assertFalse(bridge.on_mqtt_message(client, None, msg))
            msg.payload = bytes(msg.payload)
            self.assertFalse(bridge.on_mqtt_message(client, None, msg))
            queue.assert_called_once()
        routes.chunk_ingress.return_value = False
        bridge.on_message(client, None, queued)
        self.assertEqual((), self.store.stored_indices(self.scope, first.transfer))
        routes.chunk_ingress.return_value = True
        bridge.on_message(client, None, queued)
        self.base.log.error.assert_not_called()
        self.assertEqual(tuple(range(11)), self.store.stored_indices(self.scope, first.transfer))
        for part in parts[10:]:
            part[FIELD] = query.wire()
            bridge.on_message(client, None, SimpleNamespace(topic="up", broker_id="emqx", broker_generation=2,
                payload=seal_wire_packet(json.dumps(part), self.base.paired["link_secret"]).encode()))
        bridge.on_message(client, None, queued)
        self.base.log.error.assert_not_called()
        self.base.decrypt.assert_called_once()
        self.base.handle.assert_called_once()
        self.assertEqual(("dispatched", 1), self.base.state())

    def test_file_lane_durably_stages_then_hands_off_to_signal_once(self):
        parts = [json.loads(p) for p in encode_wire_payload(
            self.wire, direct_limit_bytes=60 * 1024, chunk_data_bytes=STRIDE)]
        first = Chunk.parse(parts[0])
        query = Query(first.transfer, first.manifest_hash, first.count, "e" * 32)
        client = Mock(spec=bridge.MqttPoolClient)
        routes = client.peer_routes = Mock()
        routes.handle_verified.return_value = False
        routes.accept_delivery_receipt.return_value = (False, False)
        routes.chunk_ingress.return_value = True
        with patch.object(bridge, "_queue_inbound_message", return_value=True) as queue:
            for index in range(0, first.count, 3):
                header = json.dumps({FIELD: query.wire(), "from": "phone", "to": "desktop",
                                     "total": len(self.wire), "first": index}).encode()
                raw = struct.pack(">H", len(header)) + header + self.wire.encode()[index * STRIDE:(index + 3) * STRIDE]
                sealed = seal_wire_packet(raw, self.base.paired["link_secret"])
                packet = StreamPacket(base64.urlsafe_b64decode(sealed + "=="))
                packet.lane_slot = index % 4
                msg = SimpleNamespace(topic="up", broker_id="tail", broker_generation=1, payload=packet)
                self.assertTrue(bridge.on_mqtt_message(client, None, msg))
                _, key, queued = queue.call_args.args
                self.assertEqual("file:phone", key)
                self.assertEqual(index % 4, queued.stream_lane)
                bridge.on_message(client, None, queued)
                self.base.decrypt.assert_not_called()
            _, key, ready = queue.call_args.args
            self.assertEqual("signal:phone", key)
            self.assertEqual(self.wire, ready.assembled)
            self.assertEqual(tuple(range(first.count)), self.store.stored_indices(self.scope, first.transfer))
            routes.chunk_ingress.return_value = False
            bridge.on_message(client, None, ready)
            self.base.decrypt.assert_not_called()
            routes.chunk_ingress.return_value = True
            bridge.on_message(client, None, ready)
            bridge.on_message(client, None, ready)
        self.base.log.error.assert_not_called()
        self.base.decrypt.assert_called_once()
        self.base.handle.assert_called_once()
        self.assertEqual(("dispatched", 1), self.base.state())

    def test_real_pool_checkpoints_while_peer_signal_lane_is_busy(self):
        client = Mock(spec=bridge.MqttPoolClient)
        routes = client.peer_routes = Mock()
        routes.handle_verified.return_value = False
        routes.accept_delivery_receipt.return_value = (False, False)
        routes.chunk_ingress.return_value = True
        blocked, release, staged = threading.Event(), threading.Event(), threading.Event()
        def process(item):
            if item is None:
                blocked.set()
                release.wait(15)
            else:
                bridge.on_message(item[0], None, item[1])
                if item[1].assembled is None and item[1].stream.chunks[-1].index == first.count - 1:
                    staged.set()
        pool = bridge.InboundRoutePool(process)
        self.addCleanup(pool.close)
        parts = encode_wire_payload(self.wire, direct_limit_bytes=60 * 1024, chunk_data_bytes=STRIDE)
        first = Chunk.parse(json.loads(parts[0]))
        query = Query(first.transfer, first.manifest_hash, first.count, "f" * 32)
        with patch.object(bridge, "inbound_route_pool", pool), patch.object(bridge, "inbound_route_accepting", True):
            try:
                self.assertEqual("accepted", pool.submit("signal:phone", None, 256))
                self.assertTrue(blocked.wait(5))
                for index in range(0, first.count, 3):
                    header = json.dumps({FIELD: query.wire(), "from": "phone", "to": "desktop",
                                         "total": len(self.wire), "first": index}).encode()
                    raw = struct.pack(">H", len(header)) + header + self.wire.encode()[index * STRIDE:(index + 3) * STRIDE]
                    sealed = seal_wire_packet(raw, self.base.paired["link_secret"])
                    packet = StreamPacket(base64.urlsafe_b64decode(sealed + "=="))
                    msg = SimpleNamespace(topic="up", broker_id="tail", broker_generation=1, payload=packet)
                    self.assertTrue(bridge.on_mqtt_message(client, None, msg))
                self.assertTrue(staged.wait(8))
                self.assertEqual(tuple(range(first.count)), self.store.stored_indices(self.scope, first.transfer))
                self.assertEqual(1, pool.snapshot()["pending"])
                self.base.decrypt.assert_not_called()
                self.base.handle.assert_not_called()
            finally:
                release.set()
                self.assertTrue(pool.wait_idle(8))
        self.base.log.error.assert_not_called()
        self.base.decrypt.assert_called_once()
        self.base.handle.assert_called_once()

    def test_corrupt_first_copy_cannot_poison_the_durable_transfer(self):
        self.send({**self.parts[0], "data": base64.b64encode(b"invalid").decode()})
        self.base.decrypt.assert_not_called()
        self.assertEqual((), self.store.stored_indices(self.scope, self.transfer))
        for part in self.parts:
            self.send(part)
        self.base.handle.assert_called_once()

    def test_completed_wire_survives_missing_signal_handoff_without_reuploading_all_parts(self):
        self.base.decrypt.side_effect = lambda *_args, **_kwargs: self.base.envelope
        for part in self.parts:
            self.send(part)
        self.base.handle.assert_not_called()
        self.base.publish.assert_not_called()
        self.assertEqual((0, 1), self.store.stored_indices(self.scope, self.transfer))
        self.base.decrypt.side_effect = self.base.receive
        self.send(self.parts[-1])
        self.base.handle.assert_called_once()
        self.assertEqual((), self.store.stored_indices(self.scope, self.transfer))


if __name__ == "__main__":
    unittest.main()

"""Run the durable file sender with two disposable, real Signal sidecars."""
import base64
import hashlib
import importlib.util
import json
import os
import secrets
import shutil
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import galaxyssi_client as client
import link_delivery as delivery
import signal_receive_dispatch as dispatch
from artifact_delivery import ARTIFACT_CHUNK_BYTES, PreparedArtifact, artifact_chunk_payloads
from link_protocol import make_envelope, open_wire_bytes, seal_wire_packet
from mqtt_delivery_envelope import content_hash, stored_receipt


class FileDeliveryLiveTest(unittest.TestCase):
    def peer(self, name):
        spec = importlib.util.spec_from_file_location(name, client.__file__)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        module.SIDECAR_PORT = 0
        module.SIGNAL_STORE_PATH = self.root / name / "state.db"
        self.addCleanup(module.stop_signal_sidecar)
        return module

    def test_lost_block_after_session_traffic(self):
        if not client.SIDECAR_SCRIPT.is_file() or not (shutil.which("java") or os.getenv("JAVA_HOME")):
            self.skipTest("Requires installDist sidecar and Java")
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.enterContext(patch.object(delivery, "DB_PATH", self.root / "delivery.db"))
        a, b = self.peer("test_sender"), self.peer("test_receiver")
        sender, target = a.desktop_id(), b.desktop_id()
        a.replace_peer_signal_bundle(b.get_signal_bundle(), target)
        binding = secrets.token_hex(32)
        secret = secrets.token_urlsafe(32)

        def exchange(src, dst, payload, source, dest):
            envelope = make_envelope(payload, source_id=source, target_id=dest)
            packet = src.encrypt_signal_payload(envelope, dest)
            return dst.decrypt_signal_envelope(dict(packet, _client_route_id=source), source)["payload"]

        self.assertEqual(exchange(a, b, {"start": 1}, sender, target), {"start": 1})
        self.assertEqual(exchange(b, a, {"ready": 1}, target, sender), {"ready": 1})
        count = min(74, max(3, int(os.getenv("GALAXYSSI_FILE_TEST_BLOCKS", "3"))))
        content = os.urandom(ARTIFACT_CHUNK_BYTES * count - 127)
        digest = hashlib.sha256(content).hexdigest()
        artifact = PreparedArtifact("a" * 32, "test", "test.dat", "test.dat", "test://file",
            "application/octet-stream", len(content), digest, len(content), digest, count,
            self.root / "test.dat", transport_bytes=content)
        ids = []
        for payload in artifact_chunk_payloads(artifact):
            envelope = make_envelope(payload, source_id=sender, target_id=target)
            ids.append(envelope["message_id"])
            delivery.queue_outbound("route", ids[-1], "topic", "", priority=90,
                transport_traffic="chunk", receipt_binding=binding, file_envelope=envelope)

        received = {}
        missing = min(16, count - 2)
        lost_wire = None
        for turn in range(count + 1):
            retry = turn == count
            # Advance only the outbox clock, without sleeping or changing the OS clock.
            block, = delivery.pending_outbound(client_route_id="route", artifact_priority=90,
                artifact_limit=2 if turn > missing else 1, file_grace=8, now=time.time() + 9 if retry else 0)
            message = block["message_id"]
            self.assertEqual(message, ids[missing if retry else turn])
            delivery.mark_outbound_sending("route", message)
            wire = delivery.prepare_file_wire(block, binding, sender, target, a.encrypt_signal_payload)
            delivery.mark_outbound_published("route", message)
            if turn == missing:
                lost_wire = wire
                self.assertEqual(exchange(a, b, {"chat": 1}, sender, target), {"chat": 1})
                continue
            if retry:
                self.assertNotEqual(wire, lost_wire)
            encoded = seal_wire_packet(wire, secret)
            binary = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4))
            packet = json.loads(open_wire_bytes(binary, secret))
            result = b.decrypt_signal_envelope(dict(packet, _client_route_id=sender), sender)
            self.assertEqual(result["message_id"], message)
            item = result["payload"]
            self.assertNotIn(item["chunk_index"], received)
            proof = content_hash(packet)
            delivery.bind_ciphertext(sender, hashlib.sha256(wire.encode()).hexdigest(), message,
                                     receipt_hash=proof)
            with dispatch.DispatchGuard(sender, message) as guard:
                claim = dispatch.begin(guard, result)
                received[item["chunk_index"]] = base64.b64decode(item["data_b64"], validate=True)
                dispatch.finish(guard, claim)
            receipt = stored_receipt(message, delivery.stored_wire_receipt(sender, message))
            reply = exchange(b, a, receipt, target, sender)
            self.assertTrue(delivery.acknowledge_verified_outbound("route", reply, binding))
        self.assertFalse(delivery.pending_outbound(now=time.time() + 100))
        self.assertTrue(content == b"".join(received[i] for i in range(count)))
        print(f"FILE_ROUNDTRIP_OK bytes={len(content)} verified={len(received)} lost={missing+1} retry=1")

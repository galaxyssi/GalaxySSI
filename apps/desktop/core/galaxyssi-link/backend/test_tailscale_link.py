"""Isolated tests: loopback sockets, ephemeral preferences, no user pairing or broker."""
from pathlib import Path
import socket
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from mqtt_multipath_policy import Traffic
from mqtt_peer_routes import PeerBinding, PeerRoutes
from mqtt_pool_client import MqttPoolClient
from tailscale_link import MAGIC, TailServer, _Session, local_address, read, tag
from tests.mqtt_pool_fixture import ManualPool


class TailscaleLinkTest(unittest.TestCase):
    def setUp(self):
        self.client = MqttPoolClient(classify_publication=lambda *args: self.routes.classify(*args),
                                     pool_factory=ManualPool)
        self.addCleanup(self.client.disconnect)
        self.routes = PeerRoutes(self.client)
        self.binding = PeerBinding("phone", "a" * 64, "b" * 64, "k" * 43, "down", frozenset({"up"}))
        self.routes.replace([self.binding])
        self.client.subscribe("up")
        self.server = self.client.tail
        listener = socket.socket()
        self.addCleanup(listener.close)
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        self.peer = socket.create_connection(listener.getsockname(), timeout=3)
        self.addCleanup(self.peer.close)
        accepted, _ = listener.accept()
        self.worker = threading.Thread(target=self.server.serve, args=(accepted, None), daemon=True)
        self.worker.start()
        self.assertEqual(MAGIC, read(self.peer, len(MAGIC)))
        self.nonce = b"x" * 32
        self.seed = read(self.peer, 32) + self.nonce

    def authenticate(self):
        ready = threading.Event()
        self.client.on_connect = lambda *_: ready.set()
        key = self.binding.secret.encode()
        self.peer.sendall(self.nonce + tag(key, b"phone", self.seed))
        session = tag(key, b"session", self.seed)
        self.assertEqual(tag(session, b"desktop", self.seed), read(self.peer, 32))
        self.assertFalse(self.routes.ready("phone"))
        self.peer.sendall(tag(session, b"ready", self.seed))
        self.assertTrue(ready.wait(3))
        self.assertTrue(self.routes.ready("phone"))

    def test_unsent_file_packets_yield_without_reordering_either_lane(self):
        session = _Session(self.server, self.peer, self.binding, 1, b"fixture")
        session.send("down", b"part-a", "first", chunk=True)
        session.send("down", b"command", "second")
        session.send("down", b"part-b", "third", chunk=True)
        session.send("down", b"chat", "fourth")
        frames = [session.outbox.get_nowait()[2] for _ in range(4)]
        self.assertEqual([b"command", b"chat", b"part-a", b"part-b"], [f[15:] for f in frames])
        self.assertEqual([2, 4, 1, 3], [int.from_bytes(f[1:9], "big") for f in frames])

    def test_no_business_readiness_for_wrong_pair(self):
        self.peer.sendall(self.nonce + tag(b"j" * 43, b"phone", self.seed))
        self.worker.join(3)
        self.assertFalse(self.worker.is_alive())
        self.assertFalse(self.client.is_connected())

    def test_unsent_packets_do_not_expire_while_waiting_for_file_writes(self):
        session = _Session(self.server, self.peer, self.binding, 1, b"fixture")
        session.send("down", b"queued", "first", chunk=True)
        with patch("tailscale_link.time.monotonic", return_value=session.last_seen + 20):
            self.assertTrue(session.ready())
        with patch("tailscale_link.time.monotonic", return_value=session.last_seen + 31):
            self.assertFalse(session.ready())
        self.assertFalse(self.routes.ready("phone"))

    def test_direct_without_broker_and_pair_removal(self):
        self.authenticate()
        self.assertEqual({}, self.client.ready_path_generations({"up"}))
        self.assertEqual({"up"}, self.client.active_topics())
        self.assertEqual([], self.client._pool.sent)
        for traffic in Traffic:
            for size in (128, 65537, 512000, 1048576):
                plan = self.client.policy.plan("phone", "msg", traffic, size, {"up"}, now=1)
                self.assertEqual(["tail"], [item.broker_id for item in plan])
                self.assertFalse(self.client.policy.plan("other", "msg", traffic, size, {"up"}, now=1))
        with patch("mqtt_peer_routes.forget_route"):
            self.routes.replace([])
        self.worker.join(3)
        self.assertFalse(self.worker.is_alive())
        self.assertFalse(self.routes.ready("phone"))
        self.assertFalse(self.client.is_connected())

    def test_secondary_socket_cannot_replace_primary_and_is_revoked_with_it(self):
        self.authenticate()
        parent = self.server.sessions["phone"]
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            with socket.create_connection(listener.getsockname(), timeout=3) as client:
                accepted, _ = listener.accept()
                worker = threading.Thread(target=self.server.serve, args=(accepted, None), daemon=True)
                worker.start()
                self.assertEqual(MAGIC, read(client, len(MAGIC)))
                nonce = b"GSSILANE" + b"x" * 24
                seed = read(client, 32) + nonce
                client.sendall(nonce + tag(parent.key, b"phone", seed))
                key = tag(parent.key, b"session", seed)
                self.assertEqual(tag(key, b"desktop", seed), read(client, 32))
                client.sendall(tag(key, b"ready", seed))
                client.settimeout(7)
                self.assertEqual(b"P", read(client, 5)[-1:])
                self.assertIs(self.server.sessions["phone"], parent)
                self.assertIsNotNone(parent.bulk)
                self.assertEqual(1, self.server.status()["connected"])
                self.assertEqual(1, self.server.status()["bulk_connected"])
                self.assertEqual(parent.generation, parent.bulk.generation)
                self.assertNotEqual(next(parent.sequence), next(parent.bulk.sequence))
                self.peer.close()
                worker.join(3)
                self.assertFalse(worker.is_alive())

    def test_disable_closes_sessions_and_preserves_preference(self):
        self.authenticate()
        with tempfile.TemporaryDirectory() as folder:
            marker = self.server.preference = Path(folder) / "mqtt-only"
            self.server.configure(False)
            self.worker.join(3)
            self.assertTrue(marker.exists())
            self.assertFalse(self.server.status()["enabled"])
            self.assertIsNone(self.server.generation("phone"))
            self.server.configure(True)
            self.assertFalse(marker.exists())
            self.assertFalse(self.routes.ready("phone"))

    def test_no_listener_on_lan_loopback_or_wildcard(self):
        with patch("tailscale_link.subprocess.run") as run:
            for address in (b"0.0.0.0", b"127.0.0.1", b"192.168.0.1", b"100.128.0.0", b"", b"::"):
                run.return_value = Mock(stdout=address)
                self.assertEqual("", local_address())
            run.return_value = Mock(stdout=b"100.101.102.103\n")
            self.assertEqual("100.101.102.103", local_address())
            run.side_effect = FileNotFoundError()
            self.assertEqual("", local_address())

"""Isolated tests: loopback sockets, ephemeral preferences, no user pairing or broker."""
from pathlib import Path
import socket
import tempfile
import threading
import time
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

    def test_binary_writes_have_live_ack_deadlines_before_socket_returns(self):
        session = _Session(self.server, self.peer, self.binding, 1, b"fixture")
        session.binary_down = True
        session.send("down", b"A" * 64, "file", chunk=True)
        self.assertIsNone(session.pending[1][1])
        def blocked_write(frame):
            self.assertEqual(b"B", frame[4:5])
            self.assertIsNotNone(session.pending[1][1])
            raise OSError("test disconnect")
        with patch.object(self.server, "current", return_value=True), patch.object(session, "sock") as sock:
            sock.fileno.return_value = 1
            sock.sendall.side_effect = blocked_write
            session.write_loop()
            sock.sendall.assert_called_once()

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
                self.assertEqual([0], list(parent.lanes))
                self.assertEqual(1, self.server.status()["connected"])
                self.assertEqual(1, self.server.status()["bulk_connected"])
                self.assertEqual(parent.generation, parent.lanes[0].generation)
                self.assertNotEqual(next(parent.sequence), next(parent.lanes[0].sequence))
                self.peer.close()
                worker.join(3)
                self.assertFalse(worker.is_alive())

    def test_replacing_one_file_socket_keeps_other_sockets_and_primary(self):
        from tailscale_link import LANE_MARKER, PARALLEL_PREFIX
        self.assertTrue(self.seed.startswith(PARALLEL_PREFIX))
        self.authenticate()
        parent = self.server.sessions["phone"]

        def attach(slot):
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                client = socket.create_connection(listener.getsockname(), timeout=3)
                self.addCleanup(client.close)
                accepted, _ = listener.accept()
            previous = parent.lanes.get(slot)
            worker = threading.Thread(target=self.server.serve, args=(accepted, None), daemon=True)
            worker.start()
            self.assertEqual(MAGIC, read(client, len(MAGIC)))
            nonce = (LANE_MARKER + bytes([slot])).ljust(32, b"x")
            seed = read(client, 32) + nonce
            client.sendall(nonce + tag(parent.key, b"phone", seed))
            key = tag(parent.key, b"session", seed)
            self.assertEqual(tag(key, b"desktop", seed), read(client, 32))
            client.sendall(tag(key, b"ready", seed))
            deadline = time.monotonic() + 3
            while time.monotonic() < deadline:
                with self.server.lock:
                    current = parent.lanes.get(slot)
                    if current is not None and current is not previous:
                        return current, worker
                time.sleep(0.01)
            self.fail("No authenticated file socket")

        lanes = [attach(i) for i in range(4)]
        replacement, _ = attach(2)
        lanes[2][1].join(3)
        self.assertFalse(lanes[2][1].is_alive())
        self.assertFalse(self.server.current(lanes[2][0]))
        self.assertIs(parent.lanes[2], replacement)
        for index in (0, 1, 3):
            self.assertIs(parent.lanes[index], lanes[index][0])
        self.assertEqual(4, self.server.status()["bulk_lanes"])
        self.assertEqual(parent.generation, self.server.generation("phone"))

    def test_files_prefer_draining_lanes_and_share_one_window(self):
        from tailscale_link import WINDOW
        parent = _Session(self.server, self.peer, self.binding, 1, b"fixture")
        for slot in range(4):
            parent.lanes[slot] = _Session(self.server, self.peer, self.binding, 1, b"lane", parent, slot)
        for index in range(WINDOW):
            chosen = parent.file_lane()
            self.assertEqual(index % 4, chosen.slot)
            chosen.send("down", b"block", str(index), chunk=True)
        self.assertIsNone(parent.file_lane())
        drained = parent.lanes[2]
        ack = next(iter(drained.pending))
        drained.pending.pop(ack)
        drained.sizes.pop(ack)
        self.assertIs(drained, parent.file_lane())
        self.assertIsNotNone(parent.send("down", b"text", "control"))
        drained.last_seen -= 60
        self.assertIs(drained, parent.file_lane())
        drained.last_seen -= 31
        self.assertIsNot(drained, parent.file_lane())

    def test_lost_file_sockets_do_not_block_control_or_silently_move_to_the_control_socket(self):
        self.authenticate()
        parent = self.server.sessions["phone"]
        with self.server.lock:
            parent.parallel = True
            parent.lanes_lost_at = parent.last_seen
            self.assertTrue(self.server.files_busy("phone"))
            self.assertIsNone(self.server.publish(parent.generation, "down", b"data", "file", chunk=True))
            with patch("tailscale_link.time.monotonic", return_value=parent.last_seen + 21):
                self.assertTrue(self.server.files_stalled("phone"))
                self.assertIsNotNone(self.server.publish(parent.generation, "down", b"control", "text"))

    def test_late_file_ack_does_not_abandon_a_healthy_control_channel(self):
        self.authenticate()
        parent = self.server.sessions["phone"]
        with self.server.lock:
            lane = _Session(self.server, self.peer, self.binding, parent.generation, b"lane", parent)
            parent.lanes[0] = lane
            try:
                sent_at = parent.file_ack
                lane.send("down", b"test", "file", chunk=True)
                key = next(iter(lane.pending))
                lane.pending[key] = lane.pending[key][0], sent_at
                with patch("tailscale_link.time.monotonic", return_value=sent_at + 21):
                    self.assertTrue(self.server.files_stalled("phone"))
                    self.assertFalse(self.server.files_stalled("other"))
                    self.assertEqual(parent.generation, self.server.generation("phone"))
                    parent.file_ack = sent_at + 20
                    self.assertFalse(self.server.files_stalled("phone"))
            finally:
                parent.lanes.clear()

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

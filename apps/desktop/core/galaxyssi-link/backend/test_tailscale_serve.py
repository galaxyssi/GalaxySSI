"""Private TCP forwarding: mock CLI, real loopback sockets and Link authentication."""
from pathlib import Path
import socket
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from tailscale_link import MAGIC, PORT, TailServer, read, tag
from tailscale_serve import TailnetForwarder, _configs


class PrivateForwarderTest(unittest.TestCase):
    address = "100.100.101.102"

    def setUp(self):
        self.link = TailServer(lambda *_: None, lambda *_: None, lambda: None)
        self.addCleanup(self.link.close)
        self.link.replace([SimpleNamespace(scope="synthetic", secret="s" * 43)])

    def open(self):
        self.link.use_serve = True
        with patch("tailscale_link.TailnetForwarder") as factory:
            self.link._open_listener(self.address, True)
        local = self.link.listener.getsockname()
        self.assertEqual("127.0.0.1", local[0])
        self.assertNotEqual(PORT, local[1])
        self.assertEqual((PORT, local[1]), factory.call_args.args[1:])
        return local, factory.return_value

    def test_forwarding_does_not_grant_pair_or_skip_challenge(self):
        local, child = self.open()
        with socket.create_connection(local, timeout=3) as peer:
            peer.sendall(f"PROXY TCP4 100.64.0.9 {self.address} 4321 {local[1]}\r\n".encode())
            self.assertEqual(MAGIC, read(peer, len(MAGIC)))
            seed = read(peer, 32) + b"n" * 32
            self.assertIsNone(self.link.generation("synthetic"))
            key = b"s" * 43
            peer.sendall(seed[32:] + tag(key, b"phone", seed))
            session = tag(key, b"session", seed)
            self.assertEqual(tag(session, b"desktop", seed), read(peer, 32))
            peer.sendall(tag(session, b"ready", seed))
            peer.sendall(b"\x00\x00\x00\x09" + b"A" + bytes(8) + bytes(32))
            self.assertFalse(peer.recv(1))
        self.link.close()
        child.close.assert_called_once()
        self.assertIsNone(self.link.generation("synthetic"))

    def test_reject_missing_or_invalid_proxy_before_link(self):
        local, _ = self.open()
        for header in ["UNKNOWN", "X" * 110, "PROXY TCP4 10.0.0.1 100.100.101.102 123 42974",
                       "PROXY TCP4 100.100.0.3 100.100.0.2 123 42974",
                       "PROXY TCP4 100.100.0.3 100.100.101.102 0 42974"]:
            with socket.create_connection(local, timeout=3) as peer:
                peer.sendall((header + "\r\n").encode())
                try:
                    self.assertFalse(peer.recv(1))
                except ConnectionResetError:
                    pass
        self.assertFalse(self.link.sessions)

    def test_existing_port_or_funnel_never_modified(self):
        with self.assertRaises(ValueError):
            list(_configs({"AllowFunnel": {"host:443": True}}))
        with patch("tailscale_serve._status", return_value=[{}, {str(PORT): {}}]), \
                patch("tailscale_serve.subprocess.Popen") as start:
            with self.assertRaises(OSError):
                TailnetForwarder("tailscale", PORT, 45000)
            start.assert_not_called()

    def test_private_rule_is_foreground_and_owned(self):
        target = "127.0.0.1:45000"
        status = [{str(PORT): {"TCPForward": target, "ProxyProtocol": 1}}]
        with patch("tailscale_serve._status", side_effect=[[{}], status]), \
                patch("tailscale_serve.subprocess.Popen") as start, \
                patch("windows_process_job.WindowsProcessJob") as job:
            start.return_value.poll.return_value = None
            rule = TailnetForwarder("tailscale", PORT, 45000)
            self.assertEqual(["tailscale", "serve", "--tcp=42974", "--proxy-protocol=1",
                              f"tcp://{target}"], start.call_args.args[0])
            job.return_value.assign.assert_called_once_with(start.return_value)
            rule.close()
            job.return_value.close.assert_called_once()

    def test_disabling_link_closes_forwarder_but_keeps_serve_choice(self):
        with tempfile.TemporaryDirectory() as folder, patch("tailscale_link.os") as platform:
            platform.name = "nt"
            self.link.preference = Path(folder) / "mqtt-only"
            self.link.configure(True, serve=True)
            _, child = self.open()
            self.link.configure(False)
            child.close.assert_called_once()
            self.assertTrue((Path(folder) / "tailscale-serve").exists())
            self.assertIsNone(self.link.listener)
            self.link.configure(True, serve=False)
            self.assertFalse((Path(folder) / "tailscale-serve").exists())

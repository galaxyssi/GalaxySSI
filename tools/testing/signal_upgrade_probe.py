"""Run old/new installed JVM sidecars with isolated stores, keys and loopback ports."""
import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4


class Endpoint:
    def __init__(self, path):
        self.path = path
        self.key = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode()
        self.process = None
        self.http = build_opener(ProxyHandler({}))

    def start(self, lib):
        self.stop()
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        self.url = f"http://127.0.0.1:{port}"
        self.instance = secrets.token_hex(32)
        self.process = subprocess.Popen(
            ["java", "-cp", str(lib / "*"), "com.galaxyssi.link.SignalSidecar"],
            env=dict(os.environ, GALAXYSSI_LINK_PORT=str(port), GALAXYSSI_LINK_STORE_PATH=str(self.path),
                     GALAXYSSI_LINK_TOKEN=self.instance, GALAXYSSI_LINK_OWNER_PID=str(os.getpid()),
                     GALAXYSSI_LINK_STORAGE_KEY=self.key), stdout=subprocess.DEVNULL)
        deadline = time.monotonic() + 20
        while self.process.poll() is None and time.monotonic() < deadline:
            try:
                self.bundle = self.call("bundle")
                self.name = "desktop_" + self.bundle["identityKeySha256"][:16]
                return
            except OSError:
                time.sleep(.1)
        raise RuntimeError("isolated sidecar failed to start")

    def stop(self):
        if self.process is not None:
            self.process.terminate()
            self.process.wait(timeout=10)

    def call(self, method, data=None):
        request = Request(self.url + "/" + method, None if data is None else json.dumps(data).encode(),
                          {"Content-Type": "application/json", "X-GalaxySSI-Instance": self.instance})
        with self.http.open(request, timeout=5) as response:
            return json.load(response)

    def encrypt(self, peer):
        now = int(time.time() * 1000)
        plain = json.dumps(dict(protocol="galaxyssi-link", version=2, source_id=self.name, target_id=peer.name,
                                message_id=str(uuid4()), sent_at=now, expires_at=now + 300000,
                                payload={"type": "text", "content": "synthetic upgrade check"}))
        return plain, self.call("encrypt", {"plaintext": plain, "remoteName": peer.name})

    def receive(self, peer, packet):
        plain, wire = packet
        result = self.call("decrypt", dict(wire, remoteName=peer.name, linkScope="synthetic"))
        if result.get("plaintext") != plain:
            raise AssertionError("authenticated plaintext mismatch")


def scenario(root, first, second, upgraded):
    a, b = Endpoint(root / "a.db"), Endpoint(root / "b.db")
    try:
        a.start(first)
        b.start(second)
        a.call("replace-peer", {"remoteName": b.name, "bundle": b.bundle})
        b.receive(a, a.encrypt(b))
        a.receive(b, b.encrypt(a))
        pending = a.encrypt(b)
        previous = b.name
        b.start(upgraded)
        if previous != b.name:
            raise AssertionError("identity changed on upgrade")
        b.receive(a, pending)
        a.receive(b, b.encrypt(a))
    finally:
        a.stop()
        b.stop()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("old_lib", type=Path)
    parser.add_argument("new_lib", type=Path)
    args = parser.parse_args()
    for local, remote in ((args.old_lib, args.old_lib), (args.old_lib, args.new_lib),
                          (args.new_lib, args.old_lib)):
        with tempfile.TemporaryDirectory() as directory:
            scenario(Path(directory), local.resolve(), remote.resolve(), args.new_lib.resolve())
    print("PASS old/old upgrade, old/new and new/old establishment, pending ciphertext and persisted reply")

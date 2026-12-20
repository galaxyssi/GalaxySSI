"""Pair-scoped duplex transport for sealed GalaxySSI Link packets, never a LAN listener."""
import hashlib
import hmac
import ipaddress
import itertools
import os
from pathlib import Path
import queue
import secrets
import shutil
import socket
import struct
import subprocess
import threading
import time

from mqtt_broker_catalog import CATALOG
from mqtt_broker_pool import Ingress, PublishReceipt, publish_packet_bytes
from mqtt_multipath_policy import PhysicalKey

PORT = 42974
NETWORK = ipaddress.ip_network("100.64.0.0/10")
LIMIT = CATALOG["limits"]["encoded_packet_bytes"]
WINDOW = CATALOG["limits"]["global_inflight_packets"]
MAGIC = b"GalaxySSI/Tail/1\0"


def local_address():
    if os.name == "nt":
        exe = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Tailscale" / "tailscale.exe"
    else:
        exe = shutil.which("tailscale") or "/Applications/Tailscale.app/Contents/MacOS/Tailscale"
    try:
        result = subprocess.run([str(exe), "ip", "-4"], stdin=subprocess.DEVNULL, capture_output=True,
                                timeout=3, check=True, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        address = ipaddress.ip_address(result.stdout.decode("ascii").strip())
        if address in NETWORK:
            return str(address)
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return ""


def read(sock, size):
    buf = bytearray(size)
    view = memoryview(buf)
    while view:
        n = sock.recv_into(view)
        if not n:
            raise EOFError()
        view = view[n:]
    return bytes(buf)


def tag(key, role, data):
    return hmac.digest(key, MAGIC + role + data, hashlib.sha256)


def _close(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    sock.close()


class _Session:
    def __init__(self, owner, sock, binding, generation, key):
        self.owner, self.sock, self.binding = owner, sock, binding
        self.generation, self.key = generation, key
        self.pending = {}
        self.outbox = queue.PriorityQueue(WINDOW * 2 + 2)
        self.queue_order = itertools.count()
        self.sequence = itertools.count(1)
        self.last_seen = time.monotonic()

    def ready(self):
        now = time.monotonic()
        return (self.sock.fileno() >= 0 and now - self.last_seen < 10 and
                all(now - started < 10 for _, started in self.pending.values()))

    def enqueue(self, body, *, chunk=False):
        # Only reorder whole, unsent packets. Wire sequence numbers are assigned
        # by write_loop after dequeue; delivery IDs stay with their own packets.
        self.outbox.put_nowait((int(chunk), next(self.queue_order), body))

    def send(self, topic, packet, attempt, *, chunk=False):
        if topic != self.binding.send_topic or len(self.pending) >= WINDOW or not self.ready():
            return None
        mid = next(self.sequence)
        header = topic.encode()
        self.enqueue(b"D" + struct.pack(">QH", mid, len(header)) + header + packet, chunk=chunk)
        physical = PhysicalKey("tail", self.generation, mid)
        self.pending[mid] = PublishReceipt(mid, physical, attempt, True), time.monotonic()
        return physical

    def write_loop(self):
        try:
            for seq in itertools.count():
                try:
                    _, _, body = self.outbox.get(timeout=3)
                except queue.Empty:
                    body = b"P"
                with self.owner.lock:
                    if not self.owner.current(self) or not self.ready():
                        break
                mac = tag(self.key, b"S", struct.pack(">Q", seq) + body)
                self.sock.sendall(struct.pack(">I", len(body)) + body + mac)
        except OSError:
            pass
        finally:
            _close(self.sock)

    def run(self):
        threading.Thread(target=self.write_loop, daemon=True, name="tail-send").start()
        for seq in itertools.count():
            size, = struct.unpack(">I", read(self.sock, 4))
            if not 1 <= size <= LIMIT + 11:
                return
            data = read(self.sock, size)
            mac = tag(self.key, b"C", struct.pack(">Q", seq) + data)
            if not hmac.compare_digest(mac, read(self.sock, 32)):
                return
            with self.owner.lock:
                if not self.owner.current(self):
                    return
                self.last_seen = time.monotonic()
            if data == b"P":
                continue
            if len(data) < 9:
                return
            mid, = struct.unpack_from(">Q", data, 1)
            if data[:1] == b"A" and size == 9:
                with self.owner.lock:
                    accepted = self.pending.pop(mid, None)
                if accepted:
                    self.owner.published(accepted[0])
            elif data[:1] == b"D" and size > 11:
                n, = struct.unpack_from(">H", data, 9)
                topic, packet = data[11:11+n].decode(), data[11+n:]
                if (not packet or topic not in self.binding.receive_topics
                        or publish_packet_bytes(topic, len(packet)) > LIMIT):
                    return
                self.owner.packet(Ingress("tail", self.generation, self.last_seen), topic, packet)
                # Transport acceptance only. Business delivery still requires a signed peer receipt.
                self.enqueue(b"A" + data[1:9])
            else:
                return


class TailServer:
    def __init__(self, packet, published, changed):
        self.packet, self.published, self.changed = packet, published, changed
        self.lock = threading.RLock()
        self.bindings = {}
        self.sessions = {}
        self.generations = itertools.count(1)
        self.slots = threading.BoundedSemaphore(32)
        self.closed, self.wake = threading.Event(), threading.Event()
        self.address = ""
        self.listener = None
        self.state = "unavailable"
        self.enabled = True
        self.preference = None

    def start(self):
        from pairing_state import DATA_DIR
        self.preference = Path(DATA_DIR) / "mqtt-only"
        self.enabled = not self.preference.exists()
        threading.Thread(target=self._listen, name="galaxyssi-tail", daemon=True).start()

    def configure(self, enabled):
        with self.lock:
            if not self.preference or self.closed.is_set():
                raise RuntimeError("Link is not running")
            if enabled:
                self.preference.unlink(missing_ok=True)
            else:
                self.preference.touch()
            self.enabled = enabled
            if not enabled:
                self._stop_listener()
                self.state = "disabled"
            self.wake.set()

    def replace(self, bindings):
        with self.lock:
            previous = bool(self.bindings)
            self.bindings = {item.scope: item for item in bindings}
            for session in self.sessions.values():
                if self.bindings.get(session.binding.scope) != session.binding:
                    _close(session.sock)
            if previous != bool(self.bindings):
                self.wake.set()

    def current(self, session):
        return (self.enabled and not self.closed.is_set() and self.sessions.get(session.binding.scope) is session
                and self.bindings.get(session.binding.scope) == session.binding)

    def generation(self, scope):
        with self.lock:
            link = self.sessions.get(scope)
            if link and self.current(link) and link.ready():
                return link.generation
        return None

    def active_topics(self):
        with self.lock:
            return {t for scope, s in self.sessions.items() if self.generation(scope) for t in s.binding.receive_topics}

    def status(self):
        with self.lock:
            return dict(address=self.address, port=PORT, state=self.state, enabled=self.enabled,
                        connected=sum(bool(self.generation(p)) for p in self.sessions))

    def publish(self, generation, topic, packet, attempt, *, chunk=False):
        with self.lock:
            for session in self.sessions.values():
                if session.generation == generation and self.current(session):
                    try:
                        return session.send(topic, packet, attempt, chunk=chunk)
                    except queue.Full:
                        _close(session.sock)
        return None

    def _listen(self):
        while not self.closed.is_set():
            self.wake.clear()
            if not self.enabled:
                self.state = "disabled"
                self.wake.wait(15)
                continue
            address = local_address() if self.bindings else ""
            with self.lock:
                if self.closed.is_set():
                    return
                if not self.enabled:
                    continue
                if address != self.address:
                    self._stop_listener()
                if not address:
                    self.state = "unavailable" if self.bindings else "unpaired"
                elif self.listener is None:
                    listener = socket.socket()
                    try:
                        listener.bind((address, PORT))
                        listener.listen(8)
                        listener.settimeout(1)
                        self.address, self.listener, self.state = address, listener, "listening"
                        threading.Thread(target=self._accept, args=(listener,), daemon=True).start()
                    except OSError:
                        listener.close()
                        self.state = "bind_failed"
            self.wake.wait(15)

    def _accept(self, listener):
        while self.listener is listener:
            try:
                sock, (remote, _) = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                with self.lock:
                    if listener is self.listener:
                        self._stop_listener()
                        self.wake.set()
                return
            if ipaddress.ip_address(remote) not in NETWORK or not self.slots.acquire(False):
                sock.close()
                continue
            threading.Thread(target=self._serve, args=(sock, listener), daemon=True).start()

    def _serve(self, sock, listener):
        try:
            self.serve(sock, listener)
        finally:
            self.slots.release()

    def serve(self, sock, listener):
        session = None
        try:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock.settimeout(5)
            challenge = secrets.token_bytes(32)
            sock.sendall(MAGIC + challenge)
            nonce, proof = read(sock, 32), read(sock, 32)
            seed = challenge + nonce
            with self.lock:
                candidates = list(self.bindings.values())
            binding = next((item for item in candidates if hmac.compare_digest(
                proof, tag(item.secret.encode(), b"phone", seed))), None)
            if binding is None:
                return
            key = tag(binding.secret.encode(), b"session", seed)
            sock.sendall(tag(key, b"desktop", seed))
            if not hmac.compare_digest(read(sock, 32), tag(key, b"ready", seed)):
                return
            sock.settimeout(10)
            with self.lock:
                if (not self.enabled or self.closed.is_set() or listener is not self.listener
                        or self.bindings.get(binding.scope) != binding):
                    return
                previous = self.sessions.get(binding.scope)
                if previous:
                    _close(previous.sock)
                session = _Session(self, sock, binding, next(self.generations), key)
                self.sessions[binding.scope] = session
            self.changed()
            session.run()
        except (EOFError, OSError, ValueError, queue.Full):
            pass
        finally:
            _close(sock)
            if session:
                with self.lock:
                    if self.sessions.get(binding.scope) is session:
                        self.sessions.pop(binding.scope)
                    pending = list(session.pending.values())
                    session.pending.clear()
                try:
                    self.changed()
                finally:
                    for receipt, _ in pending:
                        self.published(PublishReceipt(receipt.logical_id, receipt.physical, receipt.attempt_id, False))

    def _stop_listener(self):
        if self.listener:
            self.listener.close()
        self.address, self.listener = "", None
        for session in self.sessions.values():
            _close(session.sock)

    def close(self):
        with self.lock:
            self.closed.set()
            self._stop_listener()
            self.wake.set()

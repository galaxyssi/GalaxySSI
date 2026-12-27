"""Pair-scoped duplex transport for sealed GalaxySSI Link packets, never a LAN listener."""
import base64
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
from tailscale_serve import TailnetForwarder, check_source
from tailscale_stream import STREAM_PREFIX, MAX_BLOCK, StreamPacket

PORT = 42974
NETWORK = ipaddress.ip_network("100.64.0.0/10")
LIMIT = CATALOG["limits"]["encoded_packet_bytes"]
WINDOW = CATALOG["limits"]["global_inflight_packets"]
MAGIC = b"GalaxySSI/Tail/1\0"
# Same challenge entropy as ML4. Legacy clients negotiate the wide single lane.
PARALLEL_PREFIX = STREAM_PREFIX + b"MZ6"
LANE_MARKER = b"GSSILANEML4:"
DUPLEX_MARKER = b"GSSILANEML6:"
MAX_LANES = 4


def _executable():
    if os.name == "nt":
        return str(Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Tailscale" / "tailscale.exe")
    return shutil.which("tailscale") or "/Applications/Tailscale.app/Contents/MacOS/Tailscale"


def local_address():
    exe = _executable()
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
    def __init__(self, owner, sock, binding, generation, key, parent=None, slot=0):
        self.owner, self.sock, self.binding = owner, sock, binding
        self.generation, self.key = generation, key
        self.pending = {}
        self.outbox = queue.PriorityQueue(WINDOW * 2 + 2)
        self.queue_order = itertools.count()
        self.parent, self.slot = parent, slot
        self.peer_address = ""
        self.lanes = {}
        self.sizes = {}
        self.parallel = False
        self.binary_down = False
        self.rate = 0.0
        self.ack_seconds = 0.0
        self.lanes_lost_at = None
        self.window = 128 * 1024
        self.last_ack = time.monotonic()
        self.file_ack = self.last_ack
        self.sequence = parent.sequence if parent else itertools.count(1)
        self.last_seen = time.monotonic()

    def ready(self):
        now = time.monotonic()
        idle, timeout = (90, 90) if self.parent else (30, 45)
        return (self.sock.fileno() >= 0 and now - self.last_seen < idle and
                all(started is None or now - (max(started, self.last_ack) if self.parent else started) < timeout
                    for _, started in self.pending.values()))

    def file_lane(self):
        # Keep a single aggregate window. Slow sockets retain their unacknowledged
        # bytes, so new chunks naturally move to the sockets making progress.
        if sum(len(s.pending) for s in self.lanes.values()) >= WINDOW:
            return None
        available = [s for s in self.lanes.values() if s.ready() and
                     (not s.parallel or sum(s.sizes.values()) < s.window)]
        # Legacy single-socket peers can send files on the primary. After lane
        # negotiation a reconnect must never pour a file into the control socket.
        fallback = self if not self.parallel and not self.lanes else None
        return min(available, key=lambda s: (bool(s.pending),
                   (sum(s.sizes.values()) + 524316) / (s.rate or 524316)), default=fallback)

    def enqueue(self, body, *, chunk=False):
        # Only reorder whole, unsent packets. Wire sequence numbers are assigned
        # by write_loop after dequeue; delivery IDs stay with their own packets.
        self.outbox.put_nowait((int(chunk), next(self.queue_order), body))

    def send(self, topic, packet, attempt, *, chunk=False):
        if topic != self.binding.send_topic or len(self.pending) >= WINDOW or not self.ready():
            return None
        mid = next(self.sequence)
        header = topic.encode()
        kind = b"D"
        if chunk and self.binary_down:
            # Remove only the outer base64url. Keep the complete authenticated Link packet.
            raw = base64.b64decode(packet + b"=" * (-len(packet) % 4), altchars=b"-_", validate=True)
            if not 33 <= len(raw) <= 512 * 1024 + 28:
                raise ValueError("Invalid binary file packet")
            packet, kind = raw, b"B"
        self.enqueue(kind + struct.pack(">QH", mid, len(header)) + header + packet, chunk=chunk)
        physical = PhysicalKey("tail", self.generation, mid)
        self.pending[mid] = PublishReceipt(mid, physical, attempt, True), None
        self.sizes[mid] = len(packet)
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
                if body[:1] in (b"D", b"B"):
                    # Include socket backpressure; the reader can observe an ACK before sendall returns.
                    mid, = struct.unpack_from(">Q", body, 1)
                    with self.owner.lock:
                        if mid in self.pending:
                            self.pending[mid] = self.pending[mid][0], time.monotonic()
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
                        size_sent = self.sizes.pop(mid, 0)
                        self.last_ack = self.last_seen
                        if self.parent and accepted[1] is not None:
                            elapsed = self.last_ack - accepted[1]
                            self.parent.file_ack = self.last_ack
                            sample = size_sent / max(.02, elapsed)
                            self.ack_seconds = elapsed if not self.ack_seconds else .75 * self.ack_seconds + .25 * elapsed
                            self.rate = sample if not self.rate else .75 * self.rate + .25 * sample
                            # One block still fits an idle lane even on a high-latency connection.
                            self.window = int(max(64 * 1024, min(2 * 1024 * 1024, self.rate * 1.25)))
                if accepted:
                    self.owner.published(accepted[0])
            elif data[:1] in (b"D", b"B") and size > 11:
                n, = struct.unpack_from(">H", data, 9)
                topic, packet = data[11:11+n].decode(), data[11+n:]
                if not packet or topic not in self.binding.receive_topics:
                    return
                if data[:1] == b"B":
                    if len(packet) > MAX_BLOCK:
                        return
                    packet = StreamPacket(packet)
                    packet.lane_slot = self.slot if self.parent else -1
                elif publish_packet_bytes(topic, len(packet)) > LIMIT:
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
        self.use_serve = False
        self.forwarder = None

    def start(self):
        from pairing_state import DATA_DIR
        self.preference = Path(DATA_DIR) / "mqtt-only"
        self.enabled = not self.preference.exists()
        self.use_serve = os.name == "nt" and self.preference.with_name("tailscale-serve").is_file()
        threading.Thread(target=self._listen, name="galaxyssi-tail", daemon=True).start()

    def configure(self, enabled, *, serve=None):
        with self.lock:
            if not self.preference or self.closed.is_set():
                raise RuntimeError("Link is not running")
            if serve is not None and serve != self.use_serve:
                marker = self.preference.with_name("tailscale-serve")
                if serve:
                    if os.name != "nt" or not enabled:
                        raise ValueError("Serve requires Tailscale on Windows")
                    marker.touch()
                else:
                    marker.unlink(missing_ok=True)
                self.use_serve = serve
                self._stop_listener()
                self.state = "starting"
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
        if session.parent:
            return session.parent.lanes.get(session.slot) is session and self.current(session.parent)
        return (self.enabled and not self.closed.is_set() and self.sessions.get(session.binding.scope) is session
                and self.bindings.get(session.binding.scope) == session.binding)

    def generation(self, scope):
        with self.lock:
            link = self.sessions.get(scope)
            if link and self.current(link) and link.ready():
                return link.generation
        return None

    def files_stalled(self, scope):
        with self.lock:
            link = self.sessions.get(scope)
            if not link or not self.current(link):
                return False
            # Heartbeats alone do not prove the file sockets are draining.
            cutoff = time.monotonic() - 20
            if link.lanes_lost_at is not None and link.lanes_lost_at < cutoff:
                return True
            return link.file_ack < cutoff and any(
                started is not None and started < cutoff
                for lane in link.lanes.values() for _, started in lane.pending.values())

    def files_busy(self, scope):
        with self.lock:
            link = self.sessions.get(scope)
            return bool(link and self.current(link) and link.file_lane() is None)

    def file_budget(self, scope):
        """Per-peer outstanding blocks and receipt grace. Physical lane credit is separate."""
        with self.lock:
            link = self.sessions.get(scope)
            if not link or not self.current(link) or not link.ready():
                return 1, 30.0
            lanes = [s for s in link.lanes.values() if s.ready()]
            if not lanes:
                return 1, 15.0
            # Leave one block per lane waiting for durable storage while the next travels.
            # The cap bounds memory, not the link rate. Do not queue behind a slow socket.
            slots = sum(1 + min(3, int(s.rate * 1.25 / 524316)) + int(s.ack_seconds < 2)
                        for s in lanes)
            grace = max((s.ack_seconds for s in lanes), default=0) * 2 + 3
            return min(16, slots), min(24.0, max(8.0, grace))

    def active_topics(self):
        with self.lock:
            return {t for scope, s in self.sessions.items() if self.generation(scope) for t in s.binding.receive_topics}

    def connected_addresses(self):
        with self.lock:
            return tuple(s.peer_address for s in self.sessions.values() if self.current(s) and s.ready())

    def status(self):
        with self.lock:
            live = [s for s in self.sessions.values() if self.current(s) and s.ready()]
            return dict(address=self.address, port=PORT, state=self.state, enabled=self.enabled,
                        serve=self.use_serve, serve_supported=os.name == "nt",
                        connected=len(live), bulk_connected=sum(any(l.ready() for l in s.lanes.values()) for s in live),
                        bulk_lanes=sum(l.ready() for s in live for l in s.lanes.values()))

    def publish(self, generation, topic, packet, attempt, *, chunk=False):
        with self.lock:
            for session in self.sessions.values():
                if session.generation == generation and self.current(session):
                    try:
                        lane = session.file_lane() if chunk else session
                        return lane.send(topic, packet, attempt, chunk=chunk) if lane else None
                    except queue.Full:
                        _close(lane.sock)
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
                if address != self.address or (self.forwarder and not self.forwarder.running()):
                    self._stop_listener()
                if not address:
                    self.state = "unavailable" if self.bindings else "unpaired"
                elif self.listener is None:
                    self.state = "starting"
                start = bool(address and self.listener is None)
                use_serve = self.use_serve
            if start:
                self._open_listener(address, use_serve)
            self.wake.wait(15)

    def _open_listener(self, address, use_serve):
        # The CLI can take seconds to start. Keep it outside the transport lock.
        listener, forwarder = None, None
        try:
            listener = socket.socket()
            if use_serve:
                if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                    listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                listener.bind(("127.0.0.1", 0))
            else:
                listener.bind((address, PORT))
            listener.listen(8)
            listener.settimeout(1)
            if use_serve:
                forwarder = TailnetForwarder(_executable(), PORT, listener.getsockname()[1])
            with self.lock:
                if (self.closed.is_set() or not self.enabled or not self.bindings
                        or self.use_serve != use_serve or self.listener is not None):
                    return
                self.address, self.listener, self.forwarder = address, listener, forwarder
                self.state = "listening"
                threading.Thread(target=self._accept, args=(listener, address if use_serve else None),
                                 daemon=True).start()
                listener = forwarder = None
        except (OSError, ValueError, subprocess.SubprocessError):
            with self.lock:
                if self.enabled and self.use_serve == use_serve and self.listener is None:
                    self.state = "serve_failed" if use_serve else "bind_failed"
        finally:
            if forwarder:
                forwarder.close()
            if listener:
                listener.close()

    def _accept(self, listener, proxy_address=None):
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
            allowed = remote == "127.0.0.1" if proxy_address else ipaddress.ip_address(remote) in NETWORK
            if not allowed or not self.slots.acquire(False):
                sock.close()
                continue
            threading.Thread(target=self._serve, args=(sock, listener, proxy_address), daemon=True).start()

    def _serve(self, sock, listener, proxy_address=None):
        try:
            peer = check_source(sock, proxy_address, NETWORK, PORT) if proxy_address else sock.getpeername()[0]
            if not peer:
                return
            self.serve(sock, listener, peer)
        except (OSError, ValueError):
            pass
        finally:
            _close(sock)
            self.slots.release()

    def serve(self, sock, listener, peer_address=""):
        session = None
        try:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            sock.settimeout(5)
            challenge = PARALLEL_PREFIX + secrets.token_bytes(32 - len(PARALLEL_PREFIX))
            sock.sendall(MAGIC + challenge)
            nonce, proof = read(sock, 32), read(sock, 32)
            seed = challenge + nonce
            # Each file socket authenticates against the live parent. Its slot is
            # part of the authenticated nonce. Legacy phones only use slot zero.
            with self.lock:
                if nonce.startswith(b"GSSILANE"):
                    candidates = [(s.binding, s.key, s) for s in self.sessions.values() if s.ready()]
                else:
                    candidates = [(item, item.secret.encode(), None) for item in self.bindings.values()]
            match = next((entry for entry in candidates if hmac.compare_digest(
                proof, tag(entry[1], b"phone", seed))), None)
            if match is None:
                return
            binding, secret, parent = match
            key = tag(secret, b"session", seed)
            sock.sendall(tag(key, b"desktop", seed))
            if not hmac.compare_digest(read(sock, 32), tag(key, b"ready", seed)):
                return
            sock.settimeout(90 if parent else 30)
            with self.lock:
                if (not self.enabled or self.closed.is_set() or listener is not self.listener
                        or self.bindings.get(binding.scope) != binding):
                    return
                if parent:
                    if not self.current(parent) or not parent.ready():
                        return
                    parallel = nonce.startswith((LANE_MARKER, DUPLEX_MARKER))
                    slot = nonce[len(LANE_MARKER)] if parallel else 0
                    if slot >= MAX_LANES:
                        return
                    if slot in parent.lanes:
                        _close(parent.lanes[slot].sock)
                    session = _Session(self, sock, binding, parent.generation, key, parent, slot)
                    session.parallel = parallel
                    session.binary_down = nonce.startswith(DUPLEX_MARKER)
                    parent.parallel = parent.parallel or session.parallel
                    parent.lanes_lost_at = None
                    parent.lanes[slot] = session
                else:
                    previous = self.sessions.get(binding.scope)
                    if previous:
                        _close(previous.sock)
                    session = _Session(self, sock, binding, next(self.generations), key)
                    session.peer_address = peer_address
                    self.sessions[binding.scope] = session
            if not parent:
                self.changed()
            session.run()
        except (EOFError, OSError, ValueError, queue.Full):
            pass
        finally:
            _close(sock)
            if session:
                with self.lock:
                    for lane in session.lanes.values():
                        _close(lane.sock)
                    if session.parent and session.parent.lanes.get(session.slot) is session:
                        session.parent.lanes.pop(session.slot)
                        if session.parent.parallel and not session.parent.lanes:
                            session.parent.lanes_lost_at = time.monotonic()
                    if self.sessions.get(binding.scope) is session:
                        self.sessions.pop(binding.scope)
                    pending = list(session.pending.values())
                    session.pending.clear()
                try:
                    if not session.parent:
                        self.changed()
                finally:
                    for receipt, _ in pending:
                        self.published(PublishReceipt(receipt.logical_id, receipt.physical, receipt.attempt_id, False))

    def _stop_listener(self):
        if self.forwarder:
            self.forwarder.close()
            self.forwarder = None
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

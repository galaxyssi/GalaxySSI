"""Peer used by the optional Android JVM interoperability test. No real profiles or networks."""
import base64
import json
import socket
import threading
import time
from types import SimpleNamespace

from tailscale_link import TailServer
from tailscale_stream import StreamPacket, decode_block
from link_protocol import seal_wire_packet
from mqtt_wire_chunking import SCHEME
from mqtt_chunk_receipts import FIELD

held = threading.Event()
release = threading.Event()
hold_lock = threading.Lock()


def echo(ingress, topic, payload):
    assert topic == "up"
    if payload == b"binary-download":
        with link.lock:
            lanes = link.sessions["phone"].lanes
            assert len(lanes) == 4 and all(s.binary_down for s in lanes.values())
            for slot in (2, 0, 3, 1):
                sealed = seal_wire_packet(str(slot) * 360750, "k" * 43).encode("ascii")
                assert link.publish(ingress.generation, "down", sealed, "download", chunk=True)
            assert all(0 < sum(s.sizes.values()) <= 524316 for s in lanes.values())
        return
    if isinstance(payload, StreamPacket):
        block = decode_block(payload, "k" * 43)
        if block.query.request == "d" * 32:
            # Hold one file lane until the phone confirms progress elsewhere.
            with hold_lock:
                first = not held.is_set()
                held.set()
            if first:
                assert release.wait(10), "all file lanes stalled"
        for c in block.chunks:
            part = dict(scheme=SCHEME, transfer_id=c.transfer, sha256=c.transfer,
                        chunk_count=c.count, total_bytes=c.total, chunk_index=c.index,
                        chunk_sha256=c.digest, data=base64.b64encode(c.data).decode("ascii"))
            part.update({"from": c.source, "to": c.target, FIELD: block.query.wire()})
            sealed = seal_wire_packet(json.dumps(part), "k" * 43).encode("ascii")
            assert link.publish(ingress.generation, "down", sealed, "echo")
        return
    if payload == b"release-file":
        assert held.is_set()
        release.set()
        return
    if payload == b"drop-before-receipt":
        link.sessions["phone"].sock.shutdown(socket.SHUT_RDWR)
        raise ConnectionError()
    assert link.publish(ingress.generation, "down", payload, "echo")


if __name__ == "__main__":
    link = TailServer(echo, lambda receipt: None, lambda: None)
    link.replace([SimpleNamespace(scope="phone", send_topic="down", receive_topics={"up"}, secret="k" * 43)])
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen()
        server.settimeout(0.2)
        print(server.getsockname()[1], flush=True)
        workers = []
        deadline = time.monotonic() + 40
        while time.monotonic() < deadline:
            try:
                conn, _ = server.accept()
            except socket.timeout:
                # Each generation prewarms the four lanes before any upload.
                if len(workers) >= 10 and not any(worker.is_alive() for worker in workers):
                    break
                continue
            worker = threading.Thread(target=link.serve, args=(conn, None), daemon=True)
            workers.append(worker)
            worker.start()
        for worker in workers:
            worker.join(15)
    link.close()

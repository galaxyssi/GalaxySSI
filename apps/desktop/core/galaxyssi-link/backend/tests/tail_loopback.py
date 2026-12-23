"""Peer used by the optional Android JVM interoperability test. No real profiles or networks."""
import base64
import json
import socket
import threading
from types import SimpleNamespace

from tailscale_link import TailServer
from tailscale_stream import StreamPacket, decode_block
from link_protocol import seal_wire_packet
from mqtt_wire_chunking import SCHEME
from mqtt_chunk_receipts import FIELD


def echo(ingress, topic, payload):
    assert topic == "up"
    if isinstance(payload, StreamPacket):
        block = decode_block(payload, "k" * 43)
        for c in block.chunks:
            part = dict(scheme=SCHEME, transfer_id=c.transfer, sha256=c.transfer,
                        chunk_count=c.count, total_bytes=c.total, chunk_index=c.index,
                        chunk_sha256=c.digest, data=base64.b64encode(c.data).decode("ascii"))
            part.update({"from": c.source, "to": c.target, FIELD: block.query.wire()})
            sealed = seal_wire_packet(json.dumps(part), "k" * 43).encode("ascii")
            assert link.publish(ingress.generation, "down", sealed, "echo")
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
        server.settimeout(25)
        print(server.getsockname()[1], flush=True)
        workers = []
        for _ in range(4):
            conn, _ = server.accept()
            worker = threading.Thread(target=link.serve, args=(conn, None), daemon=True)
            workers.append(worker)
            worker.start()
        for worker in workers:
            worker.join(15)
    link.close()

"""Peer used by the optional Android JVM interoperability test. No real profiles or networks."""
import socket
from types import SimpleNamespace

from tailscale_link import TailServer


def echo(ingress, topic, payload):
    assert topic == "up"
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
        for _ in range(2):
            conn, _ = server.accept()
            link.serve(conn, None)
    link.close()

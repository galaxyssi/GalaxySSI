"""Volatile WebRTC rendezvous. Only a paired controller can create or renew a lease."""

import threading
import time
import uuid
from dataclasses import dataclass


@dataclass
class Lease:
    route: str
    binding: str
    stream: str
    authorization: str
    session: str
    fps: int
    offer: str
    expires: float
    target: dict | None = None
    system_audio: bool = False


def _valid_media(sdp, system_audio, direction):
    # The mobile endpoint never sends audio, video or data-channel traffic.
    if type(system_audio) is not bool:
        return False
    kinds = ["video", "audio"] if system_audio else ["video"]
    sections = sdp.split("\r\nm=")
    if len(sections) != len(kinds) + 1:
        return False
    directions = {"a=recvonly", "a=sendonly", "a=inactive", "a=sendrecv"}
    if sum(line.startswith("m=") for line in sdp.splitlines()) != len(kinds):
        return False
    if directions.intersection(sections[0].splitlines()):
        return False
    for section, kind in zip(sections[1:], kinds):
        lines = section.splitlines()
        if not lines:
            return False
        parts = lines[0].split()
        if len(parts) < 4 or parts[0] != kind or parts[1] == "0" or parts[2] != "UDP/TLS/RTP/SAVPF":
            return False
        if [line for line in lines if line in directions] != [direction]:
            return False
    return True


def _binding(client):
    from mqtt_bridge import _receipt_binding_for_client
    return _receipt_binding_for_client(client)


def _authorize(lease):
    from desktop_control import desktop_control_manager
    from mqtt_bridge import get_client
    client = get_client(lease.route)
    if not client or client.get("revoked") or client.get("revoked_at") or _binding(client) != lease.binding:
        raise ValueError("pairing changed")
    return desktop_control_manager().video_display(client, lease.authorization, lease.session)


def _deliver(lease, payload):
    import mqtt_bridge as bridge

    with bridge.phone_publish_lock:
        client = bridge.get_client(lease.route)
        if not client or client.get("revoked") or client.get("revoked_at") or _binding(client) != lease.binding:
            return False
        info = bridge._publish_to_registered_client(bridge.client, client, {
            "type": "desktop_video_v1", "desktop_id": bridge.desktop_id(),
            "stream_id": lease.stream, "authorization_id": lease.authorization,
            "desktop_session_id": lease.session, **payload,
        }, "control", durable=False)
        return info.rc == bridge.mqtt.MQTT_ERR_SUCCESS and not getattr(info, "deferred", False)


class VideoBroker:
    def __init__(self, authorize=_authorize, deliver=_deliver, binding=_binding, clock=time.monotonic):
        self._authorize, self._deliver, self._binding = authorize, deliver, binding
        self._clock = clock
        self._changed = threading.Condition()
        self._leases = {}
        self._seen = {}
        self._poll_until = 0.0

    def available(self):
        return self._poll_until > self._clock()

    def signal(self, payload, client):
        op = payload.get("op")
        route = client.get("client_route_id")
        stream = payload.get("stream_id")
        try:
            if not route or str(uuid.UUID(str(stream))) != stream:
                return
            binding = self._binding(client)
        except (KeyError, TypeError, ValueError):
            return
        session = payload.get("desktop_session_id")
        authorization = payload.get("authorization_id")
        if not all(isinstance(s, str) and 0 < len(s) <= 240 for s in (session, authorization)):
            return
        timestamp = payload.get("sent_at")
        if type(timestamp) is not int or abs(time.time() * 1000 - timestamp) > 30_000:
            return
        now = self._clock()
        with self._changed:
            old = self._leases.get(route)
            # A stop can overtake its offer when the transport switches routes.
            # Keep stream IDs for the whole timestamp window, including clock skew.
            self._seen = {key: expiry for key, expiry in self._seen.items() if expiry > now}
            if op in ("keep", "stop"):
                if op == "stop" and len(self._seen) < 512:
                    self._seen[stream] = now + 61
                if old and (old.stream, old.binding, old.session, old.authorization) == (
                        stream, binding, session, authorization):
                    if op == "stop":
                        del self._leases[route]
                    elif old.expires > now and not old.offer:
                        old.expires = now + 16
                return
            if (op != "offer" or not self.available() or stream in self._seen or len(self._seen) >= 512
                    or any(lease.stream == stream for lease in self._leases.values())):
                return
            fps, sdp = payload.get("fps"), payload.get("sdp")
            if (type(fps) is not int or not 4 <= fps <= 30 or not isinstance(sdp, str)
                    or not 1 <= len(sdp) <= 32768 or not sdp.startswith("v=0\r\n")):
                return
            system_audio = payload.get("system_audio", False)
            if not _valid_media(sdp, system_audio, "a=recvonly"):
                return
            if not old and len(self._leases) >= 4:
                return
            self._seen[stream] = now + 61
            self._leases[route] = Lease(route, binding, stream, authorization, session, fps, sdp, now + 22,
                                        system_audio=system_audio)
            self._changed.notify_all()

    def _valid(self, lease):
        if lease.expires <= self._clock():
            return False
        try:
            target = self._authorize(lease)
        except Exception:
            return False
        with self._changed:
            if self._leases.get(lease.route) is not lease or lease.expires <= self._clock():
                return False
            if lease.target is None:
                lease.target = target
            return bool(target and target == lease.target)

    def _remove(self, lease):
        with self._changed:
            if self._leases.get(lease.route) is lease:
                del self._leases[lease.route]

    def poll(self, wait=10):
        with self._changed:
            self._poll_until = self._clock() + wait + 5
            if not self._leases:
                self._changed.wait(wait)
            leases = list(self._leases.values())
        result = []
        for lease in leases:
            if not self._valid(lease):
                self._remove(lease)
                continue
            result.append({"id": lease.stream, "sdp": lease.offer, "fps": lease.fps, "bounds": lease.target,
                           "system_audio": lease.system_audio})
        return result

    def reply(self, payload):
        with self._changed:
            lease = next((item for item in self._leases.values() if item.stream == payload.get("id")), None)
        if not lease or not self._valid(lease):
            return False
        sdp = payload.get("sdp")
        if payload.get("op") == "ended":
            self._remove(lease)
            return self._deliver(lease, {"op": "ended"})
        if (payload.get("op") != "answer" or not lease.offer or not isinstance(sdp, str)
                or not 1 <= len(sdp) <= 32768 or not sdp.startswith("v=0\r\n")
                or not _valid_media(sdp, lease.system_audio, "a=sendonly")):
            return False
        with self._changed:
            if self._leases.get(lease.route) is not lease or not lease.offer:
                return False
            lease.offer = ""
        ok = self._deliver(lease, {"op": "answer", "sdp": sdp, "width": lease.target["width"],
                                   "height": lease.target["height"]})
        if not ok:
            self._remove(lease)
        return ok


video = VideoBroker()

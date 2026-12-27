"""Bounded, non-durable UI samples. Never retire a delivery from a progress sample."""
from collections import OrderedDict
import threading
import time
import uuid


class PeerFiles:
    def __init__(self):
        self.lock = threading.RLock()
        self.files = OrderedDict()
        self.pending = {}

    def _open(self, route, direction, file_id, payload):
        key = route, direction, file_id
        if key not in self.files:
            if len(self.files) >= 128:
                expired, _ = self.files.popitem(last=False)
                self._forget(expired)
            self.files[key] = dict(start=time.monotonic(), last=None, indices=set(), paths=set(),
                data=dict(client_route_id=route, direction=direction, file_id=file_id,
                          message_id=payload["task_id"], name=str(payload.get("name") or "attachment")[:180],
                          created_at_ms=int(time.time() * 1000), size_bytes=int(payload["size_bytes"]),
                          received_bytes=0, speed=0, path="", complete=False, retrying=False,
                          progress_ms=int(time.time() * 1000)))
        self.files.move_to_end(key)
        return key

    def _forget(self, key):
        self.files.pop(key, None)
        for token in [k for k, v in self.pending.items() if v[0] == key]:
            del self.pending[token]

    def reserve(self, route, payload, *, repair=False, status=None):
        # The same outstanding block may be requested by both startup replay and repair.
        key = (route, "outbound", payload["artifact_id"])
        index = payload["chunk_index"]
        token = str(uuid.uuid5(uuid.NAMESPACE_URL, f"galaxyssi:peer-file:{route}:{key[2]}:{index}"))
        # Do not acquire an outbox lock while holding our progress lock.
        if repair and (not status or status(route, token) not in ("queued", "sending", "published")):
            token = str(uuid.uuid4())
        with self.lock:
            self._open(*key, payload)
            if repair:
                # Coalesce existing outbox attempts. A genuinely missing, previously
                # retired block needs fresh identity to pass inbox replay protection.
                for (_, previous), part in self.pending.items():
                    if part[:2] == (key, index):
                        return previous
            self.pending[route, token] = (key, index, payload["chunk_size_bytes"])
            return token

    def attach(self, route, token, payload):
        """Recover the volatile progress association after startup or manual retry."""
        if not payload.get("peer_chat"):
            return
        with self.lock:
            if (route, token) in self.pending:
                return
            key = self._open(route, "outbound", payload["artifact_id"], payload)
            index = payload["chunk_index"]
            for previous in [k for k, part in self.pending.items() if part[:2] == (key, index)]:
                del self.pending[previous]
            self.pending[route, token] = (key, index, payload["chunk_size_bytes"])

    def pause(self, route, artifact_id):
        with self.lock:
            self._forget((route, "outbound", artifact_id))

    def path(self, route, message_id, broker, *, retry=False):
        with self.lock:
            part = self.pending.get((route, message_id))
            if part:
                self._sample(*part, broker=broker, accepted=False, retry=retry)

    def ack(self, route, message_id):
        with self.lock:
            part = self.pending.pop((route, message_id), None)
            if part:
                self._sample(*part)

    def exhausted(self, store, route, token):
        with self.lock:
            part = self.pending.get((route, token))
            if part:
                card = self.files[part[0]]["data"]["message_id"]
                store.mark_outbound_failed(route, card, file_block=True)
                del self.pending[route, token]
                return
        store.mark_outbound_failed(route, token)

    def inbound(self, route, payload, broker, stored):
        if (payload.get("conversation_id") != f"peer:{route}" or
                not str(payload.get("task_id", "")).startswith("peer:")):
            return
        with self.lock:
            key = self._open(route, "inbound", payload["transfer_id"], payload)
            index = int(payload["chunk_index"]) if payload["type"] == "input_attachment_chunk" else None
            size = min(int(payload["chunk_size_bytes"]), int(payload["size_bytes"]) -
                       index * int(payload["chunk_size_bytes"])) if index is not None else 0
            self._sample(key, index, size,
                         broker=broker, stored=stored)

    def _sample(self, key, index, size, *, broker="", accepted=True, stored=False, retry=False):
        from peer_chat_store import peer_chat_store
        file = self.files[key]
        data = file["data"]
        now = time.monotonic()
        if broker and index is not None:
            file["paths"].add("Tailscale" if broker == "tail" else "MQTT")
            data["path"] = " + ".join(sorted(file["paths"], reverse=True))
        if accepted and index is not None and index not in file["indices"]:
            file["indices"].add(index)
            data["received_bytes"] = min(data["size_bytes"], data["received_bytes"] + size)
            data.update(progress_ms=int(time.time() * 1000), retrying=False)
        if retry:
            data.update(retrying=True, retry_ms=int(time.time() * 1000))
        if stored:
            data["received_bytes"] = data["size_bytes"]
            data["complete"] = True
        data["speed"] = int(data["received_bytes"] / max(.05, now - file["start"]))
        if (not retry and file["last"] is not None and now - file["last"] < .15 and
                data["received_bytes"] < data["size_bytes"] and not stored):
            return
        file["last"] = now
        peer_chat_store().notify_progress(data.copy())

    def complete(self, route, artifact_id):
        with self.lock:
            key = (route, "outbound", artifact_id)
            if key in self.files:
                self._sample(key, None, 0, stored=True)
                self._forget(key)

    def imported(self, route, attachments):
        with self.lock:
            for item in attachments:
                self._forget((route, "inbound", item.get("transfer_id")))

    def snapshot(self, route=""):
        with self.lock:
            return [file["data"].copy() for key, file in self.files.items()
                    if (not route or route == key[0]) and time.monotonic() - file["start"] < 86400]


peer_files = PeerFiles()

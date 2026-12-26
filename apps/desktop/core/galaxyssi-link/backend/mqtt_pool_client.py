"""Application-owned three-path MQTT client with scoped physical receipts.

This adapter keeps the bridge's logical publish/subscription callbacks. Only
authenticated route policy may authorize business paths; bootstrap publications
are explicitly classified by the application, never by untrusted packet fields.
"""
from __future__ import annotations

import hashlib
import itertools
import logging
import secrets
import threading
import time
from dataclasses import dataclass, field, replace
from types import SimpleNamespace

import paho.mqtt.client as mqtt

from mqtt_broker_catalog import BROKER_IDS, CATALOG
from mqtt_broker_pool import BrokerPool, Ingress, publish_packet_bytes
from tailscale_link import TailServer, _executable
from link_network import LinkNetwork, system_proxy
from mqtt_multipath_policy import Attempt, MultipathPolicy, Traffic
from mqtt_chunk_throughput import ChunkAttempt
from mqtt_delivery_dispatch import DeliveryDispatch

log = logging.getLogger(__name__)

@dataclass
class PublishInfo:
    mid: int
    rc: int = mqtt.MQTT_ERR_SUCCESS
    _done: threading.Event = field(default_factory=threading.Event)
    reason_code: str = "accepted"
    broker_id: str = ""
    generation: int = 0

    def is_published(self):
        return self._done.is_set() and self.rc == mqtt.MQTT_ERR_SUCCESS

    def wait_for_publish(self, timeout=None):
        self._done.wait(timeout)
        if self.rc != mqtt.MQTT_ERR_SUCCESS:
            raise RuntimeError("MQTT publication failed")


@dataclass(frozen=True)
class Publication:
    peer: str
    message_id: str
    content_hash: str
    traffic: Traffic
    receive_topics: frozenset[str]
    bootstrap: bool = False
    preferred_broker: str | None = None
    authorized_paths: tuple[tuple[str, int], ...] | None = None
    attempted_brokers: frozenset[str] = frozenset()
    on_path: object = None
    chunk: ChunkAttempt | None = None
    prefer_mqtt: bool = False
    direct_only: bool = False


class MqttPoolClient:
    def __init__(self, *, classify_publication, on_paths_changed=None, pool_factory=BrokerPool, clock=time.monotonic):
        self.on_connect = self.on_disconnect = self.on_subscribe = self.on_publish = self.on_message = None
        self._classify = classify_publication
        self._on_paths_changed = on_paths_changed or (lambda *_: None)
        self.policy = MultipathPolicy()
        self.network = LinkNetwork()
        self._pool = pool_factory(on_state=self._state, on_subscribed=self._subscribed,
                                  on_packet=self._packet, on_publish=self._published)
        self._lock = threading.RLock()
        self._sequence = itertools.count(1)
        self._paths = {broker: {"generation": 0, "connected": False, "topics": set()} for broker in BROKER_IDS}
        self._desired = {}
        self._pending_subscriptions = {}
        self._publications = {}
        self._closed = threading.Event()
        self._started = False
        self._connected = False
        self._seed = secrets.token_bytes(16)
        self.on_tick = None
        self._last_tick_error = float("-inf")
        self.tail = TailServer(self._packet, self._published, self._direct_changed)
        self.policy.direct_generation = self.tail.generation
        self.policy.direct_files_stalled = self.tail.files_stalled
        self.policy.direct_files_busy = self.tail.files_busy
        self.delivery = DeliveryDispatch(self.policy, self._send, self._delivery_completed, clock=clock)

    def _send(self, broker, generation, topic, encoded, *, attempt_id):
        if broker == "tail":
            return self.tail.publish(generation, topic, encoded, attempt_id,
                                     chunk=self.policy.is_chunk_attempt(attempt_id))
        return self._pool.publish(broker, generation, topic, encoded, attempt_id=attempt_id)

    def _direct_changed(self):
        if self._closed.is_set():
            return
        active = self.tail.active_topics()
        self.delivery.recover_direct()
        with self._lock:
            before = self._connected
            self._connected = bool(active) or any(p["connected"] for p in self._paths.values())
            after = self._connected
        if after and not before:
            self._call(self.on_connect, self, None, {"session_present": False}, 0, None)
        elif before and not after:
            self._call(self.on_disconnect, self, None, {}, 128, None)
        self._complete_subscriptions()
        self._on_paths_changed(self, None, "subscribed" if active else "disconnected", "")

    @staticmethod
    def _call(callback, *args):
        if callback is not None:
            return callback(*args)

    def start(self):
        with self._lock:
            if self._closed.is_set():
                raise RuntimeError("MQTT pool client is closed")
            if self._started:
                return
            self._started = True
        self._pool.start()

    def loop_forever(self, retry_first_connection=False):
        del retry_first_connection
        self.start()
        try:
            while not self._closed.wait(0.25):
                self._pool.repair()
                self._tick()
        finally:
            self.disconnect()
            # Retain the owning bridge worker while DNS/TLS unwinds, so its
            # supervisor cannot overlap a new pool with these workers.
            self.wait_closed()

    def _tick(self):
        try:
            self.delivery.tick()
            self._call(self.on_tick)
        except Exception as exc:
            now = time.monotonic()
            if now - self._last_tick_error >= 30:
                self._last_tick_error = now
                log.warning("MQTT maintenance deferred (%s)", type(exc).__name__)

    def is_connected(self):
        with self._lock:
            return self._connected and not self._closed.is_set()

    def active_topics(self):
        with self._lock:
            return self.tail.active_topics().union(*(path["topics"] for path in self._paths.values() if path["connected"])) & set(self._desired)

    def path_snapshot(self):
        return self._pool.snapshot()

    def network_diagnostics(self):
        peers = self.tail.connected_addresses()
        path, adapter = self.network.route(peers, _executable()) if peers else ("unknown", None)
        if peers != self.tail.connected_addresses():
            path, adapter = "unknown", None
        return {"application_proxy": False, "system_proxy": system_proxy(),
                "tail_path": path, "tail_route_hint": adapter,
                "local_endpoints": self._pool.local_endpoints(),
                "receive_Bps": self.network.receive_rates(time.monotonic())}

    def ready_path_generations(self, topics):
        required = set(topics)
        with self._lock:
            return {broker: path["generation"] for broker, path in self._paths.items()
                    if required and path["connected"] and required <= path["topics"] and not self._closed.is_set()}

    def _state(self, ingress: Ingress, state, error):
        if self._closed.is_set() and state != "disconnected":
            return
        with self._lock:
            path = self._paths[ingress.broker_id]
            if ingress.generation < path["generation"]:
                return
            if state == "connected":
                if (ingress.generation == path["generation"]
                        or not self.policy.connected(ingress.broker_id, ingress.generation)):
                    return
                path.update(generation=ingress.generation, connected=True, topics=set())
            elif state == "disconnected":
                self.policy.disconnected(ingress.broker_id, path["generation"])
                path.update(generation=ingress.generation, connected=False, topics=set())
            was_connected = self._connected
            self._connected = bool(self.tail.active_topics()) or any(item["connected"] for item in self._paths.values())
            connected = self._connected
        # Only aggregate zero-to-one/one-to-zero transitions enter the old
        # bridge lifecycle. A single failed path never resets shared inbox/run state.
        if connected and not was_connected:
            self._call(self.on_connect, self, None, {"session_present": False}, 0, None)
        elif was_connected and not connected:
            self._call(self.on_disconnect, self, None, {}, 128, None)
        self._on_paths_changed(self, ingress, state, error)

    def subscribe(self, request, qos=1):
        topics = dict(request) if not isinstance(request, str) else {request: qos}
        if any(not topic or any(char in topic for char in ("#", "+", "\0"))
               or len(topic) > 512 or level not in (0, 1) for topic, level in topics.items()):
            raise ValueError("Only exact bounded subscription topics are allowed")
        with self._lock:
            if self._closed.is_set():
                return mqtt.MQTT_ERR_NO_CONN, 0
            if len(self._pending_subscriptions) >= 1024 or len(set(self._desired) | set(topics)) > 65536:
                return mqtt.MQTT_ERR_QUEUE_SIZE, 0
            for pending_mid, pending in self._pending_subscriptions.items():
                if pending == tuple(topics):
                    return mqtt.MQTT_ERR_SUCCESS, pending_mid
            mid = next(self._sequence)
            self._desired.update(topics)
            self._pending_subscriptions[mid] = tuple(topics)
        try:
            self._pool.subscribe(topics)
        except Exception:
            with self._lock:
                self._pending_subscriptions.pop(mid, None)
            raise
        self._complete_subscriptions()
        return mqtt.MQTT_ERR_SUCCESS, mid

    def _subscribed(self, ingress, topics, complete):
        del complete
        with self._lock:
            path = self._paths[ingress.broker_id]
            if self._closed.is_set() or not path["connected"] or path["generation"] != ingress.generation:
                return
            active = set(topics) & set(self._desired)
            self.policy.subscribed(ingress.broker_id, ingress.generation, active)
            path["topics"].update(active)
        self._complete_subscriptions()
        self._on_paths_changed(self, ingress, "subscribed", "")

    def _complete_subscriptions(self):
        with self._lock:
            completed = [(mid, topics) for mid, topics in self._pending_subscriptions.items()
                         if self.ready_path_generations(topics) or set(topics) <= self.tail.active_topics()]
            for mid, _ in completed:
                self._pending_subscriptions.pop(mid, None)
        for mid, topics in completed:
            self._call(self.on_subscribe, self, None, mid, [1] * len(topics), None)

    def unsubscribe(self, topics):
        topics = {topics} if isinstance(topics, str) else set(topics)
        with self._lock:
            for topic in topics:
                self._desired.pop(topic, None)
            for path in self._paths.values():
                path["topics"].difference_update(topics)
            for mid, pending in list(self._pending_subscriptions.items()):
                if set(pending) & topics:
                    self._pending_subscriptions.pop(mid, None)
            mid = next(self._sequence)
        self.policy.unsubscribe(topics)
        self._pool.unsubscribe(topics)
        return mqtt.MQTT_ERR_SUCCESS, mid

    def _packet(self, ingress, topic, payload):
        self.network.record(ingress.broker_id, len(payload), time.monotonic())
        accepted = self._call(self.on_message, self, None, SimpleNamespace(
            topic=topic, payload=payload, broker_id=ingress.broker_id,
            broker_generation=ingress.generation, received_at_ns=time.perf_counter_ns(),
            received_at_ms=int(time.time() * 1000)))
        if ingress.broker_id == "tail" and accepted is False:
            raise ConnectionError("Link inbox unavailable")

    def publish(self, topic, payload, qos=1, retain=False, *, publication=None, _existing=None):
        if retain or qos != 1:
            raise ValueError("Link requires QoS 1 and retain=false")
        encoded = payload.encode("utf-8") if isinstance(payload, str) else bytes(payload)
        size = publish_packet_bytes(topic, len(encoded))
        with self._lock:
            info = _existing or PublishInfo(next(self._sequence))
        publication = publication or self._classify(topic, encoded)
        if publication is None or size > CATALOG["limits"]["encoded_packet_bytes"]:
            info.rc = mqtt.MQTT_ERR_NO_CONN
            info.reason_code = ("encoded_packet_too_large" if size > CATALOG["limits"]["encoded_packet_bytes"]
                                else "publication_unclassified")
            return info
        now = time.monotonic()
        if publication.bootstrap:
            candidates = list(self.policy.ready_brokers(set(publication.receive_topics)))
            candidates.sort(key=lambda broker: (
                broker != publication.preferred_broker,
                hashlib.sha256(self._seed + encoded[:128] + broker.encode()).digest()))
            # Bootstrap path validation is outside the business route policy.
            with self._lock:
                plans = [(broker, self._paths[broker]["generation"]) for broker in candidates]
        else:
            plans = [(item.broker_id, item.generation) for item in self.policy.plan(
                publication.peer, publication.message_id, publication.traffic, size,
                set(publication.receive_topics), now=now, ingress=publication.preferred_broker,
                attempted=publication.attempted_brokers, authorized_paths=publication.authorized_paths,
                mqtt_only=publication.prefer_mqtt)
                if item.delay == 0]
            if publication.authorized_paths is not None:
                plans = [item for item in plans if item in publication.authorized_paths]
        # This token represents one physical packet. Full durable message hedges
        # and chunk scheduling must be integrated above this adapter.
        info.reason_code = "no_admitted_path"
        for broker, generation in plans:
            attempt_id = secrets.token_hex(16)
            attempt = Attempt(publication.peer, publication.message_id, publication.content_hash,
                              broker, generation, size, publication.traffic, now)
            refusal = self.policy.reserve_reason(attempt_id, attempt)
            if refusal:
                info.reason_code = "attempt_" + refusal
                continue
            try:
                if publication.on_path is not None:
                    publication.on_path(broker, generation)
            except Exception:
                self.policy.discard_attempt(attempt_id)
                raise
            with self._lock:
                fallback = ((topic, encoded) if broker == "tail" and not publication.direct_only and _existing is None
                            and publication.traffic != Traffic.RECEIPT else None)
                self._publications[attempt_id] = (info, publication, fallback, broker, generation)
            if publication.chunk is not None:
                self.policy.track_chunk(publication.peer, publication.chunk, broker, generation, size, now)
            receipt = self._send(broker, generation, topic, encoded, attempt_id=attempt_id)
            if receipt is not None:
                info.broker_id, info.generation = broker, generation
                # A synchronous acknowledgement may already have failed this token.
                if info.rc == mqtt.MQTT_ERR_SUCCESS:
                    info.reason_code = "accepted"
                return info
            info.reason_code = "physical_publish_rejected"
            if publication.chunk is not None:
                self.policy.discard_chunk(publication.peer, publication.chunk)
            with self._lock:
                self._publications.pop(attempt_id, None)
            self.policy.discard_attempt(attempt_id)
        congested = not plans and not publication.bootstrap and bool(self.policy.plan(
            publication.peer, publication.message_id, publication.traffic, size,
            set(publication.receive_topics), now=now, ingress=publication.preferred_broker,
            attempted=publication.attempted_brokers, authorized_paths=publication.authorized_paths,
            include_congested=True, mqtt_only=publication.prefer_mqtt))
        if congested:
            info.reason_code = "path_capacity_deferred"
        info.rc = mqtt.MQTT_ERR_QUEUE_SIZE if plans or congested else mqtt.MQTT_ERR_NO_CONN
        return info

    def publish_transient_control(self, topic, payload, *, publication):
        """Race bounded query copies; return an admitted token, not a peer receipt."""
        if publication is None:
            raise ValueError("Transient control requires an authenticated publication")
        encoded = payload.encode("utf-8") if isinstance(payload, str) else bytes(payload)
        size = publish_packet_bytes(topic, len(encoded))
        if (publication.traffic != Traffic.CONTROL or publication.bootstrap
                or publication.authorized_paths is None or size > self.policy.limits.small_packet_bytes):
            return self.publish(topic, encoded, publication=publication)
        paths = tuple(dict.fromkeys((item.broker_id, item.generation) for item in self.policy.plan(
            publication.peer, publication.message_id, publication.traffic, size, set(publication.receive_topics),
            now=time.monotonic(), attempted=publication.attempted_brokers, authorized_paths=publication.authorized_paths,
            mqtt_only=publication.prefer_mqtt)
            if item.delay == 0 and (item.broker_id, item.generation) in publication.authorized_paths))
        if not paths:
            return self.publish(topic, encoded, publication=replace(publication, prefer_mqtt=False))
        results = []
        authorization_error = None
        for path in paths:
            try:
                # The normal publisher reserves global capacity and rechecks the pair
                # immediately before each copy; no queue or second retry owner is added.
                results.append(self.publish(topic, encoded, publication=replace(publication, authorized_paths=(path,))))
            except ValueError as error:
                authorization_error = error
        accepted = next((item for item in results if item.rc == mqtt.MQTT_ERR_SUCCESS), None)
        if accepted is not None:
            return accepted
        if authorization_error is not None:
            raise authorization_error
        return results[-1]

    def publish_delivery(self, topic, delivery):
        with self._lock:
            info = PublishInfo(next(self._sequence))
        return self.delivery.submit(topic, delivery, info)

    def _delivery_completed(self, info, success):
        self._call(self.on_publish, self, None, info.mid, 0 if success else 128, None)

    def _published(self, receipt):
        if self.delivery.published(receipt):
            return
        with self._lock:
            item = self._publications.get(receipt.attempt_id)
            if item is None or item[-2:] != (receipt.physical.broker_id, receipt.physical.generation):
                return
            self._publications.pop(receipt.attempt_id, None)
        info, publication, fallback, broker, generation = item
        if receipt.broker_acked:
            self.policy.broker_ack(receipt.attempt_id, broker, generation)
        elif fallback and self.is_connected():
            self.policy.discard_attempt(receipt.attempt_id)
            topic, packet = fallback
            try:
                live = self._classify(topic, packet)
                if (live and live.peer == publication.peer and live.authorized_paths
                        and "tail" not in dict(live.authorized_paths)):
                    retry = replace(publication, authorized_paths=live.authorized_paths)
                    if self.publish(topic, packet, publication=retry, _existing=info).rc == mqtt.MQTT_ERR_SUCCESS:
                        return
            except (ValueError, OSError):
                pass
            if info._done.is_set():
                return
        info.rc = mqtt.MQTT_ERR_SUCCESS if receipt.broker_acked else mqtt.MQTT_ERR_NO_CONN
        info.reason_code = "accepted" if receipt.broker_acked else "broker_ack_failed"
        # Business receipt tracking is owned by the durable message dispatcher,
        # not by this Paho compatibility token.
        self.policy.discard_attempt(receipt.attempt_id)
        info._done.set()
        self._call(self.on_publish, self, None, info.mid, 0 if receipt.broker_acked else 128, None)

    def repair_subscriptions(self):
        self._pool.repair()

    def repair_path(self, broker, generation, reason):
        return self._pool.repair_path(broker, generation, reason)

    def disconnect(self):
        self._closed.set()
        self.tail.close()
        self.delivery.close()
        return self._pool.close()

    def wait_closed(self, timeout=None):
        return self._pool.wait_closed(timeout)

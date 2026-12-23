from __future__ import annotations

import threading
import unittest
import hashlib
import tempfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import link_delivery
import mqtt_bridge


LINK_SECRET = "A" * 43
LOCAL_FINGERPRINT = "a" * 64


def paired_client(route_id: str, *, last_seen_at: float = 0.0) -> dict:
    return {
        "client_route_id": route_id,
        "signal_name": f"galaxyssi:{route_id}",
        "link_secret": LINK_SECRET,
        "local_identity_fingerprint": LOCAL_FINGERPRINT,
        "identity_fingerprint": hashlib.sha256(route_id.encode("utf-8")).hexdigest(),
        "last_seen_at": last_seen_at,
    }


class DurableMqttClient:
    def is_connected(self) -> bool:
        return True


class MqttDurableDeliveryTest(unittest.TestCase):
    def test_local_capacity_refusals_do_not_exhaust_unsent_artifact(self):
        peer = paired_client("current")
        wire = '{"scheme":"signal","body":"immutable-artifact-ciphertext"}'
        with (
            tempfile.TemporaryDirectory() as temporary,
            patch.object(link_delivery, "DB_PATH", Path(temporary) / "delivery.db"),
            patch.object(mqtt_bridge, "list_clients", return_value=[peer]),
            patch.object(mqtt_bridge, "get_client", return_value=peer),
            patch.object(mqtt_bridge, "pending_outbound_acks", {}) as pending,
            patch.object(mqtt_bridge, "pending_outbound_priorities", {}),
            patch.object(mqtt_bridge, "outbound_publish_reservations", {}) as reservations,
            patch.object(mqtt_bridge, "early_outbound_acks", {}),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", return_value=SimpleNamespace(
                rc=mqtt_bridge.mqtt.MQTT_ERR_QUEUE_SIZE, mid=91)) as publish,
            patch.object(mqtt_bridge, "encrypt_signal_payload") as encrypt,
        ):
            link_delivery.queue_outbound("current", "artifact-message", "topic", wire,
                priority=mqtt_bridge.OUTBOUND_PRIORITY_ARTIFACT, transport_traffic="chunk")
            for _ in range(link_delivery.OUTBOUND_MAX_ATTEMPTS + 2):
                self.assertEqual({}, mqtt_bridge.flush_outbound_messages(DurableMqttClient()))
                queued = link_delivery.pending_outbound()
                self.assertEqual([(0, wire)], [(row["attempts"], row["wire_payload"]) for row in queued])
                self.assertEqual([], link_delivery.fail_exhausted_outbound())
                self.assertEqual({}, pending)
                self.assertEqual({}, reservations)
            publish.return_value = SimpleNamespace(rc=0, mid=92, is_published=lambda: True)
            sent = mqtt_bridge.flush_outbound_messages(DurableMqttClient())
            self.assertEqual([("current", "artifact-message")], list(sent))
            self.assertEqual("published", link_delivery.outbound_status("current", "artifact-message"))
            self.assertEqual({wire}, {call.args[2] for call in publish.call_args_list})
            encrypt.assert_not_called()

    def test_capacity_deferral_preserves_prior_attempts_and_receipt_race(self):
        for receipt_race in (False, True):
            with self.subTest(receipt_race=receipt_race), tempfile.TemporaryDirectory() as temporary, (
                patch.object(link_delivery, "DB_PATH", Path(temporary) / "delivery.db")
            ), patch.object(mqtt_bridge, "get_client", return_value=paired_client("current")):
                link_delivery.queue_outbound("current", "message", "topic", "unchanged-ciphertext")
                # Two actual attempts existed before this local admission try.
                for _ in range(3):
                    link_delivery.mark_outbound_sending("current", "message")
                def refused(*_args, **_kwargs):
                    if receipt_race:
                        link_delivery.acknowledge_outbound("current", "message")
                    return SimpleNamespace(rc=mqtt_bridge.mqtt.MQTT_ERR_QUEUE_SIZE, mid=91)
                with patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", side_effect=refused):
                    self.assertEqual({}, mqtt_bridge._publish_reserved_outbound(DurableMqttClient(), [{
                        "client_route_id": "current", "message_id": "message",
                        "wire_payload": "unchanged-ciphertext", "transport_traffic": "chunk"}]))
                if receipt_race:
                    self.assertIsNone(link_delivery.outbound_status("current", "message"))
                else:
                    rows = link_delivery.pending_outbound(now=link_delivery.time.time() + 1000)
                    self.assertEqual([2], [row["attempts"] for row in rows])

    def test_non_capacity_failure_keeps_existing_retry_accounting(self):
        peer = paired_client("current")
        selected = [{"client_route_id": "current", "message_id": "message",
                     "wire_payload": "immutable-ciphertext", "transport_traffic": "message"}]
        with (
            patch.object(mqtt_bridge, "get_client", return_value=peer),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", return_value=SimpleNamespace(
                rc=mqtt_bridge.mqtt.MQTT_ERR_NO_CONN, mid=91)),
            patch.object(mqtt_bridge, "mark_outbound_deferred") as deferred,
            patch.object(mqtt_bridge, "mark_outbound_retryable") as retryable,
        ):
            self.assertEqual({}, mqtt_bridge._publish_reserved_outbound(DurableMqttClient(), selected))
            deferred.assert_not_called()
            retryable.assert_called_once_with("current", "message")

    def test_actual_wire_preparation_deferral_replays_same_durable_message(self):
        peer = paired_client("current")
        client = Mock(spec=mqtt_bridge.MqttPoolClient)
        client.is_connected.return_value = True
        client.peer_routes = SimpleNamespace(ready=lambda _: True, prepare_delivery=Mock(
            side_effect=[None, SimpleNamespace(size_bound=1024)]))
        client.policy = SimpleNamespace(limits=SimpleNamespace(small_packet_bytes=65536))
        client.publish_delivery.return_value = SimpleNamespace(rc=0, mid=91, is_published=lambda: True)
        with (
            tempfile.TemporaryDirectory() as temporary,
            patch.object(link_delivery, "DB_PATH", Path(temporary) / "delivery.db"),
            patch.object(mqtt_bridge, "list_clients", return_value=[peer]),
            patch.object(mqtt_bridge, "get_client", return_value=peer),
            patch.object(mqtt_bridge, "pending_outbound_acks", {}) as pending,
            patch.object(mqtt_bridge, "pending_outbound_priorities", {}),
            patch.object(mqtt_bridge, "outbound_publish_reservations", {}) as reservations,
            patch.object(mqtt_bridge, "early_outbound_acks", {}),
            patch.object(mqtt_bridge, "transport_timing"),
            patch.object(mqtt_bridge, "encrypt_signal_payload") as encrypt,
        ):
            # Readiness passes selection but expires at the real wire preparation
            # boundary. No MQTT packet has been submitted at that point.
            wire = '{"scheme":"signal","body":"immutable-test-ciphertext"}'
            link_delivery.queue_outbound("current", "stable-message", "topic", wire)
            self.assertEqual({}, mqtt_bridge.flush_outbound_messages(client))
            self.assertEqual({}, pending)
            self.assertEqual({}, reservations)
            self.assertEqual("queued", link_delivery.outbound_status("current", "stable-message"))
            queued = link_delivery.pending_outbound()
            self.assertEqual([(0, wire)], [(item["attempts"], item["wire_payload"]) for item in queued])
            client.publish_delivery.assert_not_called()

            result = mqtt_bridge.flush_outbound_messages(client)
            self.assertEqual([("current", "stable-message")], list(result))
            client.publish_delivery.assert_called_once()
            self.assertEqual("published", link_delivery.outbound_status("current", "stable-message"))
            self.assertEqual({}, pending)
            self.assertEqual({}, reservations)
            encrypt.assert_not_called()

    def test_route_change_after_selection_does_not_track_a_deferred_token(self):
        client = paired_client("current")
        selected = [{"client_route_id": "current", "message_id": "stable-message",
                     "wire_payload": "immutable-ciphertext", "transport_traffic": "message"}]
        with (
            patch.object(mqtt_bridge, "get_client", return_value=client),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", return_value=mqtt_bridge._DeferredPublishInfo()),
            patch.object(mqtt_bridge, "pending_outbound_acks", {}) as pending,
            patch.object(mqtt_bridge, "pending_outbound_priorities", {}),
            patch.object(mqtt_bridge, "early_outbound_acks", {}),
            patch.object(mqtt_bridge, "mark_outbound_deferred") as retry,
            patch.object(mqtt_bridge, "mark_outbound_published") as published,
        ):
            result = mqtt_bridge._publish_reserved_outbound(DurableMqttClient(), selected)
            self.assertEqual({}, pending, "No MQTT packet exists to acknowledge a deferred publication")
            self.assertEqual({}, result)
            retry.assert_called_once_with("current", "stable-message")
            published.assert_not_called()

    def test_progress_waits_before_encryption_while_final_bypasses_window(self):
        from task_progress_window import TaskProgressWindow
        window = TaskProgressWindow(limit=1)
        running = mqtt_bridge._PendingTaskEvent({"_client_route_id": "phone"}, {"status": "running"}, [])
        final = mqtt_bridge._PendingTaskEvent({"_client_route_id": "phone"}, {"status": "completed"}, [])
        with (patch.object(mqtt_bridge, "task_progress_window", window),
              patch.object(mqtt_bridge, "_ensure_outbound_retry_thread"),
              patch.object(mqtt_bridge, "_agent_task_payload", return_value={"type": "agent_task_event"}),
              patch.object(mqtt_bridge, "desktop_id", return_value="desktop"),
              patch.object(mqtt_bridge, "desktop_name", return_value="Desktop"),
              patch.object(mqtt_bridge, "_publish_phone_payload", return_value=True) as publish):
            self.assertTrue(mqtt_bridge._try_publish_task_event(DurableMqttClient(), running))
            message = publish.call_args.args[2]["message_id"]
            self.assertFalse(mqtt_bridge._try_publish_task_event(DurableMqttClient(), running))
            self.assertTrue(running.flow_limited)
            self.assertEqual(1, publish.call_count)
            self.assertTrue(mqtt_bridge._try_publish_task_event(DurableMqttClient(), final))
            self.assertTrue(publish.call_args.kwargs["durable"])
            self.assertTrue(window.release("phone", message))
            self.assertTrue(mqtt_bridge._try_publish_task_event(DurableMqttClient(), running))

    def test_task_wire_status_selects_reserved_priority(self):
        for status in mqtt_bridge.TERMINAL_STATES:
            with self.subTest(status=status):
                self.assertEqual(mqtt_bridge.OUTBOUND_PRIORITY_TERMINAL,
                    mqtt_bridge._outbound_delivery_priority({
                        "type": "agent_task_event", "task_status": status, "status": "running"}))
        for status in ("waiting_approval", "waiting_input", "paused", "interrupted"):
            with self.subTest(status=status):
                self.assertEqual(mqtt_bridge.OUTBOUND_PRIORITY_INTERACTIVE,
                    mqtt_bridge._outbound_delivery_priority({"type": "agent_task_event", "task_status": status}))
        self.assertEqual(mqtt_bridge.OUTBOUND_PRIORITY_PROGRESS,
            mqtt_bridge._outbound_delivery_priority({"type": "agent_task_event", "task_status": "running"}))

    def test_attachment_controls_have_reserved_priority_below_final_results(self):
        for kind in ("input_attachment_receipt", "input_attachment_request"):
            with self.subTest(kind=kind):
                priority = mqtt_bridge._outbound_delivery_priority({"type": kind, "status": "stored"})
                self.assertGreaterEqual(priority, mqtt_bridge.OUTBOUND_TERMINAL_RESERVE_THRESHOLD)
                self.assertLess(priority, mqtt_bridge.OUTBOUND_PRIORITY_TERMINAL)
        self.assertEqual(mqtt_bridge.OUTBOUND_PRIORITY_NORMAL,
                         mqtt_bridge._outbound_delivery_priority({"type": "input_attachment_chunk"}))

    def test_attachment_receipt_uses_only_one_emergency_slot_at_global_capacity(self):
        client = paired_client("current")
        receipts = [{"client_route_id": "current", "message_id": f"receipt-{i}",
                     "wire_payload": "receipt-wire", "priority": mqtt_bridge.OUTBOUND_PRIORITY_DEPENDENCY}
                    for i in range(3)]
        with (
            patch.object(mqtt_bridge, "pending_outbound_acks", {}),
            patch.object(mqtt_bridge, "list_clients", return_value=[client]),
            patch.object(mqtt_bridge, "outbound_inflight_count", side_effect=lambda **kwargs:
                mqtt_bridge.MAX_DURABLE_OUTBOUND_INFLIGHT_PER_CLIENT if kwargs.get("client_route_id")
                else mqtt_bridge.MAX_DURABLE_OUTBOUND_INFLIGHT),
            patch.object(mqtt_bridge, "fail_exhausted_outbound", return_value=[]),
            patch.object(mqtt_bridge, "pending_outbound", return_value=receipts),
            patch.object(mqtt_bridge, "get_client", return_value=client),
            patch.object(mqtt_bridge, "mark_outbound_batch_sending") as mark,
            patch.object(mqtt_bridge, "track_outbound_publish"),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", return_value=SimpleNamespace(rc=0, mid=1)) as publish,
        ):
            mqtt_bridge.flush_outbound_messages(DurableMqttClient())
        mark.assert_called_once_with([("current", "receipt-0")])
        publish.assert_called_once()

    def test_pending_broker_ack_does_not_republish_or_block_another_route(self) -> None:
        clients = [paired_client("slow"), paired_client("healthy")]
        def pending(*, client_route_id, limit, **kwargs):
            return [{"client_route_id": client_route_id, "message_id": "same-id",
                     "topic": "old", "wire_payload": "same-ciphertext"}]
        with (
            patch.object(mqtt_bridge, "pending_outbound_acks", {7: ("slow", "same-id")}),
            patch.object(mqtt_bridge, "list_clients", return_value=clients),
            patch.object(mqtt_bridge, "outbound_inflight_count", return_value=0),
            patch.object(mqtt_bridge, "fail_exhausted_outbound", return_value=[]),
            patch.object(mqtt_bridge, "pending_outbound", side_effect=pending),
            patch.object(mqtt_bridge, "get_client", side_effect=lambda r: next(c for c in clients if c["client_route_id"] == r)),
            patch.object(mqtt_bridge, "mark_outbound_batch_sending") as mark,
            patch.object(mqtt_bridge, "track_outbound_publish"),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload",
                         return_value=SimpleNamespace(rc=0, mid=8)) as publish,
        ):
            mqtt_bridge.flush_outbound_messages(DurableMqttClient())
            mark.assert_called_once_with([("healthy", "same-id")])
            publish.assert_called_once()

    def tearDown(self) -> None:
        mqtt_bridge.outbound_retry_stop_event.set()
        thread = mqtt_bridge.outbound_retry_thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=2.0)
        mqtt_bridge.outbound_retry_thread = None

    def test_existing_durable_message_does_not_advance_signal_session_again(self) -> None:
        client_record = paired_client("current-route")
        with (
            patch.object(
                mqtt_bridge,
                "make_envelope",
                return_value={"message_id": "stable-message"},
            ),
            patch.object(mqtt_bridge, "outbound_status", return_value="published"),
            patch.object(mqtt_bridge, "encrypt_signal_payload") as encrypt,
            patch.object(mqtt_bridge, "flush_outbound_messages", return_value={}) as flush,
        ):
            result = mqtt_bridge._publish_to_registered_client(
                DurableMqttClient(),
                client_record,
                {"message_id": "stable-message", "type": "text"},
            )

        encrypt.assert_not_called()
        flush.assert_called_once_with(
            unittest.mock.ANY,
            preferred_client_route_id="current-route",
        )
        self.assertTrue(result.deferred)

    def test_pairing_revocation_waits_for_broker_ack_without_durable_queue(self) -> None:
        info = SimpleNamespace(
            rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS,
            is_published=lambda: True,
        )
        target = {
            "client_route_id": "phone-a",
            "signal_name": "galaxyssi:phone-a",
            "topics": {"control": "phone-a/control"},
        }
        with (
            patch.object(mqtt_bridge, "is_paired", return_value=True),
            patch.object(mqtt_bridge, "_target_clients", return_value=[target]),
            patch.object(
                mqtt_bridge,
                "_publish_to_registered_client",
                return_value=info,
            ) as publish,
        ):
            result = mqtt_bridge.publish_pairing_revoked(
                DurableMqttClient(),
                client_route_id="phone-a",
            )

        self.assertTrue(result["ok"])
        self.assertFalse(publish.call_args.kwargs["durable"])
        self.assertNotIn("retain", publish.call_args.kwargs)

    def test_pairing_revocation_reports_missing_broker_ack(self) -> None:
        info = SimpleNamespace(
            rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS,
            is_published=lambda: False,
        )
        with (
            patch.object(mqtt_bridge, "is_paired", return_value=True),
            patch.object(
                mqtt_bridge,
                "_target_clients",
                return_value=[{"client_route_id": "phone-a"}],
            ),
            patch.object(
                mqtt_bridge,
                "_publish_to_registered_client",
                return_value=info,
            ),
            patch.object(mqtt_bridge, "time") as clock,
        ):
            clock.monotonic.side_effect = [0.0, 2.0, 2.0]
            result = mqtt_bridge.publish_pairing_revoked(
                DurableMqttClient(),
                client_route_id="phone-a",
            )

        self.assertFalse(result["ok"])
        self.assertEqual(0, result["acknowledged"])

    def test_wire_payload_is_never_retained(self) -> None:
        mqttc = unittest.mock.Mock()
        info = SimpleNamespace(rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS)
        mqttc.publish.return_value = info

        with (
            patch.object(mqtt_bridge, "encode_wire_payload", return_value=["inner"]),
            patch.object(mqtt_bridge, "seal_wire_packet", return_value="packet"),
        ):
            result = mqtt_bridge._publish_mqtt_wire_payload(
                mqttc,
                "phone-a/control",
                "encrypted-revocation",
                LINK_SECRET,
            )

        self.assertIs(info, result)
        mqttc.publish.assert_called_once_with(
            "phone-a/control",
            "packet",
            qos=mqtt_bridge.MQTT_QOS,
        )

    def test_flush_round_robins_routes_and_prefers_current_client(self) -> None:
        clients = [
            paired_client("current", last_seen_at=200.0),
            paired_client("offline", last_seen_at=100.0),
        ]
        clients_by_route = {item["client_route_id"]: item for item in clients}
        candidates = {
            "current": [
                {
                    "client_route_id": "current",
                    "message_id": f"current-{index}",
                    "topic": f"current/{index}",
                    "wire_payload": f"current-wire-{index}",
                }
                for index in range(4)
            ],
            "offline": [
                {
                    "client_route_id": "offline",
                    "message_id": f"offline-{index}",
                    "topic": f"offline/{index}",
                    "wire_payload": f"offline-wire-{index}",
                }
                for index in range(4)
            ],
        }
        published_topics: list[str] = []

        def pending(*, client_route_id: str, limit: int, **kwargs):
            return [dict(item) for item in candidates[client_route_id][:limit]]

        def publish(_mqttc, topic: str, _wire_payload: str, _link_secret: str, *, timing_scope=None, transport_traffic="message"):
            self.assertEqual("message", transport_traffic)
            published_topics.append(topic)
            return SimpleNamespace(rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS, mid=len(published_topics))

        with (
            patch.object(mqtt_bridge, "list_clients", return_value=clients),
            patch.object(mqtt_bridge, "outbound_inflight_count", return_value=0),
            patch.object(mqtt_bridge, "fail_exhausted_outbound", return_value=[]),
            patch.object(mqtt_bridge, "pending_outbound", side_effect=pending),
            patch.object(mqtt_bridge, "get_client", side_effect=clients_by_route.get),
            patch.object(mqtt_bridge, "mark_outbound_batch_sending"),
            patch.object(mqtt_bridge, "track_outbound_publish"),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", side_effect=publish),
        ):
            mqtt_bridge.flush_outbound_messages(
                DurableMqttClient(),
                preferred_client_route_id="current",
            )

        self.assertEqual(
            [
                mqtt_bridge._topics_for_client(clients_by_route["current"]).send,
                mqtt_bridge._topics_for_client(clients_by_route["offline"]).send,
                mqtt_bridge._topics_for_client(clients_by_route["current"]).send,
                mqtt_bridge._topics_for_client(clients_by_route["offline"]).send,
            ],
            published_topics,
        )

    def test_retry_loop_prepares_persisted_task_results_before_transport_flush(self) -> None:
        mqtt_client = DurableMqttClient()
        mqtt_bridge.outbound_retry_stop_event.clear()
        mqtt_bridge.outbound_retry_wake_event.clear()
        order = []

        def finish_after_flush(_mqttc) -> None:
            order.append("transport")
            mqtt_bridge.outbound_retry_stop_event.set()

        with (
            patch.object(mqtt_bridge, "client", mqtt_client),
            patch.object(mqtt_bridge, "OUTBOUND_RETRY_POLL_SECONDS", 0.001),
            patch.object(mqtt_bridge, "flush_pending_inbound_messages", side_effect=lambda _: order.append("inbox")),
            patch.object(mqtt_bridge, "flush_pending_task_results", side_effect=lambda _: order.append("results")) as task_results,
            patch.object(
                mqtt_bridge,
                "flush_outbound_messages",
                side_effect=finish_after_flush,
            ) as transport,
        ):
            mqtt_bridge._outbound_retry_loop()

        task_results.assert_called_once_with(mqtt_client)
        self.assertEqual(2, transport.call_count)
        self.assertEqual(["transport", "inbox", "results", "transport"], order)

    def test_terminal_result_uses_reserved_slot_when_progress_fills_route(self) -> None:
        terminal = {
            "client_route_id": "current",
            "message_id": "final",
            "topic": "current/down",
            "wire_payload": "final-wire",
            "priority": mqtt_bridge.OUTBOUND_PRIORITY_TERMINAL,
            "transport_traffic": "final",
        }
        client_record = paired_client("current", last_seen_at=1.0)
        published_topics: list[str] = []

        def publish(_mqttc, topic: str, _wire_payload: str, _link_secret: str, *, timing_scope=None, transport_traffic="message"):
            self.assertEqual("final", transport_traffic)
            published_topics.append(topic)
            return SimpleNamespace(
                rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS,
                mid=len(published_topics),
                is_published=lambda: False,
            )

        with (
            patch.object(
                mqtt_bridge,
                "list_clients",
                return_value=[client_record],
            ),
            patch.object(
                mqtt_bridge,
                "outbound_inflight_count",
                return_value=mqtt_bridge.MAX_DURABLE_OUTBOUND_INFLIGHT_PER_CLIENT,
            ),
            patch.object(mqtt_bridge, "fail_exhausted_outbound", return_value=[]),
            patch.object(mqtt_bridge, "pending_outbound", return_value=[terminal]),
            patch.object(mqtt_bridge, "get_client", return_value=client_record),
            patch.object(mqtt_bridge, "mark_outbound_batch_sending"),
            patch.object(mqtt_bridge, "track_outbound_publish"),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", side_effect=publish),
        ):
            mqtt_bridge.flush_outbound_messages(DurableMqttClient())

        self.assertEqual([mqtt_bridge._topics_for_client(client_record).send], published_topics)

    def test_durable_queue_lock_is_released_before_mqtt_publish(self) -> None:
        lock_was_available = threading.Event()
        candidate = {
            "client_route_id": "current",
            "message_id": "message",
            "topic": "current/down",
            "wire_payload": "wire",
            "priority": mqtt_bridge.OUTBOUND_PRIORITY_NORMAL,
        }
        client_record = paired_client("current", last_seen_at=1.0)

        def publish(_mqttc, _topic: str, _wire_payload: str, _link_secret: str, *, timing_scope=None, transport_traffic="message"):
            self.assertEqual("message", transport_traffic)
            def acquire_lock() -> None:
                with mqtt_bridge.durable_outbound_lock:
                    lock_was_available.set()

            worker = threading.Thread(target=acquire_lock)
            worker.start()
            worker.join(timeout=1.0)
            return SimpleNamespace(
                rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS,
                mid=1,
                is_published=lambda: False,
            )

        with (
            patch.object(
                mqtt_bridge,
                "list_clients",
                return_value=[client_record],
            ),
            patch.object(mqtt_bridge, "outbound_inflight_count", return_value=0),
            patch.object(mqtt_bridge, "fail_exhausted_outbound", return_value=[]),
            patch.object(mqtt_bridge, "pending_outbound", return_value=[candidate]),
            patch.object(mqtt_bridge, "get_client", return_value=client_record),
            patch.object(mqtt_bridge, "mark_outbound_batch_sending"),
            patch.object(mqtt_bridge, "track_outbound_publish"),
            patch.object(mqtt_bridge, "_publish_mqtt_wire_payload", side_effect=publish),
        ):
            mqtt_bridge.flush_outbound_messages(DurableMqttClient())

        self.assertTrue(lock_was_available.is_set())

    def test_running_progress_is_best_effort_but_terminal_event_is_durable(self) -> None:
        base_task = {
            "task_id": "task-1",
            "client_route_id": "route-1",
            "client_conversation_id": "conversation-1",
            "client_turn_id": "turn-1",
            "events": [{"event_id": "event-1", "kind": "reasoning", "title": "Working"}],
        }
        wire = {"_client_route_id": "route-1"}
        with (
            patch.object(mqtt_bridge, "_agent_task_payload", return_value={"type": "agent_task_event"}),
            patch.object(mqtt_bridge, "_publish_phone_payload", return_value=True) as publish,
        ):
            running = mqtt_bridge._PendingTaskEvent(wire, {**base_task, "status": "running"}, [])
            completed = mqtt_bridge._PendingTaskEvent(wire, {**base_task, "status": "completed"}, [])
            self.assertTrue(mqtt_bridge._try_publish_task_event(DurableMqttClient(), running))
            self.assertTrue(mqtt_bridge._try_publish_task_event(DurableMqttClient(), completed))

        self.assertFalse(publish.call_args_list[0].kwargs["durable"])
        self.assertTrue(publish.call_args_list[1].kwargs["durable"])

    def test_task_result_enqueue_restores_retry_worker(self) -> None:
        payload = {
            "task_id": "task-1",
            "client_route_id": "route-1",
            "conversation_id": "conversation-1",
            "turn_id": "turn-1",
            "contact_id": "contact-1", "source_message_id": "source-1", "agent_id": "codex",
        }
        wire_payload = {"_client_route_id": "route-1"}

        with (
            patch.object(mqtt_bridge, "queue_task_result"),
            patch.object(mqtt_bridge, "_ensure_outbound_retry_thread") as ensure_retry,
            patch.object(mqtt_bridge, "_publish_phone_payload", return_value=False),
            patch.object(mqtt_bridge, "outbound_status", return_value=None),
        ):
            published = mqtt_bridge._publish_or_queue_task_result(
                DurableMqttClient(),
                wire_payload,
                payload,
            )

        self.assertFalse(published)
        ensure_retry.assert_called_once_with()


if __name__ == "__main__":
    unittest.main()

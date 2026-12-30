from __future__ import annotations

import json
import threading
import unittest
from unittest.mock import Mock, patch

import mqtt_bridge


class ConnectorPresenceTest(unittest.TestCase):
    def test_native_index_mirrors_available_ids_without_descriptions_or_grants(self):
        from desktop_native_tools import _specs, TOOL_VERSION
        from pairing_access import grant_for_executor
        target = {"client_route_id": "client", "access": grant_for_executor(True)}
        specs = {spec.tool_id: spec for spec in _specs()}
        with patch("desktop_native_tools.desktop_native_tool_registry") as registry:
            registry.return_value.specs = specs
            index = mqtt_bridge._native_tool_index(target)
            self.assertEqual(sorted(spec.tool_id for spec in specs.values()
                                    if spec.public()["availability"]["status"] == "available"), index["ids"])
            self.assertEqual(TOOL_VERSION, index["tool_version"])
            self.assertEqual({"client_route_id", "contract_version", "tool_version", "generated_at", "ids",
                              "receipt_lookup_v1"}, set(index))
            self.assertIs(index["receipt_lookup_v1"], True)
            self.assertLess(len(json.dumps(index)), 2048)
            registry.reset_mock()
            target["access"] = grant_for_executor(False)
            restricted = mqtt_bridge._native_tool_index(target)
            self.assertEqual([], restricted["ids"])
            self.assertIs(restricted["receipt_lookup_v1"], False)
            registry.assert_not_called()

    def test_status_carries_index_only_to_requesting_route_and_falls_back_on_error(self):
        sender = Mock(return_value=Mock(mid=1, rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS))
        with (
            patch.object(mqtt_bridge, "is_paired", return_value=True),
            patch.object(mqtt_bridge, "desktop_id", return_value="pc"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Desktop"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "fingerprint"}),
            patch.object(mqtt_bridge, "mobile_connector_agents", return_value=[]),
            patch.object(mqtt_bridge, "_target_clients", return_value=[{"client_route_id": "a"}, {"client_route_id": "b"}]),
            patch.object(mqtt_bridge, "_native_tool_index", return_value={"ids": ["tool"]}) as index,
            patch.object(mqtt_bridge, "_publish_to_registered_client", sender),
        ):
            mqtt_bridge.publish_connector_status(Mock(), client_route_id="a")
            index.assert_not_called()
            mqtt_bridge.publish_connector_status(Mock(), client_route_id="a", include_native_tools=True)
            self.assertIn("native_tools_v1", sender.call_args_list[-2].args[2])
            self.assertNotIn("native_tools_v1", sender.call_args_list[-1].args[2])
            index.side_effect = RuntimeError()
            mqtt_bridge.publish_connector_status(Mock(), client_route_id="a", include_native_tools=True)
            self.assertEqual(6, sender.call_count)
            self.assertNotIn("native_tools_v1", sender.call_args_list[-2].args[2])

    def test_native_index_is_published_before_relay_setup_and_provider_probes(self):
        completed = threading.Event()
        order = []
        def status(*args, **kwargs):
            order.append(("status", kwargs.get("include_native_tools")))
            return {"ok": True}
        def full(*args):
            order.append("full")
            completed.set()
        with (
            patch.object(mqtt_bridge, "publish_connector_status", side_effect=status),
            patch("blob_configuration.publish_configuration", side_effect=lambda *args: order.append("relay")),
            patch.object(mqtt_bridge, "publish_capability_manifest", side_effect=full),
        ):
            self.assertTrue(mqtt_bridge._schedule_requested_connector_state(
                Mock(), "a", include_native_tools=True, include_capability_manifest=True,
                include_blob_configuration=True))
            self.assertTrue(completed.wait(3))
            self.assertEqual([("status", True), "relay", "full"], order)

    def test_model_catalog_change_invalidates_presence_fingerprint(self) -> None:
        old = [{"id": "pc:codex", "status": "ready", "invocation_profile": {
            "models": [{"id": "gpt-6-astra"}],
        }}]
        updated = json.loads(json.dumps(old))
        updated[0]["invocation_profile"]["models"].extend([
            {"id": "gpt-6-sol"}, {"id": "gpt-6-luna"},
        ])
        with (
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
        ):
            self.assertNotEqual(mqtt_bridge._connector_status_fingerprint(old),
                                mqtt_bridge._connector_status_fingerprint(updated))

    def test_gpt6_catalog_reaches_phone_and_watch_in_full_and_compact_status(self) -> None:
        from agent_invocation_profiles import invocation_profile_for
        profile = invocation_profile_for("codex", ["codex", "--model", "gpt-5.6-sol"]).public()
        diagnostics = {"agents": [{
            "id": "codex", "mobile_contact_id": "codex", "name": "Codex", "kind": "codex",
            "status": "ready", "invocation_profile": profile,
        }]}
        with (
            patch.object(mqtt_bridge, "connector_diagnostics", return_value=diagnostics),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
            patch.object(mqtt_bridge, "get_client", return_value=None),
        ):
            for detailed in (False, True):
                with self.subTest(detailed=detailed):
                    agents = mqtt_bridge.mobile_connector_agents("a" * 22, detailed=detailed)
                    advertised = agents[0]["invocation_profile"]
                    self.assertEqual("gpt-5.6-sol", advertised["default_model"])
                    ids = [model["id"] for model in advertised["models"]]
                    for model in ("gpt-6-astra", "gpt-6-sol", "gpt-6-luna"):
                        self.assertIn(model, ids)
                        self.assertEqual(1, ids.count(model))

    def setUp(self) -> None:
        with mqtt_bridge.connector_status_state_lock:
            mqtt_bridge.connector_status_fingerprints.clear()
            mqtt_bridge.connector_status_last_publish_at.clear()

    def tearDown(self) -> None:
        with mqtt_bridge.connector_status_state_lock:
            mqtt_bridge.connector_status_fingerprints.clear()
            mqtt_bridge.connector_status_last_publish_at.clear()

    def test_codex_cooldown_expiry_triggers_new_phone_status_without_new_grants(self):
        import agent_gateway
        from pairing_access import grant_for_executor
        route = "a" * 22
        target = {"client_route_id": route, "access": grant_for_executor(False)}
        spec = agent_gateway.BASE_AGENTS["codex"]
        runtime = {"status": "unavailable", "unavailable_until": 1000, "active_tasks": 0}
        with (
            patch.object(agent_gateway, "_agent_runtime_snapshot", return_value=runtime),
            patch.object(agent_gateway, "_quick_agent_available", return_value=(True, "Command detected")),
            patch.object(mqtt_bridge, "connector_diagnostics", side_effect=lambda **_: {
                "agents": [agent_gateway.agent_status(spec, quick=True)]}),
            patch.object(mqtt_bridge, "desktop_id", return_value="pc"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
            patch.object(mqtt_bridge, "get_client", return_value=target),
            patch.object(mqtt_bridge, "list_clients", return_value=[target]),
            patch.object(agent_gateway.time, "time", return_value=999) as clock,
        ):
            before = mqtt_bridge.mobile_connector_agents(route, detailed=False)
            self.assertEqual("unavailable", before[0]["status"])
            mqtt_bridge._record_connector_status_publish(route, before, published_at=50)
            self.assertEqual([], mqtt_bridge._due_connector_status_publications(now=51))
            clock.return_value = 1000
            self.assertEqual([(route, "state_changed")], mqtt_bridge._due_connector_status_publications(now=52))
            after = mqtt_bridge.mobile_connector_agents(route, detailed=False)
            self.assertEqual("ready", after[0]["status"])
            self.assertEqual("degraded", after[0]["runtime_status"])
            self.assertEqual(before[0]["desktop_access_scopes"], after[0]["desktop_access_scopes"])

    def test_mobile_agent_status_uses_epoch_milliseconds(self) -> None:
        diagnostics = {
            "agents": [
                {
                    "id": "codex",
                    "mobile_contact_id": "codex",
                    "name": "Codex",
                    "kind": "codex",
                    "status": "ready",
                    "invocation_profile": {
                        "default_model": "gpt-5.6-sol",
                        "models": [{"id": "gpt-5.6-sol", "display_name": "gpt-5.6-sol"}],
                        "reasoning_efforts": ["low", "medium", "high", "xhigh"],
                    },
                }
            ]
        }
        with (
            patch.object(mqtt_bridge, "connector_diagnostics", return_value=diagnostics),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
            patch.object(mqtt_bridge, "get_client", return_value=None),
        ):
            agents = mqtt_bridge.mobile_connector_agents("a" * 22)

        self.assertEqual(1, len(agents))
        self.assertGreater(agents[0]["updated_at"], 1_000_000_000_000)
        self.assertEqual(
            "gpt-5.6-sol",
            agents[0]["invocation_profile"]["default_model"],
        )
        self.assertIn("xhigh", agents[0]["invocation_profile"]["reasoning_efforts"])

    def test_compact_mobile_agent_status_omits_heavy_routing_metadata(self) -> None:
        diagnostics = {
            "agents": [
                {
                    "id": "codex",
                    "mobile_contact_id": "codex",
                    "name": "Codex",
                    "kind": "codex",
                    "status": "ready",
                    "invocation_profile": {
                        "default_model": "gpt-5.6-sol",
                        "models": [{"id": "gpt-5.6-sol", "display_name": "gpt-5.6-sol"}],
                        "reasoning_efforts": ["low", "medium", "high", "xhigh"],
                    },
                    "adapter": {
                        "capabilities": ["code"] * 200,
                        "protocols": ["acp"] * 200,
                        "metadata": "x" * 20_000,
                    },
                }
            ],
            "provider_profiles": {
                "profiles": [{"resource_id": "codex", "metadata": "y" * 20_000}]
            },
        }
        with (
            patch.object(mqtt_bridge, "connector_diagnostics", return_value=diagnostics),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
        ):
            agents = mqtt_bridge.mobile_connector_agents("", detailed=False)

        self.assertEqual(1, len(agents))
        self.assertNotIn("adapter", agents[0])
        self.assertEqual(["pinned_team_codex_v1"], agents[0]["capabilities"])
        self.assertNotIn("provider_profile", agents[0])
        self.assertNotIn("reputation", agents[0])
        self.assertEqual(
            "gpt-5.6-sol",
            agents[0]["invocation_profile"]["default_model"],
        )
        self.assertLess(len(json.dumps(agents).encode("utf-8")), 2_048)

    def test_reconnect_requires_explicit_full_manifest_request(self) -> None:
        self.assertFalse(mqtt_bridge._capability_manifest_requested({}))
        self.assertFalse(
            mqtt_bridge._capability_manifest_requested(
                {"capability_manifest_version": 1}
            )
        )
        self.assertTrue(
            mqtt_bridge._capability_manifest_requested(
                {"request_capability_manifest": True}
            )
        )

    def test_full_manifest_has_one_canonical_agent_collection(self) -> None:
        control = Mock()
        control.status.return_value = {
            "contract_version": "1",
            "desktop_surface_contract": "1",
            "enabled": False,
            "require_unlocked": False,
            "allowed_tools": [],
            "authorizations": [],
        }
        native = Mock()
        native.manifest.return_value = {"tools": []}
        handles = Mock()
        handles.status.return_value = {"contract": "1"}
        marketplace = Mock()
        marketplace.catalog.return_value = {"items": []}
        whisper = Mock()
        whisper.capability.return_value = {"available": False}
        with (
            patch.object(mqtt_bridge, "connector_diagnostics", return_value={"provider_profiles": {"profiles": []}}),
            patch.object(mqtt_bridge, "get_client", return_value=None),
            patch.object(mqtt_bridge, "client_grant", return_value={"profile": "restricted", "scopes": []}),
            patch.object(mqtt_bridge, "has_full_executor", return_value=False),
            patch.object(mqtt_bridge, "mobile_connector_agents", return_value=[{"id": "desktop-test:codex"}]),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch("desktop_control.desktop_control_manager", return_value=control),
            patch("desktop_native_tools.desktop_native_tool_registry", return_value=native),
            patch("provider_profiles.routable_model_profiles", return_value=[]),
            patch("remote_whisper_node.remote_whisper_node", return_value=whisper),
            patch("tool_handle_registry.tool_handle_registry", return_value=handles),
            patch("tool_marketplace.tool_marketplace", return_value=marketplace),
        ):
            manifest = mqtt_bridge.capability_manifest("route")

        self.assertEqual(mqtt_bridge.CAPABILITY_MANIFEST_VERSION, manifest["manifest_version"])
        self.assertNotIn("agents", manifest)
        self.assertEqual([{"id": "desktop-test:codex"}], manifest["connector_agents"])
        self.assertEqual(mqtt_bridge.DIRECT_LIMIT_BYTES, manifest["limits"]["mqtt_direct_wire_bytes"])
        self.assertEqual(mqtt_bridge.CHUNK_DATA_BYTES, manifest["limits"]["mqtt_fragment_data_bytes"])
        self.assertEqual(mqtt_bridge.MAX_FRAGMENT_BUFFER_BYTES, manifest["limits"]["mqtt_fragment_buffer_bytes"])

    def test_lightweight_status_refresh_runs_off_the_message_worker(self) -> None:
        published = threading.Event()

        def publish_status(*_args, **_kwargs):
            published.set()
            return {"ok": True}

        with (
            patch.object(mqtt_bridge, "publish_connector_status", side_effect=publish_status),
            patch.object(mqtt_bridge, "publish_capability_manifest") as publish_manifest,
        ):
            scheduled = mqtt_bridge._schedule_requested_connector_state(
                Mock(),
                "route-test",
                include_capability_manifest=False,
            )
            self.assertTrue(scheduled)
            self.assertTrue(published.wait(1.0))
            publish_manifest.assert_not_called()

    def test_status_fingerprint_ignores_delivery_timestamp(self) -> None:
        with (
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
        ):
            first = mqtt_bridge._connector_status_fingerprint(
                [{"id": "desktop-test:codex", "status": "ready", "updated_at": 1}]
            )
            second = mqtt_bridge._connector_status_fingerprint(
                [{"id": "desktop-test:codex", "status": "ready", "updated_at": 999_999}]
            )

        self.assertEqual(first, second)

    def test_capacity_heartbeat_is_small_non_durable_and_does_not_hide_roster_changes(self):
        sender = Mock(return_value=Mock(mid=1, rc=mqtt_bridge.mqtt.MQTT_ERR_SUCCESS))
        pool = {"active": 2, "pending": 1, "max_workers": 2, "closed": False}
        with (
            patch.object(mqtt_bridge, "is_paired", return_value=True),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop_a"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Lab"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
            patch.object(mqtt_bridge, "mobile_connector_agents") as inventory,
            patch.object(mqtt_bridge, "_target_clients", return_value=[{"client_route_id": "a"}]),
            patch.object(mqtt_bridge.agent_task_manager.model_work_pool, "snapshot", return_value=pool),
            patch.object(mqtt_bridge, "_record_connector_status_publish") as record,
            patch.object(mqtt_bridge, "_publish_to_registered_client", sender),
        ):
            mqtt_bridge.publish_connector_status(Mock(), "capacity_heartbeat", client_route_id="a")
            payload = sender.call_args.args[2]
            self.assertEqual("desktop_a", payload["desktop_id"])
            self.assertNotIn("connector_agents", payload)
            self.assertFalse(sender.call_args.kwargs["durable"])
            self.assertEqual(2, payload["desktop_capacity_v1"]["active"])
            self.assertEqual(2, payload["desktop_capacity_v1"]["slots"])
            pool["closed"] = True
            self.assertEqual(0, mqtt_bridge._desktop_capacity()["slots"])
            inventory.assert_not_called()
            record.assert_not_called()

    def test_status_is_published_only_after_change_or_four_hour_refresh(self) -> None:
        route_id = "route-test"
        ready = [{"id": "desktop-test:codex", "status": "ready", "updated_at": 1}]
        busy = [{"id": "desktop-test:codex", "status": "busy", "updated_at": 2}]
        agents = ready

        def current_agents(*_args, **_kwargs):
            return agents

        with (
            patch.object(mqtt_bridge, "list_clients", return_value=[{"client_route_id": route_id}]),
            patch.object(mqtt_bridge, "mobile_connector_agents", side_effect=current_agents),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test PC"),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "abc"}),
        ):
            mqtt_bridge._record_connector_status_publish(route_id, ready, published_at=100.0)
            self.assertEqual([], mqtt_bridge._due_connector_status_publications(now=160.0))
            self.assertEqual([(route_id, "capacity_heartbeat")],
                             mqtt_bridge._due_connector_status_publications(now=160.0, include_heartbeats=True))

            agents = busy
            self.assertEqual(
                [(route_id, "state_changed")],
                mqtt_bridge._due_connector_status_publications(now=161.0),
            )

            mqtt_bridge._record_connector_status_publish(route_id, busy, published_at=200.0)
            self.assertEqual(
                [(route_id, "periodic_refresh")],
                mqtt_bridge._due_connector_status_publications(
                    now=200.0 + mqtt_bridge.CONNECTOR_STATUS_REFRESH_SECONDS
                ),
            )


if __name__ == "__main__":
    unittest.main()

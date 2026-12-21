import hashlib
import hmac
import os
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from fastapi.testclient import TestClient

import main
import pairing_state
import agent_gateway
import agent_config


class ManagedDesktopTests(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, GALAXYSSI_DESKTOP_MANAGED="1",
                         GALAXYSSI_DISABLE_HERMES="1", GALAXYSSI_DESKTOP_TASK_STREAM_TOKEN="unit-secret")
        env.start()
        self.addCleanup(env.stop)
        self.client = TestClient(main.app, base_url="http://127.0.0.1:8765")
        self.addCleanup(self.client.close)
        self.headers = {"X-GalaxySSI-Token": "unit-secret"}

    def test_only_matching_desktop_can_access_pairing(self):
        with patch.object(main, "galaxyssi_pairing_qr", return_value={"ok": True}) as qr:
            for route in ["/api/pairing/qr", "/galaxyssi/verify", "/api/desktop/tasks", "/api/agents"]:
                self.assertEqual(self.client.get(route).status_code, 401)
            for origin in ["null", "https://example.invalid"]:
                self.assertEqual(self.client.get("/api/pairing/qr", headers={
                    **self.headers, "Origin": origin}).status_code, 403)
            qr.assert_not_called()
            self.assertEqual(self.client.get("/api/pairing/qr", headers=self.headers).json(), {"ok": True})
            qr.assert_called_once()

    def test_event_credential_is_not_an_api_key(self):
        key = hmac.digest(b"unit-secret", b"galaxyssi-task-events-v1", "sha256").hex()
        def accepts(value):
            return main._desktop_task_stream_authorized(SimpleNamespace(headers={
                "sec-websocket-protocol": "galaxyssi-task-stream, " + value}))
        self.assertTrue(accepts(key))
        self.assertFalse(accepts("unit-secret"))
        self.assertEqual(self.client.get("/api/agents", headers={"X-GalaxySSI-Token": key}).status_code, 401)

    def test_pairing_is_authenticated_and_not_cached_outside_managed_launcher(self):
        with patch.dict(os.environ, GALAXYSSI_DESKTOP_MANAGED="0"), \
                patch.object(main, "galaxyssi_pairing_qr", return_value={"ok": True}) as qr:
            for path in ("/api/pairing/qr", "/api/pairing/payload", "/galaxyssi/verify", "/api/pairing/status"):
                self.assertEqual(self.client.get(path).status_code, 401)
            qr.assert_not_called()
            response = self.client.get("/api/pairing/qr", headers=self.headers)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.headers["cache-control"], "no-store")

    def test_dismiss_is_authenticated_and_only_closes_the_matching_invitation(self):
        with patch.object(pairing_state, "_tokens", {}):
            path = "/api/pairing/dismiss"
            old = pairing_state.new_pairing_session()
            current = pairing_state.new_pairing_session()
            body = {"offer_id": current["offer_id"]}
            self.assertEqual(self.client.post(path, json=body).status_code, 401)
            stale = self.client.post(path, json={"offer_id": old["offer_id"]}, headers=self.headers)
            self.assertEqual(stale.json(), {"dismissed": False})
            self.assertTrue(pairing_state.validate_pairing_token(current["token"]))
            self.assertEqual(self.client.post(path, json=body, headers=self.headers).json(), {"dismissed": True})
            self.assertFalse(pairing_state.validate_pairing_token(current["token"]))
            self.assertEqual(self.client.post(path, json=body, headers=self.headers).json(), {"dismissed": False})

    def test_health_proof_is_bound_to_nonce(self):
        for nonce in ["a" * 64, "b" * 64]:
            result = self.client.get("/health", params={"challenge": nonce})
            expected = hmac.new(b"unit-secret", ("galaxyssi-health-v1:" + nonce).encode(), hashlib.sha256)
            self.assertEqual(result.json()["instance_proof"], expected.hexdigest())
            self.assertNotIn("unit-secret", result.text)

    def test_connector_not_scheduled_even_with_stale_prewarm_settings(self):
        stale = {"acp_runtime": {"agents": {"hermes": {"enabled": True, "prewarm": True}}}}
        self.assertNotIn("hermes", agent_config.acp_runtime_config(stale)["agents"])
        self.assertNotIn("hermes", agent_gateway.all_agent_specs())
        self.assertIn("codex", agent_gateway.all_agent_specs())

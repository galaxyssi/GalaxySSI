import unittest
from unittest.mock import Mock, patch

from codex_limits import quota_snapshot, quota_windows
from codex_realtime_voice import Call, VoiceCalls, VoiceServer


class QuotaTests(unittest.TestCase):
    def test_bucket_view_wins_and_private_fields_never_escape(self):
        rows = quota_windows({
            "rateLimits": {"primary": {"usedPercent": 90}},
            "rateLimitsByLimitId": {
                "codex": {"primary": {"usedPercent": 0, "windowDurationMins": 300, "resetsAt": 1900000000},
                          "secondary": {"usedPercent": 100, "windowDurationMins": 10080},
                          "credits": {"balance": "secret"}},
                "codex_other": {"primary": {"usedPercent": 20.1}, "limitName": "secret"},
            },
            "rateLimitResetCredits": {"credits": [{"id": "secret"}]},
        })
        self.assertEqual([0, 100, 20.1], [row["used"] for row in rows])
        self.assertEqual([100, 0, 79.9], [row["remaining"] for row in rows])
        self.assertEqual([300, 10080, None], [row["minutes"] for row in rows])
        self.assertEqual([1900000000, None, None], [row["reset"] for row in rows])
        self.assertNotIn("secret", str(rows))

    def test_missing_and_malformed_usage_are_not_full_allowances(self):
        for invalid in (None, True, -1, "2", 101, float("nan")):
            self.assertEqual([], quota_windows({"rateLimits": {"primary": {"usedPercent": invalid}}}))
        row, = quota_windows({"rateLimits": {"secondary": {"usedPercent": 28, "resetsAt": 1900000000000}}})
        self.assertEqual(72, row["remaining"])
        self.assertIsNone(row["reset"])
        self.assertEqual("offline", quota_snapshot(None)["state"])
        server = Mock()
        server.read_rate_limits.side_effect = [TimeoutError(), RuntimeError("secret"), {}]
        for state in ("timeout", "unavailable", "empty"):
            self.assertEqual({"state": state}, quota_snapshot(server))

    def test_read_is_paramless_and_never_starts_a_thread(self):
        server = VoiceServer("codex", {}, Mock())
        server.is_ready = Mock(return_value=True)
        sent = []
        def write(message):
            sent.append(message)
            server._pending[message["id"]].put({"result": {"rateLimits": {"primary": {"usedPercent": 1}}}})
        server._write = write
        self.assertEqual("ok", quota_snapshot(server)["state"])
        msg, = sent
        self.assertEqual("account/rateLimits/read", msg["method"])
        self.assertNotIn("params", msg)

    def test_phone_requires_same_live_peer_and_suppresses_stale_replies(self):
        for change in ("none", "hangup", "revoke", "replacement"):
            with self.subTest(change=change), patch("codex_realtime_voice.threading.Thread") as worker:
                calls = VoiceCalls()
                call = Call("a" * 32, "peer")
                calls.calls["route"] = call
                server = call.limits_server = Mock()
                request = {"request_id": "b" * 32, "session_id": call.key}
                sent = []
                allowed = True
                calls.request_limits("route", "other", request, sent.append, lambda: allowed)
                calls.request_limits("route", "peer", dict(request, session_id="c"*32), sent.append, lambda: allowed)
                worker.assert_not_called()
                for _ in range(2):
                    calls.request_limits("route", "peer", request, sent.append, lambda: allowed)
                worker.assert_called_once()
                def during_lookup():
                    nonlocal allowed
                    if change == "revoke":
                        allowed = False
                    elif change == "hangup":
                        calls.stop()
                    elif change == "replacement":
                        calls.calls["route"] = Call("d" * 32, "peer")
                    return {"rateLimits": {"primary": {"usedPercent": 25}}}
                server.read_rate_limits.side_effect = during_lookup
                worker.call_args.kwargs["target"]()
                self.assertFalse(call.limits_busy)
                if change == "none":
                    self.assertEqual("b" * 32, sent[0]["request_id"])
                    self.assertEqual(75, sent[0]["snapshot"]["windows"][0]["remaining"])
                else:
                    self.assertEqual([], sent)

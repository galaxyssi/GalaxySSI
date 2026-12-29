import unittest
from unittest.mock import Mock, patch

from codex_limits import quota_snapshot, quota_windows, quota_question, format_quota
from codex_realtime_voice import Call, VoiceCalls, VoiceServer


class QuotaTests(unittest.TestCase):
    def test_cold_desktop_uses_private_profile_only_and_never_substitutes_after_timeout(self):
        from codex_limits import desktop_snapshot
        with patch("mqtt_bridge.codex_app_server", None), patch("remote_codex.remote") as remote:
            reader = remote.private_reader.open.return_value.__enter__.return_value
            reader.read_rate_limits.return_value = {"rateLimits": {"primary": {"usedPercent": 23}}}
            self.assertEqual(77, desktop_snapshot()["windows"][0]["remaining"])
            remote.reader.open.assert_not_called()
        with patch("mqtt_bridge.codex_app_server") as server, patch("remote_codex.remote") as remote:
            server.read_rate_limits.side_effect = TimeoutError()
            self.assertEqual({"state": "timeout"}, desktop_snapshot())
            remote.private_reader.open.assert_not_called()
            remote.reader.open.assert_not_called()

    def test_only_standalone_requests(self):
        for query in ("\u67e5\u4e00\u4e0b Codex \u7684\u4f7f\u7528\u989d\u5ea6", "Codex\u989d\u5ea6\u8fd8\u5269\u591a\u5c11\uff1f", "\u5e2e\u6211\u770b\u770b\u6211\u7684\u989d\u5ea6",
                      "Codex \u914d\u989d\u4ec0\u4e48\u65f6\u5019\u91cd\u7f6e", "show my Codex usage", "how much codex quota is left?",
                      "\u6211\u7684 Codex \u8fd8\u5269\u591a\u5c11\u989d\u5ea6", "Codex \u4f7f\u7528\u989d\u5ea6\u67e5\u8be2", "how much of my Codex quota is left?",
                      "/usage", "/limits", "/quota"):
            self.assertTrue(quota_question(query), query)
        for task in ("\u4fee\u6539 Codex \u989d\u5ea6\u67e5\u8be2", "\u67e5\u672c\u6b21\u8bed\u97f3\u7528\u91cf", "\u67e5 API \u4f59\u989d", "\u67e5\u4fe1\u7528\u5361\u989d\u5ea6",
                     "usage", "explain codex limits", "/usage" + "\nrm", "\u4fee\u590d\u989d\u5ea6\u67e5\u8be2",
                     "how much of my API quota is left?", "\u6211\u7684\u4fe1\u7528\u5361\u8fd8\u5269\u591a\u5c11\u989d\u5ea6", None):
            self.assertFalse(quota_question(task), task)

    def test_bilingual_result_includes_only_live_periods_and_time(self):
        server = Mock()
        server.read_rate_limits.return_value = {"rateLimits": {
            "primary": {"usedPercent": 19, "windowDurationMins": 10080, "resetsAt": 2100000000},
            "secondary": {"usedPercent": 76, "windowDurationMins": 300, "resetsAt": 1},
            "credits": {"balance": "secret"}}}
        snapshot = quota_snapshot(server)
        for zh, terms in ((True, ("7 \u5929", "\u5269\u4f59 81%", "\u5df2\u7528 19%", "\u67e5\u8be2\u65f6\u95f4", "\u5468\u671f\u5df2\u8fc7")),
                          (False, ("7 d", "81% remaining", "19% used", "Checked", "expired"))):
            report = format_quota(snapshot, zh=zh)
            for term in terms:
                self.assertIn(term, report)
            self.assertNotIn("76%", report)
            self.assertNotIn("secret", report)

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

import queue
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import VoiceCalls, VoiceServer
from skydive_voice import Relay, TOOL, PHONE_TOOL


OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"


class SkydiveVoiceTests(unittest.TestCase):
    def server(self, **kwargs):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        server._write = Mock()
        server.negotiate(OFFER, "isolated", display=True, **kwargs)
        return server

    def test_app_surface_is_opt_in_not_a_desktop_task(self):
        for options in ({}, {"meeting": True, "skydive": True}, {"skydive": True, "composer": "dot"},
                        {"tasks": True, "controls": True}, {"skydive": True, "tasks": True}):
            server = self.server(**options)
            thread = server._request.call_args_list[0].args[1]
            tools = [t["name"] for t in thread.get("dynamicTools", [])]
            self.assertEqual(TOOL["name"] in tools, server.skydive)
            self.assertEqual(bool(server.skydive), options == {"skydive": True, "tasks": True})
            if server.skydive:
                self.assertFalse(server.tasks_enabled)
                self.assertEqual("disabled", thread["config"]["web_search"])
                self.assertNotIn("galaxyssi_show_text", tools)
                self.assertIn(TOOL["name"], server._request.call_args.args[1]["prompt"])
                self.assertIn(TOOL["name"], thread["developerInstructions"])

    def test_thread_binding(self):
        server = self.server(skydive=True)
        for thread in ("other", "voice"):
            server._handle_event({"id": 7, "method": "item/tool/call", "params": {
                "threadId": thread, "tool": TOOL["name"], "callId": "abc", "arguments": {"action": "observe"}}})
        event, params = server.signals.get_nowait()
        self.assertEqual((event, params["call_id"]), ("skydive", "abc"))
        self.assertTrue(server.signals.empty())

    def test_phone_tools_are_not_implicitly_granted_by_an_ordinary_call(self):
        for flags, enabled in (({}, False), ({"skydive_phone": True}, False),
                               ({"skydive": True}, False),
                               ({"skydive": True, "skydive_phone": True}, True),
                               ({"skydive": True, "skydive_phone": True, "meeting": True}, False),
                               ({"skydive": True, "skydive_phone": True, "composer": "dot"}, False)):
            server = self.server(**flags)
            thread = server._request.call_args_list[0].args[1]
            self.assertEqual(PHONE_TOOL in thread.get("dynamicTools", []), enabled)
            if enabled:
                self.assertIn("app:<name>", server._request.call_args.args[1]["prompt"])
                self.assertFalse(server.tasks_enabled)

    def test_global_choice_is_not_an_action_or_an_approval(self):
        server, emit = Mock(), Mock(return_value=True)
        args = {"action": "ask", "value": "Which report?", "options": ["First", "Second"]}
        request = {"request": 1, "args": args}
        Relay().submit(server, request, emit)
        relay = Relay(phone=True)
        for invalid in (["one"], ["one", 2], ["same", "same "], [], "all", ["", "two"]):
            relay.submit(server, {"request": 2, "args": dict(args, options=invalid)}, emit)
        relay.submit(server, {"request": 3, "args": dict(args, action="click")}, emit)
        emit.assert_not_called()
        relay.submit(server, request, emit)
        relay.receive({"request_id": emit.call_args.kwargs["request_id"],
                       "result": {"ok": False, "error": "cancelled"}})
        relay.advance(server)
        self.assertFalse(server._write_server_response.call_args.args[1]["success"])
        relay.submit(server, request, emit)
        emit.assert_called_once()

    def test_global_device_and_navigation_round_trip(self):
        relay, server, emit = Relay(phone=True), Mock(), Mock(return_value=True)
        for i, args in enumerate(({"action": "device", "target": "battery"},
                                  {"action": "device", "target": "contacts", "value": "Fixture"},
                                  {"action": "device", "target": "sms", "value": "test-sender"},
                                  {"action": "navigate", "target": "app:Fixture", "revision": "2"},
                                  {"action": "long_click", "target": "p0", "revision": "3"})):
            relay.submit(server, {"request": i, "args": args}, emit)
            self.assertEqual(emit.call_args.kwargs["command"], args)
            relay.receive({"request_id": emit.call_args.kwargs["request_id"], "result": {"ok": True}})
            relay.advance(server)
            self.assertTrue(server._write_server_response.call_args.args[1]["success"])
        self.assertEqual(5, emit.call_count)

    def test_negotiation_confirms_global_capability_on_the_wire(self):
        events = queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        server.signals.put(("sdp", {"sdp": "answer"}))
        calls.receive("phone", "binding", {"op": "start", "session_id": "2"*32, "sdp": OFFER,
                      "display_text": True, "skydive_v1": True, "skydive_phone_v1": True},
                      lambda msg: events.put(msg) or True, lambda: True)
        result = events.get(timeout=3)
        self.assertTrue(result["skydive_phone_v1"])
        self.assertTrue(server.negotiate.call_args.kwargs["skydive_phone"])
        self.assertTrue(result["skydive_v1"])
        calls.receive("phone", "binding", {"op": "stop", "session_id": "2"*32}, lambda msg: True, lambda: True)

    def test_phone_result_must_match_call_request_and_pairing(self):
        events, replies = queue.Queue(), queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        server._write_server_response.side_effect = lambda req, data: replies.put((req, data))
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        server.signals.put(("sdp", {"sdp": "answer"}))

        def deliver(data, binding="binding", key="1"*32):
            calls.receive("phone", binding, dict(data, session_id=key), lambda msg: events.put(msg) or True, lambda: True)

        deliver({"op": "start", "sdp": OFFER, "display_text": True, "skydive_v1": True})
        self.assertTrue(events.get(timeout=3)["skydive_v1"])
        server.signals.put(("skydive", {"request": 42, "args": {"action": "observe"}}))
        action = events.get(timeout=3)
        self.assertEqual("skydive", action["op"])
        result = {"op": "skydive_result", "request_id": action["request_id"], "result": {"ok": True, "page": "other"}}
        deliver(result, binding="not-mine")
        deliver(result, key="2"*32)
        deliver(dict(result, request_id="3"*32))
        deliver(dict(result, result={"ok": True, "page": "health"}))
        deliver(result)
        request, reply = replies.get(timeout=3)
        self.assertEqual(42, request)
        self.assertTrue(reply["success"])
        self.assertIn("health", reply["contentItems"][0]["text"])
        deliver({"op": "stop"})

    def test_retries_and_late_receipts_never_repeat_an_action(self):
        relay, server, emit = Relay(), Mock(), Mock(return_value=True)
        params = {"request": 1, "call_id": "one", "args": {"action": "click", "target": "v2", "revision": "2"}}
        with patch("skydive_voice.time.monotonic", return_value=0):
            relay.submit(server, params, emit)
        relay.submit(server, params, emit)
        token = emit.call_args.kwargs["request_id"]
        with patch("skydive_voice.time.monotonic", return_value=13):
            relay.receive({"request_id": token, "result": {"ok": True}})
            relay.advance(server)
        self.assertIn("timeout_unverified", str(server._write_server_response.call_args))
        self.assertIsNone(relay.pending)
        emit.assert_called_once()

    def test_stop_preempts_a_pending_action_without_accepting_its_late_answer(self):
        relay, server, emit = Relay(), Mock(), Mock(return_value=True)
        relay.submit(server, {"request": 1, "args": {"action": "observe"}}, emit)
        first = emit.call_args.kwargs["request_id"]
        relay.submit(server, {"request": 2, "args": {"action": "stop"}}, emit)
        self.assertEqual(2, emit.call_count)
        self.assertEqual("stop", emit.call_args.kwargs["command"]["action"])
        relay.receive({"request_id": first, "result": {"ok": True}})
        self.assertIsNone(relay.result)

    def test_visual_requires_both_targeted_observe_and_phone_consent(self):
        for targeted, consent in ((False, True), (True, False), (True, True)):
            relay, server, emit = Relay(), Mock(), Mock(return_value=True)
            args = {"action": "observe"}
            if targeted:
                args.update(target="v1", revision="2")
            relay.submit(server, {"request": 1, "args": args}, emit)
            relay.receive({"request_id": emit.call_args.kwargs["request_id"], "result": {
                "ok": True, "status": "shared_once" if consent else "observed", "jpeg": "/9j/QQ=="}})
            relay.advance(server)
            result = server._write_server_response.call_args.args[1]
            self.assertEqual(result["success"], targeted and consent)
            self.assertNotIn("/9j/", result["contentItems"][0]["text"])
            self.assertEqual(len(result["contentItems"]), 2 if targeted and consent else 1)

    def test_bad_actions_and_failed_publish_fail_closed(self):
        relay, server, emit = Relay(), Mock(), Mock(return_value=False)
        for i, args in enumerate(({}, {"action": "send"}, {"action": "input", "extra": "x"},
                                  {"action": "observe", "target": 1}, {"action": "observe"})):
            relay.submit(server, {"request": i, "args": args}, emit)
            self.assertFalse(server._write_server_response.call_args.args[1]["success"])
        self.assertIsNone(relay.pending)
        emit.assert_called_once()

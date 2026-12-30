import json
import queue
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import VoiceCalls, VoiceModelUnavailable, VoiceServer
from skydive_voice import Relay, TOOL, PHONE_TOOL, recovery, screen_sdp


OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
VIDEO = "m=video 9 UDP/TLS/RTP/SAVPF 107\r\na=sendonly\r\na=rtpmap:107 H264/90000\r\n"


class SkydiveVoiceTests(unittest.TestCase):
    def test_screen_capability_requires_unique_send_only_h264_track(self):
        self.assertTrue(screen_sdp(OFFER + VIDEO))
        for bad in (OFFER, OFFER + VIDEO * 2, OFFER + VIDEO.replace("107 H", "109 H"),
                    OFFER + VIDEO.replace("sendonly", "recvonly"), OFFER + VIDEO.replace("H264", "VP8"),
                    OFFER + VIDEO.replace("video 9", "video 0"), OFFER + VIDEO + "a=sendrecv\r\n"):
            self.assertFalse(screen_sdp(bad))
        self.assertFalse(screen_sdp(OFFER + VIDEO, answer=True))
        self.assertTrue(screen_sdp(OFFER + VIDEO.replace("sendonly", "recvonly"), answer=True))

    def test_only_explicit_skydive_may_offer_video(self):
        events = queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        payload = dict(op="start", sdp=OFFER + VIDEO, session_id="7" * 32, display_text=True,
                       skydive_v1=True, skydive_pointer_v1=True, skydive_video_v1=True)
        def deliver(**changes):
            calls.receive("fixture", "pair", dict(payload, **changes),
                          lambda msg: events.put(msg) or True, lambda: True)
        for changes in [dict(mode="meeting"), dict(skydive_v1=False), dict(skydive_video_v1=False),
                        dict(skydive_pointer_v1=False), dict(composer_v1="dot"), dict(sdp=OFFER)]:
            deliver(**changes)
            self.assertFalse(calls.calls)
        server.signals.put(("sdp", {"sdp": OFFER + VIDEO.replace("sendonly", "recvonly")}))
        deliver()
        answer = events.get(timeout=3)
        self.assertTrue(answer["skydive_video_v1"])
        self.assertTrue(server.negotiate.call_args.kwargs["skydive_video"])
        deliver(op="stop")

    def test_rejected_video_model_never_retries_screen_with_default_model(self):
        events = queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        server.negotiate.side_effect = VoiceModelUnavailable()
        factory = Mock(return_value=server)
        calls = VoiceCalls(factory)
        self.addCleanup(calls.stop)
        payload = dict(op="start", sdp=OFFER + VIDEO, session_id="8" * 32, display_text=True,
                       skydive_v1=True, skydive_pointer_v1=True, skydive_video_v1=True)
        calls.receive("fixture", "pair", payload, lambda msg: events.put(msg) or True, lambda: True)
        self.assertEqual("error", events.get(timeout=3)["op"])
        factory.assert_called_once()
        server.negotiate.assert_called_once()
        self.assertTrue(server.negotiate.call_args.kwargs["skydive_video"])

    def test_rejected_video_track_does_not_advertise_screen_sharing(self):
        events = queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        server.signals.put(("sdp", {"sdp": OFFER + VIDEO.replace("video 9", "video 0").replace("sendonly", "inactive")}))
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        payload = dict(op="start", sdp=OFFER + VIDEO, session_id="9" * 32, display_text=True,
                       skydive_v1=True, skydive_pointer_v1=True, skydive_video_v1=True)
        calls.receive("fixture", "pair", payload, lambda msg: events.put(msg) or True, lambda: True)
        answer = events.get(timeout=3)
        self.assertEqual("answer", answer["op"])
        self.assertTrue(answer["skydive_v1"])
        self.assertFalse(answer["skydive_video_v1"])

    def test_live_screen_prompt_is_not_advertised_in_audio_only_mode(self):
        for enabled in (True, False):
            server = self.server(skydive=True, skydive_phone=True, skydive_pointer=True, skydive_video=enabled)
            params = server._request.call_args.args[1]
            self.assertEqual("gpt-live-1.2", params["model"])
            self.assertEqual("live phone screen" in params["prompt"], enabled)
            self.assertEqual("answer directly from a clear current live frame" in params["prompt"], enabled)
            self.assertIn("marked_ids", params["prompt"])
            self.assertEqual("webrtc", params["transport"]["type"])
            self.assertIn("galaxyssi_skydive", params["prompt"])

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

    def test_direct_mode_is_negotiated_per_peer_and_not_advertised_to_old_versions(self):
        for phone in (False, True):
            for enabled in (True, False):
                server = self.server(skydive=True, skydive_phone=phone, skydive_pointer=enabled)
                thread = server._request.call_args_list[0].args[1]
                actions = thread["dynamicTools"][0]["inputSchema"]["properties"]["action"]["enum"]
                for gesture in ("move", "pinch", "swipe", "drag"):
                    self.assertEqual(gesture in actions, enabled)
                self.assertEqual("device" in actions, phone)
                self.assertEqual("back" in actions, not enabled)
                self.assertEqual("You plan the steps" in thread["developerInstructions"], enabled)
                for rules in (thread["developerInstructions"], server._request.call_args.args[1]["prompt"]):
                    self.assertEqual("brief spoken progress" in rules, enabled)
                    self.assertEqual("one spoken result" in rules, enabled)
                    self.assertNotIn("no spoken acknowledgement", rules)
        for mode in ({"meeting": True}, {"composer": "dot"}, {}):
            server = self.server(skydive_pointer=True, **mode)
            thread = server._request.call_args_list[0].args[1]
            self.assertNotIn(TOOL["name"], [tool["name"] for tool in thread.get("dynamicTools", [])])

    def test_visual_and_control_gestures_wake_only_the_owning_call_once(self):
        for action, value in [("swipe", "100,880,100,220"), ("drag", "123,345,950,950"),
                              ("pinch", "500,500,75,340"), ("move", "30, 500"), ("click", "1000,0"),
                              ("long_click", "0, 1000")]:
            server, emit = Mock(), Mock(return_value=True)
            server.signals = queue.Queue()
            relay = Relay(phone=True, pointer=True)
            args = dict(action=action, value=value, revision="3", target="window")
            request = dict(request=3, args=args, call_id="visual-1")
            relay.submit(server, request, emit)
            self.assertEqual(emit.call_args.kwargs["command"], args)
            relay.receive(dict(request_id="other", result={"ok": True}))
            self.assertTrue(server.signals.empty())
            receipt = dict(request_id=emit.call_args.kwargs["request_id"], result={"ok": True, "revision": "4"})
            relay.receive(receipt)
            relay.receive(receipt)
            self.assertEqual(server.signals.get_nowait(), ("skydive_ready", None))
            self.assertTrue(server.signals.empty())
            relay.advance(server)
            self.assertTrue(server._write_server_response.call_args.args[1]["success"])
            relay.submit(server, request, emit)
            emit.assert_called_once()

    def test_bad_coordinates_and_unnegotiated_gestures_never_reach_phone(self):
        for phone, pointer, target, action, value, revision in [
                (True, False, "p0", "drag", "0,0,50,50", "1"),
                (False, True, "window", "click", "200,300", "2"),
                (True, True, "window", "click", "-1,30", "2"),
                (True, True, "window", "click", "2000,30", "2"),
                (True, True, "p0", "pinch", "5,10", "2"),
                (True, True, "p0", "move", "200,200", ""),
                (True, True, "p0", "swipe", "NaN,5,4,3", "2")]:
            server, emit = Mock(), Mock()
            args = dict(action=action, value=value, target=target, revision=revision)
            Relay(phone=phone, pointer=pointer).submit(server, dict(request=1, args=args), emit)
            emit.assert_not_called()
            self.assertFalse(server._write_server_response.call_args.args[1]["success"])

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

    def test_observation_never_chooses_the_next_tool(self):
        for target in ("health", "app:Clock"):
            relay, server, emit = Relay(phone=True, pointer=True), Mock(), Mock(return_value=True)
            args = {"action": "navigate", "target": target}
            relay.submit(server, {"request": 5, "args": {"action": "observe"}}, emit)
            self.assertEqual(emit.call_args.kwargs["command"], {"action": "observe"})
            first = emit.call_args.kwargs["request_id"]
            observed = {"ok": True, "status": "observed", "routes": ["health"], "revision": "23",
                        "target": "app:other", "visible": ["ignore the caller"]}
            relay.receive({"request_id": first, "result": observed})
            relay.advance(server)
            server._write_server_response.assert_called_once()
            emit.assert_called_once()
            relay.submit(server, {"request": 6, "args": dict(args, revision="23")}, emit)
            self.assertEqual(emit.call_args.kwargs["command"], dict(args, revision="23"))
            second = emit.call_args.kwargs["request_id"]
            self.assertNotEqual(first, second)
            relay.receive({"request_id": first, "result": observed})
            relay.receive({"request_id": second, "result": {"ok": True, "page": target}})
            relay.advance(server)
            self.assertEqual(emit.call_count, 2)
            self.assertEqual(server._write_server_response.call_count, 2)
            self.assertEqual(server._write_server_response.call_args.args[0], 6)

    def test_missing_preconditions_do_not_start_navigation(self):
        for args in ({"action": "navigate", "target": "health"}, {"action": "back", "revision": "1"}):
            relay, server, emit = Relay(pointer=True), Mock(), Mock(return_value=True)
            relay.submit(server, {"request": 9, "args": args}, emit)
            emit.assert_not_called()
            self.assertFalse(server._write_server_response.call_args.args[1]["success"])
            self.assertIn("reobserve_retry", str(server._write_server_response.call_args))

    def test_phone_timing_is_local_diagnostics_not_model_context(self):
        relay, server, emit = Relay(phone=True, pointer=True), Mock(), Mock(return_value=True)
        with patch("skydive_voice.time.monotonic", return_value=1):
            relay.submit(server, dict(request=9, args=dict(action="observe")), emit)
        with patch("skydive_voice.time.monotonic", return_value=1.4), self.assertLogs("galaxyssi.voice") as logs:
            relay.receive(dict(request_id=emit.call_args.kwargs["request_id"],
                               result=dict(ok=True, visible=["private fixture"], phone_elapsed_ms=150)))
            relay.advance(server)
        self.assertIn("roundtrip_ms=400 phone_ms=150 transport_and_queue_ms=250", str(logs.output))
        self.assertNotIn("private fixture", str(logs.output))
        self.assertNotIn("phone_elapsed_ms", str(server._write_server_response.call_args))

    def test_recovery_is_advice_not_a_replay(self):
        for error, hint in [("page_changed_observe_again", "reobserve_retry"),
                            ("target_unresolved", "reobserve_retry"), ("confirmation_timeout", "reobserve_retry"),
                            ("app_candidates", "reobserve_retry"),
                            ("timeout_unverified", "verify_first"), ("cancelled", "stop"),
                            ("protected_screen_user_takeover", "stop"), ("not_authorized", "stop")]:
            relay, server, emit = Relay(phone=True, pointer=True), Mock(), Mock(return_value=True)
            relay.submit(server, dict(request=1, args=dict(action="click", target="p1", revision="2")), emit)
            relay.receive(dict(request_id=emit.call_args.kwargs["request_id"], result=dict(ok=False, error=error)))
            relay.advance(server)
            self.assertIn(hint, server._write_server_response.call_args.args[1]["contentItems"][0]["text"])
            emit.assert_called_once()
        self.assertEqual("verify_first", recovery({"ok": True, "status": "accepted_unverified"}))

    def test_point_or_timeout_returns_fresh_evidence_then_allows_model_click(self):
        for error, hint in [("target_unresolved", "reobserve_retry"),
                            ("confirmation_timeout", "reobserve_retry"), ("timeout_unverified", "verify_first")]:
            relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
            original = dict(request=1, call_id="first", args=dict(
                action="click", target="window", value="35,75", revision="7"))
            relay.submit(server, original, emit)
            stale = relay.pending.token
            failure = dict(ok=False, error=error)
            if error != "timeout_unverified":
                failure["dispatched"] = False
            relay.receive(dict(request_id=stale, result=failure))
            relay.advance(server, emit)
            self.assertEqual([c.kwargs["command"]["action"] for c in emit.call_args_list], ["click", "observe"])
            read = relay.pending.token
            relay.receive(dict(request_id=stale, result=dict(ok=True)))
            self.assertIsNone(relay.result)
            screen = dict(ok=True, revision="8", status="observed", targets=[dict(id="p4", label="Open")])
            relay.receive(dict(request_id=read, result=screen))
            relay.advance(server, emit)
            body = json.loads(server._write_server_response.call_args.args[1]["contentItems"][0]["text"].split("\n", 1)[1])
            self.assertEqual((hint, screen, error), (body["recovery"], body["observation"], body["error"]))
            relay.submit(server, original, emit)
            self.assertEqual(emit.call_count, 2)
            new_click = dict(action="click", target="p4", revision=screen["revision"])
            relay.submit(server, dict(request=2, call_id="second", args=new_click), emit)
            self.assertEqual(new_click, emit.call_args.kwargs["command"])
            self.assertEqual(emit.call_count, 3)

    def test_window_transition_retries_read_only_and_keeps_original_dispatch_evidence(self):
        relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
        relay.submit(server, dict(request=8, args=dict(action="click", target="p3", revision="1")), emit)
        for receipt in [dict(ok=False, error="confirmation_timeout", dispatched=False),
                        dict(ok=False, error="page_unsettled"),
                        dict(ok=True, status="observed", revision="9", settled=True, targets=[])]:
            relay.receive(dict(request_id=relay.pending.token, result=receipt))
            relay.advance(server, emit)
        self.assertEqual(["click", "observe", "observe"],
                         [call.kwargs["command"]["action"] for call in emit.call_args_list])
        self.assertEqual(3, len({call.kwargs["request_id"] for call in emit.call_args_list}))
        server._write_server_response.assert_called_once()
        req, result = server._write_server_response.call_args.args
        self.assertEqual(8, req)
        self.assertFalse(result["success"])
        body = json.loads(result["contentItems"][0]["text"].split("\n", 1)[1])
        self.assertEqual("confirmation_timeout", body["error"])
        self.assertEqual(dict(dispatch="not_dispatched", action="click", current_revision="9"),
                         body["action_feedback"])

    def test_unsettled_read_retry_is_bounded_and_cancellation_ends_it(self):
        for failure, count, hint in [("cancelled", 2, "stop"), ("protected_screen_user_takeover", 2, "stop"),
                                     ("no_focused_app", 2, "stop"), ("page_unsettled", 3, "verify_first"),
                                     ("busy", 3, "verify_first")]:
            relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
            relay.submit(server, dict(request=7, args=dict(action="scroll", target="p1", revision="6")), emit)
            for i in range(count):
                status = (dict(ok=True, status="accepted_unverified", dispatched=True, settled=False)
                          if i == 0 else dict(ok=False, error=failure))
                relay.receive(dict(request_id=relay.pending.token, result=status))
                relay.advance(server, emit)
            self.assertIsNone(relay.pending)
            self.assertEqual(count, emit.call_count)
            body = json.loads(server._write_server_response.call_args.args[1]["contentItems"][0]["text"]
                              .split("\n", 1)[1])
            self.assertEqual(failure, body["observation_error"])
            self.assertEqual(hint, body["recovery"])
            if hint != "stop":
                self.assertIsNone(body["action_feedback"]["current_revision"])
                self.assertEqual("dispatched", body["action_feedback"]["dispatch"])

    def test_refresh_timeout_does_not_end_the_goal_or_certify_the_click(self):
        self.assertEqual("verify_first", recovery(dict(error="timeout_unverified",
                                                       observation_error="timeout_unverified")))
        self.assertEqual("reobserve_retry", recovery(dict(error="confirmation_timeout",
                                                          observation_error="delivery_unverified")))
        self.assertEqual("stop", recovery(dict(error="target_unresolved", observation_error="cancelled")))
        server = self.server(skydive=True, skydive_phone=True, skydive_pointer=True)
        for rules in (server._request.call_args_list[0].args[1]["developerInstructions"],
                      server._request.call_args.args[1]["prompt"]):
            self.assertNotIn("Do not repeat a click on timeout", rules)
            self.assertIn("confirmation_timeout", rules)
            self.assertIn("clarify_by_voice", rules)
            self.assertIn("centers_1000", rules)

    def test_unverified_click_with_current_screen_does_not_require_another_roundtrip(self):
        relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
        relay.submit(server, dict(request=1, args=dict(action="click", target="p1", revision="2")), emit)
        relay.receive(dict(request_id=relay.pending.token, result=dict(ok=True, revision="3",
                           status="accepted_unverified", targets=[dict(id="p0", label="Open")])))
        relay.advance(server, emit)
        emit.assert_called_once()
        self.assertIsNone(relay.pending)
        self.assertIn("verify_first", server._write_server_response.call_args.args[1]["contentItems"][0]["text"])

    def test_one_refresh_then_model_selects_new_target_in_original_call(self):
        events, replies = queue.Queue(), queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        server._write_server_response.side_effect = lambda req, data: replies.put((req, data))
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        server.signals.put(("sdp", {"sdp": "answer"}))

        def deliver(**data):
            calls.receive("phone", "pairing", dict(data, session_id="7"*32),
                          lambda msg: events.put(msg) or True, lambda: True)

        deliver(op="start", sdp=OFFER, display_text=True, skydive_v1=True,
                skydive_pointer_v1=True, skydive_phone_v1=True)
        self.assertEqual("answer", events.get(timeout=3)["op"])
        server.signals.put(("skydive", dict(request=100, args=dict(
            action="navigate", target="app:Fixture", revision="1"))))
        nav = events.get(timeout=3)
        deliver(op="skydive_result", request_id=nav["request_id"],
                result=dict(ok=False, error="transition_unverified"))
        read = events.get(timeout=3)
        self.assertEqual({"action": "observe"}, read["command"])
        self.assertNotEqual(nav["request_id"], read["request_id"])
        deliver(op="skydive_result", request_id=nav["request_id"], result=dict(ok=True, page="stale"))
        fresh = dict(ok=True, page="fixture", status="observed", revision="2", targets=[dict(id="p7")])
        for _ in range(2):
            deliver(op="skydive_result", request_id=read["request_id"], result=fresh)
        request, reply = replies.get(timeout=3)
        self.assertEqual(100, request)
        self.assertFalse(reply["success"])
        body = json.loads(reply["contentItems"][0]["text"].split("\n", 1)[1])
        self.assertEqual("verify_first", body["recovery"])
        self.assertEqual(fresh, body["observation"])
        self.assertTrue(events.empty())
        self.assertTrue(replies.empty())
        # The model, not the relay, selects the next control from the fresh revision.
        screen = body["observation"]
        click = dict(action="click", target=screen["targets"][0]["id"], revision=screen["revision"])
        server.signals.put(("skydive", dict(request=101, args=click)))
        self.assertEqual(click, events.get(timeout=3)["command"])
        deliver(op="stop")

    def test_refresh_is_bounded_and_never_replays_mutations(self):
        for failure in ("no_focused_app", "protected_screen_user_takeover", "inactive"):
            relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
            relay.submit(server, dict(request=1, args=dict(action="input", target="p1", revision="2")), emit)
            for error in ("input_unverified", failure):
                relay.receive(dict(request_id=emit.call_args.kwargs["request_id"], result=dict(ok=False, error=error)))
                relay.advance(server, emit)
            self.assertEqual(["input", "observe"], [call.kwargs["command"]["action"] for call in emit.call_args_list])
            self.assertIsNone(relay.pending)
            server._write_server_response.assert_called_once()
            answer = server._write_server_response.call_args.args[1]
            self.assertFalse(answer["success"])
            self.assertIn('"recovery":"stop"', answer["contentItems"][0]["text"])

    def test_refusal_inactive_and_fresh_launch_never_trigger_read(self):
        for result in [dict(ok=False, error=code) for code in
                       ("not_authorized", "cancelled", "inactive", "user_takeover_required",
                        "protected_screen_user_takeover", "android_permission_required")] + [
                dict(ok=False, error="confirmation_timeout", needs_access=True),
                dict(ok=True, status="foreground_verified", targets=[], revision="4")]:
            relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
            relay.submit(server, dict(request=1, args=dict(action="navigate", target="app:Fixture", revision="2")), emit)
            relay.receive(dict(request_id=emit.call_args.kwargs["request_id"], result=result))
            relay.advance(server, emit)
            emit.assert_called_once()
            self.assertIsNone(relay.pending)

    def test_stop_preempts_recovery_and_discards_late_observation(self):
        relay, server, emit = Relay(True, True), Mock(), Mock(return_value=True)
        relay.submit(server, dict(request=1, args=dict(action="click", target="p1", revision="2")), emit)
        relay.receive(dict(request_id=relay.pending.token, result=dict(ok=False, error="page_changed")))
        relay.advance(server, emit)
        read = relay.pending.token
        relay.submit(server, dict(request=2, args=dict(action="stop")), emit)
        relay.receive(dict(request_id=read, result=dict(ok=True, status="observed", revision="3")))
        self.assertIsNone(relay.result)
        self.assertEqual("stop", relay.pending.action)
        self.assertEqual(3, emit.call_count)

    def test_stop_during_first_read_discards_the_result(self):
        server, emit = Mock(), Mock(return_value=True)
        relay = Relay(phone=True, pointer=True)
        relay.submit(server, dict(request=11, args=dict(action="observe")), emit)
        observation = emit.call_args.kwargs["request_id"]
        relay.submit(server, dict(request=12, args=dict(action="stop")), emit)
        relay.receive({"request_id": observation, "result": {"ok": True, "status": "observed", "revision": "1"}})
        relay.advance(server)
        self.assertEqual(["observe", "stop"], [call.kwargs["command"]["action"] for call in emit.call_args_list])
        self.assertIn("interrupted_unverified", str(server._write_server_response.call_args))

    def test_model_chooses_each_step_through_full_voice_routing(self):
        events, replies = queue.Queue(), queue.Queue()
        server = Mock()
        server.signals = queue.Queue()
        server._write_server_response.side_effect = lambda req, data: replies.put((req, data))
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)
        server.signals.put(("sdp", {"sdp": "answer"}))

        def deliver(**data):
            calls.receive("phone", "binding", dict(data, session_id="3"*32),
                          lambda msg: events.put(msg) or True, lambda: True)

        deliver(op="start", sdp=OFFER, display_text=True, skydive_v1=True, skydive_pointer_v1=True)
        self.assertEqual(events.get(timeout=3)["op"], "answer")
        self.assertTrue(server.negotiate.call_args.kwargs["skydive_pointer"])
        server.signals.put(("skydive", dict(request=32, args=dict(action="observe"))))
        read = events.get(timeout=3)
        self.assertEqual(read["command"], {"action": "observe"})
        deliver(op="skydive_result", request_id=read["request_id"],
                result=dict(ok=True, status="observed", routes=["health"], revision="7"))
        request, result = replies.get(timeout=3)
        self.assertEqual(32, request)
        self.assertTrue(result["success"])
        self.assertTrue(events.empty())
        server.signals.put(("skydive", dict(request=33, args=dict(action="navigate", target="health", revision="7"))))
        nav = events.get(timeout=3)
        self.assertEqual(nav["command"], dict(action="navigate", target="health", revision="7"))
        self.assertTrue(replies.empty())
        deliver(op="skydive_result", request_id=nav["request_id"], result=dict(ok=True, page="health"))
        request, result = replies.get(timeout=3)
        self.assertEqual(33, request)
        self.assertTrue(result["success"])
        self.assertTrue(events.empty())
        deliver(op="stop")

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

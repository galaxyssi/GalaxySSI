import queue
import threading
import time
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import VoiceCalls, VoiceServer


OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"


class VoiceTests(unittest.TestCase):
    def setUp(self):
        self.server = Mock()
        self.server.signals = queue.Queue()
        self.done = threading.Event()
        self.server.finish.side_effect = self.done.set
        self.factory = Mock(return_value=self.server)
        self.calls = VoiceCalls(self.factory)
        self.addCleanup(self.calls.stop)
        self.events = queue.Queue()
        self.authorized = True

    def send(self, op="start", binding="binding", key="1"*32, offer=OFFER):
        self.calls.receive("phone", binding, {"op": op, "session_id": key, "sdp": offer},
                           lambda msg: self.events.put(msg) or True, lambda: self.authorized)

    def test_native_session_is_ephemeral_and_rejects_unrelated_notifications(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
        server.negotiate(OFFER, "isolated")
        thread, start = server._request.call_args_list
        self.assertEqual(thread.args[0], "thread/start")
        self.assertTrue(thread.args[1]["ephemeral"])
        self.assertEqual(thread.args[1]["sandbox"], "read-only")
        self.assertFalse(thread.args[1]["config"]["features.shell_tool"])
        self.assertEqual(thread.args[1]["config"]["web_search"], "live")
        self.assertEqual(thread.args[1]["config"]["mcp_servers"], {})
        self.assertFalse(thread.args[1]["config"]["features.browser_use"])
        self.assertEqual(thread.args[1]["environments"], [])
        self.assertIn("live web search", thread.args[1]["developerInstructions"])
        self.assertFalse(start.args[1]["clientManagedHandoffs"])
        self.assertIn("delegate", start.args[1]["prompt"])
        self.assertEqual(start.args[0], "thread/realtime/start")
        self.assertEqual(start.args[1]["transport"], {"type":"webrtc", "sdp":OFFER})
        self.assertEqual(start.args[1]["version"], "v3")
        self.assertEqual(start.args[1]["outputModality"], "audio")
        self.assertFalse(start.args[1]["includeStartupContext"])
        for thread_id in ["other", "voice"]:
            server._handle_event({"method":"thread/realtime/sdp","params":{"threadId":thread_id, "sdp":"ok"}})
        self.assertEqual(server.signals.get_nowait()[1]["threadId"], "voice")
        self.assertTrue(server.signals.empty())

    def test_meeting_turns_off_automatic_handoffs_and_confirms_mode(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "meeting"}})
        server.negotiate(OFFER, "temporary", meeting=True, display=True)
        thread = server._request.call_args_list[0].args[1]
        self.assertNotIn("dynamicTools", thread)
        self.assertEqual(thread["config"]["web_search"], "disabled")
        self.assertNotIn("live web search", thread["developerInstructions"])
        options = server._request.call_args.args[1]
        self.assertTrue(options["clientManagedHandoffs"])
        self.assertFalse(options["delegationAckFiller"])
        self.server.signals.put(("sdp", {"sdp": "meeting-answer"}))
        self.calls.receive("phone", "binding", {"op": "start", "mode": "meeting",
                           "session_id": "5"*32, "sdp": OFFER},
                           lambda msg: self.events.put(msg) or True, lambda: True)
        self.assertEqual(self.events.get(timeout=3)["mode"], "meeting")
        self.assertTrue(self.server.negotiate.call_args.kwargs["meeting"])

    def test_only_bound_owner_can_end_and_no_duplicate_or_late_restart(self):
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        self.send()
        self.assertEqual(self.events.get(timeout=3)["sdp"], "answer")
        self.send()
        self.send("stop", binding="other")
        self.send("stop", key="2"*32)
        self.assertIn("phone", self.calls.calls)
        self.send("stop")
        self.assertTrue(self.done.wait(3))
        self.send()
        self.factory.assert_called_once()

    def test_only_explicit_display_tool_on_voice_thread_can_submit_written_text(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        server._write = Mock()
        server.negotiate(OFFER, "isolated", display=True)
        thread = server._request.call_args_list[0].args[1]
        self.assertEqual(["galaxyssi_show_text"], [t["name"] for t in thread["dynamicTools"]])
        self.assertEqual("read-only", thread["sandbox"])
        params = {"threadId": "voice", "tool": "galaxyssi_show_text", "arguments": {"text": "1. First\n2. Next"}}
        for patch in ({"threadId": "other"}, {"tool": "shell"}, {"arguments": {"text": "x" * 6001}}):
            server._handle_event({"id": 1, "method": "item/tool/call", "params": {**params, **patch}})
            self.assertTrue(server.signals.empty())
        server._handle_event({"id": 2, "method": "item/tool/call", "params": params})
        self.assertEqual(("display", {"text": "1. First\n2. Next", "request": 2}), server.signals.get_nowait())

    def test_display_requires_confirmation_from_current_phone_and_call(self):
        payload = {"op": "start", "session_id": "1"*32, "display_text": True, "sdp": OFFER}
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        self.calls.receive("phone", "binding", payload, lambda msg: self.events.put(msg) or True, lambda: True)
        self.assertEqual("answer", self.events.get(timeout=3)["op"])
        self.server.signals.put(("display", {"text": "1. First\n2. Next", "request": 7}))
        display = self.events.get(timeout=3)
        self.assertEqual("1. First\n2. Next", display["text"])
        receipt = dict(display, op="displayed")
        for binding, session in [("other", "1"*32), ("binding", "2"*32)]:
            self.calls.receive("phone", binding, dict(receipt, session_id=session), Mock(), lambda: True)
        self.assertTrue(self.calls.calls["phone"].receipts.empty())
        self.server.display_receipt.assert_not_called()
        ack = threading.Event()
        self.server.display_receipt.side_effect = lambda *_: ack.set()
        self.calls.receive("phone", "binding", receipt, Mock(), lambda: True)
        self.assertTrue(ack.wait(2))
        self.server.display_receipt.assert_called_once_with(7, True)
        self.send("stop")
        self.assertTrue(self.done.wait(2))

    def test_promoted_answer_needs_matching_thread_turn_and_visible_item_in_either_order(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        server.negotiate(OFFER, "isolated", display=True)
        for n in ("one", "two"):
            promote = {"method": "thread/realtime/item/completed", "params": {"threadId": "voice",
                "item": {"type": "bemItemPromoted", "presentation": {"type": "inlineMarkdown"},
                         "turn_id": n, "item_id": "message"}}}
            final = {"method": "item/completed", "params": {"threadId": "voice", "turnId": n,
                "item": {"type": "agentMessage", "id": "message", "phase": "final_answer", "text": n}}}
            first, second = (promote, final) if n == "one" else (final, promote)
            server._handle_event(first)
            for change in ({"threadId": "other"}, {"turnId": "other"},
                           {"item": {**final["params"]["item"], "phase": "commentary"}}):
                server._handle_event({**final, "params": {**final["params"], **change}})
            self.assertTrue(server.signals.empty())
            server._handle_event(second)
            server._handle_event(promote)
            self.assertEqual(("display", {"text": n}), server.signals.get_nowait())
            self.assertTrue(server.signals.empty())

    def test_no_video_or_stopped_call(self):
        self.send(offer=OFFER + "m=video 9\r\n")
        self.send("stop")
        self.send()
        self.factory.assert_not_called()

    def test_paired_dispatch_delivers_only_transient_answer_and_rejects_stale_start(self):
        import mqtt_bridge as bridge
        from link_protocol import make_envelope, new_link_secret
        peer = {"client_route_id": "phone", "link_secret": new_link_secret(),
                "identity_fingerprint": "a"*64, "local_identity_fingerprint": "b"*64}
        payload = {"type": "codex_voice", "session_id": "4"*32, "op": "start", "sdp": OFFER}
        envelope = make_envelope(payload, source_id="phone", target_id="desktop")
        wire = {"_client_route_id":"phone"}
        def dispatch():
            bridge._dispatch_application_payload(None, peer, wire, envelope, payload, [])
        with patch.object(bridge, "codex_voice_calls", self.calls), \
             patch.object(bridge, "get_client", return_value=peer), \
             patch.object(bridge, "_publish_phone_payload", return_value=True) as publish:
            envelope["sent_at"] -= 120_000
            dispatch()
            self.factory.assert_not_called()
            envelope["sent_at"] = int(time.time()*1000)
            self.server.signals.put(("sdp", {"sdp":"answer"}))
            self.server.signals.put(("closed", {}))
            dispatch()
            self.assertTrue(self.done.wait(3))
            self.assertEqual(publish.call_count, 2)
            answer = publish.call_args_list[0]
            self.assertEqual(answer.args[2], {"type":"codex_voice_event", "session_id":"4"*32,
                                              "op":"answer", "sdp":"answer"})
            self.assertEqual(answer.kwargs, {"durable":False})

    def test_revocation_ends_call_without_exposing_late_answer(self):
        self.server.signals.put(("sdp", {"sdp":"answer"}))
        self.send()
        self.assertEqual(self.events.get(timeout=3)["op"], "answer")
        self.authorized = False
        self.server.signals.put(("error", {"message":"sensitive"}))
        self.assertTrue(self.done.wait(3))
        self.assertTrue(self.events.empty())

    def test_errors_do_not_echo_secrets(self):
        self.server.negotiate.side_effect = RuntimeError("401 sensitive details")
        self.send()
        self.assertEqual(self.events.get(timeout=3), {"type":"codex_voice_event",
            "session_id":"1"*32, "op":"error", "reason":"login"})
        self.assertTrue(self.done.wait(3))

    def test_expired_lease_ends_call(self):
        self.server.signals.put(("sdp", {"sdp":"answer"}))
        self.send()
        self.events.get(timeout=3)
        self.calls.calls["phone"].expires = 0
        self.assertTrue(self.done.wait(3))
        self.assertEqual(self.events.get(timeout=1)["op"], "closed")

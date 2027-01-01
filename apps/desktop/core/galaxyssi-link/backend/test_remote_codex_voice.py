import queue
import threading
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import VoiceCalls, VoiceServer
from remote_codex_voice import ComposerRelay, RESULT, SEND


OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"


class ComposerVoiceTests(unittest.TestCase):
    def test_limits_are_read_only_and_never_negotiated_for_meetings(self):
        from codex_limits import LIMITS_TOOL
        for options in ({"composer": "dot"}, {"composer": "new"}, {"composer": "thread"},
                        {"tasks": True, "display": True, "controls": True, "usage": True},
                        {}, {"meeting": True}):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
            server._write = Mock()
            server.negotiate(OFFER, "temp", quota=True, **options)
            thread, start = [c.args[1] for c in server._request.call_args_list]
            tools = thread.get("dynamicTools", [])
            enabled = not options.get("meeting")
            self.assertEqual(enabled, LIMITS_TOOL in tools)
            self.assertEqual(enabled, LIMITS_TOOL["name"] in start["prompt"])
            if options.get("usage"):
                self.assertIn("voice_usage", str(tools))
                self.assertNotIn("codex_usage", str(tools))
            for target, args in (("different", {}), ("voice", {"account": "other"}), ("voice", {})):
                server._handle_event({"method": "item/tool/call", "id": "read",
                    "params": {"threadId": target, "tool": LIMITS_TOOL["name"], "arguments": args}})
            if enabled:
                self.assertEqual(("limits", {"request": "read"}), server.signals.get_nowait())
            self.assertTrue(server.signals.empty())

    def test_limits_return_to_original_voice_tool_not_the_composer(self):
        for kind, private, native in (("dot", False, True), ("thread", False, True),
                                      ("thread", True, False), ("new", False, False), (None, False, False)):
            with self.subTest(kind=kind, private=private), patch("codex_limits.read_snapshot") as reader:
                events, replies = queue.Queue(), queue.Queue()
                server = Mock(signals=queue.Queue())
                server.negotiate.return_value = 0
                server.quota_receipt.side_effect = lambda *args: replies.put(args)
                server.read_rate_limits.return_value = {"rateLimits": {"primary": {"usedPercent": 11}}}
                reader.return_value = {"state": "empty"}
                calls = VoiceCalls(lambda: server)
                self.addCleanup(calls.stop)
                payload = dict(op="start", session_id="3"*32, sdp=OFFER, composer_v1=kind, private_chat=private)
                calls.receive("route", "device", payload, lambda msg: events.put(msg) or True,
                              lambda: True, quota_authorized=lambda: True)
                server.signals.put(("sdp", {"sdp": "answer"}))
                self.assertEqual("answer", events.get(timeout=4)["op"])
                self.assertTrue(server.negotiate.call_args.kwargs["quota"])
                server.signals.put(("limits", {"request": "rpc"}))
                request, result = replies.get(timeout=4)
                self.assertEqual("rpc", request)
                self.assertEqual("empty" if native else "ok", result["state"])
                self.assertEqual(native, reader.called)
                self.assertEqual(not native, server.read_rate_limits.called)
                with calls.lock:
                    calls.calls["route"].limits_next = float("inf")
                server.signals.put(("limits", {"request": "again"}))
                self.assertEqual(("again", {"state": "busy"}), replies.get(timeout=4))
                self.assertTrue(events.empty())
                calls.stop()

    def test_voice_peer_has_audio_and_cannot_use_generic_task_or_project_tools(self):
        for kind in ("thread", "dot", "new"):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
            server._write = Mock()
            history = [{"role": "user", "text": "last question"}]
            self.assertEqual(1, server.negotiate(OFFER, "temp", composer=kind, history=history,
                                                tasks=True, display=True, controls=True))
            thread, start = [c.args[1] for c in server._request.call_args_list]
            self.assertTrue(thread["ephemeral"])
            self.assertEqual("read-only", thread["sandbox"])
            self.assertEqual([SEND["name"], RESULT["name"], "galaxyssi_recall_dialogue"],
                             [t["name"] for t in thread["dynamicTools"]])
            self.assertNotIn("last question", start["prompt"])
            self.assertIn("last question", start["initialItems"][1]["text"])
            self.assertEqual("audio", start["outputModality"])
            self.assertEqual({"type": "webrtc", "sdp": OFFER}, start["transport"])
            for tid in ("incorrect", "voice"):
                server._handle_event({"method": "item/tool/call", "id": tid,
                    "params": {"threadId": tid, "tool": SEND["name"], "arguments": {"utterance": "test"}}})
            kind, fields = server.signals.get_nowait()
            self.assertEqual(("composer_submit", "voice"), (kind, fields["request"]))
            self.assertTrue(server.signals.empty())

    def test_offer_routes_to_this_composer_and_rejects_other_session_receipts(self):
        events = queue.Queue()
        signals = queue.Queue()
        server = Mock(signals=signals)
        server.negotiate.return_value = 0
        accepted, announced = threading.Event(), threading.Event()
        server._write_server_response.side_effect = lambda *args: accepted.set()
        server.announce.side_effect = lambda *args: announced.set()
        calls = VoiceCalls(lambda: server)
        self.addCleanup(calls.stop)

        def send(op, binding="device", key="1"*32, **data):
            calls.receive("route", binding, dict(op=op, session_id=key, **data),
                          lambda msg: events.put(msg) or True, lambda: True)

        send("start", composer_v1="dot", sdp=OFFER, agent_tasks=True, display_text=True)
        signals.put(("sdp", {"sdp": "answer"}))
        self.assertEqual("dot", events.get(timeout=3)["composer_v1"])
        self.assertFalse(server.negotiate.call_args.kwargs["tasks"])
        signals.put(("composer_submit", {"request": "req", "args": {"utterance": "test"}}))
        proposal = events.get(timeout=3)
        token = proposal["proposal_id"]
        self.assertEqual("composer_submit", proposal["op"])
        send("composer_progress", binding="other", proposal_id=token, status="submitted")
        send("composer_progress", key="2"*32, proposal_id=token, status="submitted")
        send("composer_progress", proposal_id="3"*32, status="submitted")
        self.assertFalse(accepted.wait(0.65))
        send("composer_progress", proposal_id=token, status="submitted")
        self.assertTrue(accepted.wait(3))
        self.assertFalse(announced.is_set())
        send("composer_progress", proposal_id=token, status="answered", text="Synthetic answer")
        self.assertTrue(announced.wait(3))
        self.assertIn("Synthetic answer", server.announce.call_args.args[0])
        send("stop")

    def test_no_target_override_duplicate_or_early_success(self):
        relay, server, emit = ComposerRelay("thread"), Mock(), Mock(return_value=True)
        request = {"request": 1, "args": {"utterance": "work"}}
        relay.handle(server, "composer_submit", dict(request, args={"utterance": "work", "thread": "other"}), emit)
        emit.assert_not_called()
        relay.handle(server, "composer_submit", request, emit)
        relay.handle(server, "composer_submit", request, emit)
        emit.assert_called_once()
        token = relay.token
        self.assertNotIn("reply", relay.latest)
        for _ in range(2):
            relay.receive({"status": "submitted", "proposal_id": token})
            relay.receive({"status": "answered", "proposal_id": token, "text": "result"})
        relay.advance(server)
        server.announce.assert_called_once()
        relay.handle(server, "composer_result", {"request": 2}, emit)
        server.reply_receipt.assert_called_once_with(2, {"status": "answered", "reply": "result"})
        emit.assert_called_once()

    def test_timeout_does_not_replay_or_fabricate_delivery(self):
        relay, server, emit = ComposerRelay("thread"), Mock(), Mock(return_value=True)
        relay.handle(server, "composer_submit", {"request": 1, "args": {"utterance": "work"}}, emit)
        relay.deadline = 0
        relay.advance(server)
        relay.advance(server)
        emit.assert_called_once()
        self.assertIsNone(relay.token)
        self.assertFalse(server._write_server_response.call_args.args[1]["success"])
        self.assertEqual("unknown", relay.latest["status"])

    def test_long_turn_renews_but_lost_completion_cannot_block_or_overwrite_next_task(self):
        relay, server, emit = ComposerRelay("thread"), Mock(), Mock(return_value=True)
        relay.handle(server, "composer_submit", {"request": 1, "args": {"utterance": "first"}}, emit)
        first = relay.token
        for _ in range(2):
            relay.deadline = 0
            relay.receive({"status": "submitted", "proposal_id": first})
            relay.advance(server)
            self.assertEqual(first, relay.token)
        server._write_server_response.assert_called_once()
        relay.deadline = 0
        relay.advance(server)
        self.assertIsNone(relay.token)
        self.assertEqual({"status": "unknown"}, relay.latest)
        relay.handle(server, "composer_submit", {"request": 2, "args": {"utterance": "second"}}, emit)
        relay.receive({"status": "answered", "proposal_id": first, "text": "late"})
        relay.advance(server)
        self.assertEqual({"status": "waiting_for_submission"}, relay.latest)
        self.assertEqual(2, emit.call_count)

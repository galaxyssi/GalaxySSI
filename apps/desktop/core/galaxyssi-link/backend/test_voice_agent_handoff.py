import threading
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import Call, VoiceServer
import test_codex_realtime_voice as voice_fixture
from test_codex_realtime_voice import OFFER
from voice_agent_handoff import VoiceAgentHandoff


class HandoffTests(unittest.TestCase):
    def test_only_current_voice_clients_can_offer_a_task(self):
        for meeting, display, tasks in [(False, True, True), (True, True, True),
                                         (False, False, True), (False, True, False)]:
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=meeting, display=display, tasks=tasks)
            thread = server._request.call_args_list[0].args[1]
            allowed = display and tasks and not meeting
            self.assertEqual(allowed, "galaxyssi_propose_task" in [t["name"] for t in thread.get("dynamicTools", [])])
            self.assertFalse(thread["config"]["features.shell_tool"])
            self.assertEqual("read-only", thread["sandbox"])
            for owner in ("other", "voice"):
                server._handle_event({"method": "item/tool/call", "id": 4, "params": {
                    "threadId": owner, "tool": "galaxyssi_propose_task",
                    "arguments": {"target": "desktop", "goal": "Inspect memory usage"}}})
                self.assertEqual(owner == "voice" and allowed, not server.signals.empty())

    def test_untrusted_fields_expiry_and_replays(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        args = {"target": "phone", "goal": "Read battery level"}
        for bad in (None, {}, {"goal": "x"}, dict(args, needs_display=1), dict(args, needs_display="true"),
                    dict(args, file_ids=["secret"]), dict(args, command="bad"), dict(args, target="shell"), dict(args, goal="x"*481),
                    dict(args, goal="\u202euntrusted"), dict(args, goal="First\nHidden"),
                    dict(args, goal="First\u2028Hidden"), dict(args, goal="First\x85Hidden")):
            self.assertFalse(handoff.propose(bad, emit))
        emit.assert_not_called()
        with patch("voice_agent_handoff.time.monotonic", return_value=1):
            self.assertTrue(handoff.propose(args, emit))
            self.assertFalse(handoff.propose(args, emit))
        token = emit.call_args.kwargs["proposal_id"]
        with patch("voice_agent_handoff.time.monotonic", return_value=100):
            self.assertIsNone(handoff.update(token, "submitted"))
        self.assertIsNone(handoff.update(token, "answered"))
        self.assertTrue(handoff.propose(args, emit))
        token = emit.call_args.kwargs["proposal_id"]
        handoff.update(token, "declined")
        handoff.update(token, "submitted")
        self.assertIsNone(handoff.update(token, "answered"))

    def test_progress_is_scoped_and_speech_contains_no_user_content(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server = fixture.server
        server.signals.put(("sdp", {"sdp": "answer"}))
        session = "1"*32
        def send(op, binding="binding", key=session, **fields):
            fixture.calls.receive("phone", binding, {"op": op, "session_id": key, **fields},
                lambda msg: fixture.events.put(msg) or True, lambda: True)
        send("start", sdp=OFFER, agent_tasks=True, display_text=True)
        self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
        server.signals.put(("task", {"request": 22, "args": {"target": "phone", "goal": "Private topic",
                                                             "needs_display": True}}))
        proposal = fixture.events.get(timeout=2)
        self.assertEqual("task_proposal", proposal["op"])
        self.assertIs(proposal["needs_display"], True)
        token = proposal["proposal_id"]
        ack = threading.Event()
        server.announce.side_effect = lambda *_: ack.set()
        send("task_progress", "other", proposal_id=token, status="submitted")
        send("task_progress", key="2"*32, proposal_id=token, status="submitted")
        self.assertTrue(fixture.calls.calls["phone"].updates.empty())
        for status in ("answered", "submitted", "answered", "answered"):
            send("task_progress", proposal_id=token, status=status, text="Private content")
        self.assertTrue(ack.wait(4))
        send("stop")
        self.assertTrue(fixture.done.wait(2))
        server.proposal_receipt.assert_called_once_with(22, True)
        server.announce.assert_called_once_with("A task reply is available in chat.")

    def test_catch_up_consumes_all_tokens_without_stale_or_duplicate_speech(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False))
        for final in ("answered", "answered", "stopped"):
            emit = Mock(return_value=True)
            self.assertTrue(call.handoff.propose({"target": "phone", "goal": "Private goal"}, emit))
            token = emit.call_args.kwargs["proposal_id"]
            call.handoff.update(token, "submitted")
            for status in ("waiting", final, "waiting"):
                call.updates.put((token, status))
        self.assertEqual("A task reply is available in chat. The task stopped. Check the chat for details.",
                         call.progress_speech())
        self.assertEqual({}, call.handoff.active)
        self.assertEqual("", call.progress_speech())

    def test_speech_rpc_failure_does_not_end_peer(self):
        server = VoiceServer("codex", {}, Mock())
        server.voice_thread = "thread"
        server._request = Mock(side_effect=TimeoutError)
        server.announce("Update")
        server._request.assert_called_once_with("thread/realtime/appendSpeech",
            {"threadId": "thread", "text": "Update"}, timeout=3)

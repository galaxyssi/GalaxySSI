import json
import threading
import unittest
import uuid
from types import SimpleNamespace
from unittest.mock import Mock, patch

import mqtt_bridge
from codex_app_server import CodexAppServer
from codex_phone_policy import VOICE_EXECUTOR_PREFIX, VOICE_QUESTION_TOOL
from codex_realtime_voice import VoiceCalls
from test_codex_realtime_voice import OFFER


class CallerQuestionTests(unittest.TestCase):
    """Exercise the real dispatch and call queues with only the external transports stubbed."""
    def setUp(self):
        self.calls = VoiceCalls()
        self.events = []
        self.handle = None
        self.addCleanup(self.calls.stop)
        self.session = "1" * 32
        self.turn = "rtvoice-direct-" + str(uuid.uuid4())
        with patch("codex_realtime_voice.threading.Thread"):
            self.send("start", sdp=OFFER, display_text=True, agent_tasks=True, task_control_v1=True,
                      progress_receipts_v1=True, direct_codex_v1=True, caller_questions_v1=True,
                      direct_revisions_v1=True)
        self.call = self.calls.calls["phone"]
        propose = Mock(return_value=True)
        self.assertTrue(self.call.handoff.propose({"target": "desktop", "goal": "Compare two drafts"}, propose))
        self.token = propose.call_args.kwargs["proposal_id"]
        self.submit()
        self.assertEqual(self.call.direct_turns, {self.turn: self.token})
        self.task = SimpleNamespace(agent_id="codex", client_route_id="phone", client_turn_id=self.turn,
            storage_fenced=False, cancel_requested=False, pause_requested=False, task_disposition="", status="running")
        self.grant = Mock(return_value=True)
        self.binding = Mock(return_value="binding")
        deps = patch.multiple(mqtt_bridge, codex_voice_calls=self.calls,
            agent_task_manager=Mock(get=Mock(return_value=self.task)), get_client=Mock(return_value={"paired": True}),
            has_full_executor=self.grant, _receipt_binding_for_client=self.binding)
        deps.start()
        self.addCleanup(deps.stop)
        with patch.object(CodexAppServer, "_load_conversation_threads", return_value={}):
            self.server = CodexAppServer("unused", {}, Mock(), voice_question=mqtt_bridge._codex_voice_question)
        self.server._write_server_response = Mock()
        self.run_state = SimpleNamespace(conversation_id=VOICE_EXECUTOR_PREFIX + "task", thread_id="thread",
            turn_id="codex-turn", finished=False, member_isolated=False,
            execution_policy=SimpleNamespace(execution_mode=SimpleNamespace(value="execute")))
        self.server._runs["task"] = self.run_state

    def send(self, op, *, binding="binding", allowed=True, **data):
        self.calls.receive("phone", binding, {"session_id": self.session, "op": op, **data},
                           self.publish, lambda: allowed, revise=mqtt_bridge._codex_voice_revision)

    def submit(self):
        self.send("task_progress", status="submitted", proposal_id=self.token, direct_turn_id=self.turn,
                  progress_id="a" * 32)

    def publish(self, event):
        self.events.append(event)
        if event["op"] == "task_question" and self.handle:
            self.handle(event)
        return True

    def answer(self, event, answer="the newer draft", **kwargs):
        self.send("task_answer", **{"proposal_id": self.token, "question_id": event["question_id"],
                                    "answer": answer, **kwargs})

    def ask(self, **kwargs):
        params = {"tool": VOICE_QUESTION_TOOL["name"], "arguments": {"question": "Which draft?"},
                  "threadId": "thread", "turnId": "codex-turn", "callId": "call", **kwargs}
        self.server._execute_dynamic_tool_call("task", {"id": 7}, params,
                                               {"thread_id": "thread", "turn_id": "codex-turn"})
        self.server.on_event.assert_not_called()
        return self.server._write_server_response.call_args.args[1]

    def questions(self):
        return [e for e in self.events if e["op"] == "task_question"]

    def revision_offer(self):
        self.server._request = Mock(return_value={"turnId": "codex-turn"})
        self.server._checkpoint_progress = Mock()
        self.server._ensure_started = Mock(side_effect=AssertionError("cannot start another provider"))
        self.enterContext(patch.object(mqtt_bridge, "codex_app_server", self.server))
        self.call.progress_speech()
        result = self.call.handoff.control_once({"request": 17, "turn_id": "speech-2",
            "args": {"operation": "revise", "goal": "model restatement"}}, self.call.ask_emit)
        self.assertIsNone(result)
        event = self.events[-1]
        self.assertEqual(event["direct_turn_id"], self.turn)
        self.assertNotIn("goal", event)
        return dict(control_id=event["control_id"], proposal_id=self.token, turn_id=self.turn,
                    task_id="task", correction="Only the signed version")

    def resolved_revision(self):
        receipts = self.call.control_receipts
        notice = receipts.get(timeout=3)
        receipts.put_nowait(notice)
        respond = Mock()
        self.call.handoff.resolve_controls(receipts, respond)
        respond.assert_called_once()
        self.assertEqual(respond.call_args.args[0], 17)
        return respond.call_args.args[1]

    def test_correction_targets_original_turn_once_with_fresh_phone_words(self):
        params = self.revision_offer()
        self.send("task_revision", **params)
        self.send("task_revision", **dict(params, correction="different"))
        self.assertEqual(self.resolved_revision(), "revision_received")
        self.server._request.assert_called_once()
        method, body = self.server._request.call_args.args
        self.assertEqual(method, "turn/steer")
        self.assertEqual((body["threadId"], body["expectedTurnId"]), ("thread", "codex-turn"))
        self.assertEqual(body["clientUserMessageId"], params["control_id"])
        self.assertEqual(len(body["input"]), 1)
        self.assertIn(params["correction"], body["input"][0]["text"])
        self.assertNotIn("model restatement", str(body))
        self.assertFalse(self.call.control_receipts.qsize())

    def test_unmatched_or_unsolicited_corrections_cannot_reach_the_turn(self):
        params = self.revision_offer()
        for wrong in (dict(control_id="b"*32), dict(turn_id="other"), dict(proposal_id="f"*32),
                      dict(session_id="d"*32), dict(binding="swapped"), dict(allowed=False), dict(correction="")):
            self.send("task_revision", **{**params, **wrong})
        self.send("task_control_receipt", control_id=params["control_id"], state="revision_received")
        self.assertTrue(self.call.control_receipts.empty())
        self.server._request.assert_not_called()
        self.send("task_revision", **dict(params, task_id="other"))
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()

    def test_stop_before_steering_wins_even_when_phone_sent_first(self):
        params = self.revision_offer()
        self.task.task_disposition = "stop_requested"
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()

    def test_permission_revocation_does_not_start_a_replacement(self):
        params = self.revision_offer()
        self.grant.return_value = False
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()

    def test_retired_turn_and_reused_provider_have_no_correction_fallback(self):
        params = self.revision_offer()
        self.run_state.conversation_id = VOICE_EXECUTOR_PREFIX + "other"
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()
        self.server._ensure_started.assert_not_called()

    def test_unknown_delivery_is_not_replayed_after_rpc_timeout(self):
        params = self.revision_offer()
        self.server._request.side_effect = TimeoutError("ambiguous")
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "revision_unknown")
        self.send("task_revision", **params)
        self.server._request.assert_called_once()
        self.server._ensure_started.assert_not_called()

    def test_different_turn_in_codex_ack_never_counts_as_delivery(self):
        params = self.revision_offer()
        self.server._request.return_value = {"turnId": "unexpected"}
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "revision_unknown")

    def test_phone_rejection_retires_the_challenge_before_a_late_packet(self):
        params = self.revision_offer()
        self.send("task_control_receipt", control_id=params["control_id"], state="not_editable")
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()

    def test_no_correction_after_expiry_or_late_submission(self):
        params = self.revision_offer()
        self.call.revision_offers[params["control_id"]] = (self.token, self.turn, 0)
        self.send("task_revision", **params)
        self.assertEqual(self.resolved_revision(), "not_editable")
        self.server._request.assert_not_called()

    def native_input(self, **params):
        done = threading.Event()
        self.server._write_server_response.side_effect = lambda *_: done.set()
        self.run_state.verifying_recovered_pin = False
        self.run_state.provider_recovery = Mock()
        self.server._observe_compaction = Mock()
        self.server._checkpoint_progress = Mock()
        self.server._handle_event({
            "method": "item/tool/requestUserInput", "id": 40,
            "params": {"threadId": "thread", "turnId": "codex-turn", "itemId": "choice", **params},
        })
        self.assertTrue(done.wait(3))
        self.server.on_event.assert_not_called()
        return self.server._write_server_response.call_args.args[1]["answers"]

    def test_native_input_returns_free_text_to_the_named_field_never_an_approval(self):
        self.handle = self.answer
        field = {"id": "version", "header": "Version", "question": "Which draft?",
                 "options": [{"label": "Older", "description": ""}, {"label": "Newer", "description": ""}]}
        self.assertEqual(self.native_input(questions=[field]), {"version": {"answers": ["the newer draft"]}})
        self.assertEqual(self.questions()[0]["question"], "Which draft? Older Newer")
        self.assertEqual(self.native_input(questions=[field]), {})
        self.assertEqual(len(self.questions()), 1)

    def test_secret_timed_or_ambiguous_native_fields_are_not_spoken(self):
        self.handle = self.answer
        field = {"id": "scope", "header": "Scope", "question": "Which scope?"}
        for params in ({"questions": []}, {"questions": [dict(field, isSecret=True)]},
                       {"questions": [field, field]}, {"questions": [field], "autoResolutionMs": 100},
                       {"questions": [dict(field, options=[{}])]}):
            self.assertEqual(self.native_input(**params), {})
        self.assertFalse(self.questions())

    def test_native_input_never_uses_a_default_after_decline(self):
        self.handle = lambda event: self.answer(event, None)
        self.assertEqual(self.native_input(questions=[{"id": "scope", "header": "Scope",
            "question": "Which scope?", "options": [{"label": "All", "description": ""}]}]), {})
        self.assertEqual(len(self.questions()), 1)

    def test_caller_tool_only_registered_on_paired_voice_executor(self):
        self.server._make_loaded_thread_room = Mock()
        self.server._save_conversation_threads = Mock()
        self.server._request = Mock(return_value={"thread": {"id": "thread"}})
        for conversation, expected in [(self.run_state.conversation_id, True), ("ordinary", False),
                                       ("client:planner", False), (self.run_state.conversation_id, False)]:
            if not expected and conversation == self.run_state.conversation_id:
                self.server._voice_question = None
            self.server._start_thread(".", "model", conversation)
            tools = self.server._request.call_args.args[1]["dynamicTools"]
            self.assertEqual(VOICE_QUESTION_TOOL in tools, expected)

    def test_only_matching_original_call_answers_once_without_authorizing(self):
        def respond(event):
            for invalid in ({"binding": "new"}, {"allowed": False}, {"session_id": "b"*32},
                            {"proposal_id": "d"*32}, {"question_id": "e"*32}):
                self.answer(event, "wrong", **invalid)
            self.answer(event)
            self.answer(event, "too late")
        self.handle = respond
        result = self.ask()
        self.assertTrue(result["success"])
        self.assertEqual(json.loads(result["contentItems"][0]["text"]), {"clarification_only": "the newer draft"})
        self.assertFalse(self.ask()["success"])
        self.assertEqual(len(self.questions()), 1)
        self.assertEqual(self.questions()[0]["turn_id"], self.turn)
        self.assertIsNone(self.call.question)

    def test_transient_publish_retries_same_question_and_close_loss_does_not_reopen(self):
        def respond(event):
            if len(self.questions()) == 1:
                raise OSError("lost")
            self.answer(event)
        self.handle = respond
        original = self.call.ask_emit
        def wire(event, **data):
            if event == "task_question_closed":
                raise OSError("lost close")
            return original(event, **data)
        self.call.ask_emit = wire
        self.assertTrue(self.ask()["success"])
        self.assertEqual(len(self.questions()), 2)
        self.assertEqual(self.questions()[0], self.questions()[1])

    def test_lost_close_is_acknowledged_on_retry_without_reusing_or_retaining_answer(self):
        original = self.publish
        dropped = []
        def drop_close(event):
            if event["op"] == "task_question_closed":
                dropped.append(event)
                return False
            return original(event)
        self.publish = drop_close
        self.call.ask_emit = lambda event, **data: drop_close({
            "type": "codex_voice_event", "session_id": self.session, "op": event, **data})
        self.handle = self.answer
        self.assertTrue(self.ask()["success"])
        first = self.questions()[0]
        self.assertTrue(dropped)
        self.publish = original
        self.send("task_progress", status="answered", proposal_id=self.token, progress_id="c"*32)
        self.assertNotIn(self.token, self.call.submitted_progress)
        before = len(self.events)
        for wrong in ({"binding": "other"}, {"allowed": False}, {"session_id": "b"*32},
                      {"proposal_id": "c"*32}, {"question_id": "e"*32},
                      {"question_id": []}, {"proposal_id": {}}):
            self.answer(first, "private", **wrong)
        self.assertEqual(len(self.events), before)
        self.answer(first, "private")
        self.assertEqual(self.events[before:], [dropped[0]])
        self.assertNotIn("private", str(self.events))
        self.assertNotIn("the newer draft", repr(self.call))
        self.assertIsNone(self.call.question)
        self.server._write_server_response.assert_called_once()
        self.send("stop")
        self.answer(first)
        self.assertEqual(self.events[before:], [dropped[0]])

    def test_replayed_answer_only_closes_the_original_question_while_next_is_listening(self):
        self.handle = self.answer
        self.assertTrue(self.ask()["success"])
        first = self.questions()[0]
        receipts = []
        def respond(second):
            before = len(self.events)
            self.answer(first, "replayed")
            receipts.extend(self.events[before:])
            self.answer(second, "fresh")
        self.handle = respond
        result = self.ask(callId="next")
        self.assertEqual(json.loads(result["contentItems"][0]["text"]), {"clarification_only": "fresh"})
        self.assertEqual([(event["op"], event["question_id"]) for event in receipts],
                         [("task_question_closed", first["question_id"])])
        self.assertEqual(self.server._write_server_response.call_count, 2)

    def test_other_voice_owner_cannot_open_a_question_or_receive_a_racing_answer(self):
        self.handle = self.answer
        self.run_state.conversation_id = VOICE_EXECUTOR_PREFIX + "other"
        self.assertFalse(self.ask()["success"])
        self.assertFalse(self.questions())
        self.run_state.conversation_id = VOICE_EXECUTOR_PREFIX + "task"
        def replaced(event):
            self.answer(event)
            self.run_state.conversation_id = VOICE_EXECUTOR_PREFIX + "other"
        self.handle = replaced
        self.assertFalse(self.ask(callId="next")["success"])
        self.assertEqual(len(self.questions()), 1)

    def test_duplicate_admission_cannot_rebind_task(self):
        self.turn = "rtvoice-direct-" + str(uuid.uuid4())
        self.submit()
        self.assertEqual(self.call.direct_turns, {self.task.client_turn_id: self.token})

    def test_terminal_progress_wins_over_late_admission_and_answer(self):
        def retire(event):
            self.send("task_progress", status="stopped", proposal_id=self.token, progress_id="c"*32)
            self.submit()
            self.answer(event)
        self.handle = retire
        self.assertFalse(self.ask()["success"])
        self.assertFalse(self.ask(callId="second")["success"])
        self.assertEqual(len(self.questions()), 1)

    def test_out_of_order_admission_unblocks_only_its_own_task(self):
        self.call.direct_turns.clear()
        self.handle = self.answer
        result = []
        started = threading.Event()
        def ask_before_receipt():
            result.append(self.calls.ask("phone", "binding", self.turn, "task", "call", "Which copy?",
                lambda: started.set() or True))
        worker = threading.Thread(target=ask_before_receipt)
        worker.start()
        try:
            self.assertTrue(started.wait(2))
            self.assertFalse(self.questions())
            self.submit()
            worker.join(2)
            self.assertEqual(result, ["the newer draft"])
        finally:
            self.calls.stop()
            worker.join(2)

    def test_only_one_of_two_independent_tasks_can_listen_at_a_time(self):
        self.call.progress_speech()  # The live voice loop drains the first admission before dispatching another.
        second = "rtvoice-direct-" + str(uuid.uuid4())
        propose = Mock(return_value=True)
        self.assertTrue(self.call.handoff.propose({"target": "desktop", "goal": "Check the forecast"}, propose))
        other = propose.call_args.kwargs["proposal_id"]
        self.send("task_progress", status="submitted", proposal_id=other, direct_turn_id=second, progress_id="c"*32)
        first_pending = threading.Event()
        second_waiting = threading.Event()
        results = {}
        def respond(event):
            if event["proposal_id"] == self.token:
                first_pending.set()
            else:
                self.answer(event, "city", proposal_id=other)
        self.handle = respond
        def ask(index, turn, active):
            results[index] = self.calls.ask("phone", "binding", turn, index, "tool", "Which?", active)
        first = threading.Thread(target=ask, args=("first", self.turn, lambda: True))
        next_one = threading.Thread(target=ask, args=("second", second, lambda: second_waiting.set() or True))
        first.start()
        try:
            self.assertTrue(first_pending.wait(2))
            next_one.start()
            self.assertTrue(second_waiting.wait(2))
            self.assertEqual({e["proposal_id"] for e in self.questions()}, {self.token})
            self.answer(self.questions()[0], "copy")
            first.join(2)
            next_one.join(2)
            self.assertEqual(results, {"first": "copy", "second": "city"})
        finally:
            self.calls.stop()
            first.join(2)
            if next_one.ident:
                next_one.join(2)

    def test_refusal_closes_question_and_old_reply_cannot_answer_next_one(self):
        self.handle = lambda event: self.answer(event, None)
        self.assertFalse(self.ask()["success"])
        def respond(event):
            self.answer(self.questions()[0], "late")
            self.answer(event)
        self.handle = respond
        result = self.ask(callId="next")
        self.assertTrue(result["success"])
        self.assertNotIn("late", str(result))
        self.assertNotEqual(*[q["question_id"] for q in self.questions()])

    def test_cancellation_beats_racing_answer(self):
        def withdraw(event):
            self.answer(event)
            self.task.cancel_requested = True
        self.handle = withdraw
        self.assertFalse(self.ask()["success"])
        self.assertFalse(self.ask(callId="second")["success"])
        self.assertEqual(len(self.questions()), 1)

    def test_hangup_stops_question_and_never_resubmits(self):
        self.handle = lambda event: self.send("stop")
        self.assertFalse(self.ask()["success"])
        self.answer(self.questions()[0])
        self.assertFalse(self.ask(callId="second")["success"])
        self.assertEqual(len(self.questions()), 1)

    def test_revocation_and_pairing_change_win_over_reply(self):
        for i, mock in enumerate([self.grant, self.binding]):
            old = mock.return_value
            def revoke(event):
                self.answer(event)
                mock.return_value = False
            self.handle = revoke
            self.assertFalse(self.ask(callId=str(i))["success"])
            mock.return_value = old
        self.assertEqual(len(self.questions()), 2)

    def test_wrong_thread_or_ordinary_task_cannot_prompt(self):
        self.assertFalse(self.ask(threadId="other")["success"])
        self.assertFalse(self.ask(turnId="old")["success"])
        self.assertFalse(self.ask(arguments={"question": "private", "approve": True})["success"])
        self.run_state.conversation_id = "ordinary"
        self.assertFalse(self.ask()["success"])
        self.assertFalse(self.questions())

    def test_exception_does_not_disclose_reply_or_report_search(self):
        self.server._voice_question = Mock(side_effect=RuntimeError("private reply"))
        result = self.ask()
        self.assertFalse(result["success"])
        self.assertNotIn("private reply", str(result))

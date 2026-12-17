import queue
import threading
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import Call, VoiceServer
import test_codex_realtime_voice as voice_fixture
from test_codex_realtime_voice import OFFER
from voice_agent_handoff import ProposalStatus, VoiceAgentHandoff


class HandoffTests(unittest.TestCase):
    def test_live_relay_preserves_full_instructions_and_never_waits_for_a_phone_review(self):
        handoff = VoiceAgentHandoff(True, direct_relay=True)
        sent = []

        def emit(event, **message):
            sent.append((event, message))
            return True

        text = "  Please check today's items:\r\n" + ("第二段\t🔎\n" * 130) + "  "
        for i in range(11):
            event = {"request": i, "call_id": str(i), "turn_id": str(i),
                     "args": {"target": "desktop", "goal": text}}
            self.assertEqual(handoff.propose_once(event, emit), ProposalStatus.SENT)
            self.assertEqual(handoff.propose_once(dict(event, request=900 + i), emit), ProposalStatus.UNAVAILABLE)
        self.assertEqual(len(sent), 11)
        self.assertIsNone(handoff.pending)
        self.assertFalse(handoff.queue)
        for event, payload in reversed(sent):
            self.assertEqual((event, payload["goal"]), ("task_proposal", text))
            token = payload["proposal_id"]
            with patch("voice_agent_handoff.time.monotonic", return_value=10**12):
                handoff.update(token, "submitted")
            self.assertIn(token, handoff.active)
            handoff.update(token, "answered")
        self.assertFalse(handoff.active)
        self.assertFalse(handoff.unconfirmed)

    def test_recurring_save_is_scoped_and_cannot_complete_a_live_task(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        self.assertTrue(handoff.propose({"target": "agent", "goal": "daily 08:00, public news"}, emit))
        token = handoff.pending.token
        self.assertIsNone(handoff.update("wrong", "routine_saved"))
        self.assertIsNone(handoff.update(token, "scheduled"))
        self.assertIn("next scheduled time", handoff.update(token, "routine_saved"))
        self.assertIsNone(handoff.update(token, "routine_saved"))
        self.assertNotIn(token, handoff.active)
        self.assertTrue(handoff.propose({"target": "desktop", "goal": "Review today's email"}, emit))
        pending = handoff.pending
        self.assertIsNone(handoff.update(pending.token, "routine_saved"))
        self.assertIsNone(handoff.update(pending.token, "scheduled"))
        self.assertIs(pending, handoff.pending)

    def test_public_schedule_only_enables_native_web_in_an_isolated_read(self):
        from codex_phone_policy import (PUBLIC_SCHEDULE_PREFIX, isolated_read, permits_host_tool,
                                        thread_config, thread_policy, thread_sandbox, thread_tools)
        scope = PUBLIC_SCHEDULE_PREFIX + "occurrence"
        config = thread_config(scope, {"features.apps": True, "features.shell_tool": True})
        self.assertTrue(isolated_read(scope))
        self.assertEqual("live", config["web_search"])
        self.assertFalse(config["features.apps"])
        self.assertFalse(config["features.shell_tool"])
        self.assertEqual({}, config["mcp_servers"])
        self.assertEqual([], thread_tools(scope, [{"name": "galaxyssi_parallel_web_search"}]))
        self.assertFalse(permits_host_tool(scope, "collaboration_recall"))
        self.assertEqual("read-only", thread_sandbox(scope, "workspace-write"))
        self.assertIn("only the supplied public lookup", thread_policy(scope, ""))
        self.assertEqual("disabled", thread_config("phone-planner-v1:answer:q", {})["web_search"])

    def test_local_phone_result_can_neither_control_a_computer_task_nor_restart_the_clock(self):
        handoff, emit = VoiceAgentHandoff(False, phone_results=True), Mock(return_value=True)
        self.assertTrue(handoff.propose({"goal": "Read the inbox", "target": "desktop"}, emit))
        desktop = handoff.last_reference
        self.assertTrue(handoff.propose({"goal": "Set a timer for 30 seconds", "target": "phone"}, emit))
        phone = handoff.last_reference
        self.assertNotIn(phone, handoff.references)
        self.assertNotIn(desktop, handoff.phone_references)

        def query(n, op="phone_result", **fields):
            return handoff.control_once({"request": n, "args": {"operation": op, **fields}}, emit)

        emit.reset_mock()
        self.assertEqual("unknown", query(1, reference=desktop))
        self.assertEqual("unknown", query(2, "stop", reference=phone))
        self.assertEqual("unknown", query(3, reference=phone, goal="start another timer"))
        self.assertEqual("ambiguous", query(4, "replay"))
        self.assertEqual("queued", query(5, reference=phone))
        emit.assert_not_called()
        handoff.update(handoff.references[desktop], "submitted")
        handoff.advance(emit)
        token = handoff.phone_references[phone]
        handoff.update(token, "submitted")
        handoff.update(token, "answered")
        emit.reset_mock()
        self.assertIsNone(query(6, reference=phone))
        key = emit.call_args.kwargs["control_id"]
        emit.assert_called_once_with("task_control", proposal_id=token, control_id=key, operation="phone_result")
        receipts, respond = queue.Queue(), Mock()
        receipts.put((key, "phone_result_queued"))
        receipts.put((key, "phone_result_queued"))
        handoff.resolve_controls(receipts, respond)
        respond.assert_called_once_with(6, "phone_result_queued")
        self.assertFalse(handoff.queue or handoff.pending)

    def test_routed_agent_keeps_its_reference_but_cannot_borrow_a_timer_or_edit_a_generic_draft(self):
        emit = Mock(return_value=True)
        agent = {"target": "agent", "goal": "Check today's inbox"}
        legacy = VoiceAgentHandoff(False)
        legacy.propose(agent, emit)
        self.assertIsNone(legacy.last_reference)
        handoff = VoiceAgentHandoff(False, phone_results=True, agent_refs=True)
        handoff.propose({"target": "phone", "goal": "30 second timer"}, emit)
        phone = handoff.phone_references[handoff.last_reference]
        handoff.propose(agent, emit)
        ref = handoff.last_reference
        token = handoff.references[ref]
        self.assertNotEqual(phone, token)
        self.assertEqual("not_editable", handoff.control_once({"request": 1, "args": {
            "reference": ref, "operation": "revise", "goal": "Change device"}}, emit))
        handoff.update(phone, "submitted")
        handoff.advance(emit)
        self.assertEqual(token, emit.call_args.kwargs["proposal_id"])
        self.assertEqual(agent["goal"], emit.call_args.kwargs["goal"])
        handoff.update(token, "submitted")
        emit.reset_mock()
        self.assertFalse(handoff.ask_once({"request": 2, "args": {"question": "Which one?"}}, emit))
        self.assertEqual("ambiguous", handoff.control_once({"request": 3, "args": {"operation": "status"}}, emit))
        emit.assert_not_called()
        self.assertIsNone(handoff.control_once({"request": 4, "args": {"operation": "status", "reference": ref}}, emit))
        self.assertEqual(token, emit.call_args.kwargs["proposal_id"])

    def test_old_phone_does_not_issue_phone_references(self):
        handoff = VoiceAgentHandoff(False)
        self.assertTrue(handoff.propose({"goal": "Set a timer for 30 seconds", "target": "phone"},
                                        Mock(return_value=True)))
        self.assertIsNone(handoff.last_reference)
        self.assertFalse(handoff.phone_references)

    def test_usage_queries_are_named_phone_controls_not_task_proposals(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        for n, op in enumerate(("codex_usage", "voice_usage")):
            event = {"request": n + 1, "turn_id": "turn", "args": {"operation": op}}
            self.assertEqual("unknown", handoff.control_once(event, emit, prior=True))
            bad = dict(event, args={"operation": op, "goal": "other work"})
            self.assertEqual("unknown", handoff.control_once(bad, emit, usage=True))
            self.assertIsNone(handoff.control_once(event, emit, usage=True))
            key = emit.call_args.kwargs["control_id"]
            emit.assert_called_with("task_control", control_id=key, operation=op)
            self.assertEqual("unknown", handoff.control_once(dict(event, request=99), emit, usage=True))
            receipts, respond = queue.Queue(), Mock()
            receipts.put((key, "usage_requested" if n else "reply"))
            handoff.resolve_controls(receipts, respond)
            respond.assert_called_once_with(n + 1, "usage_requested" if n else "unknown")
        self.assertFalse(handoff.references or handoff.active or handoff.queue or handoff.pending)

    def test_quota_control_is_not_available_to_meetings_or_older_phones(self):
        for meeting, opted_in in ((True, True), (False, False), (False, True)):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True,
                             controls=True, usage=opted_in)
            thread = server._request.call_args_list[0].args[1]
            options = server._request.call_args_list[1].args[1]
            enabled = opted_in and not meeting
            for op in ("voice_usage", "codex_usage"):
                self.assertEqual(enabled, op in str(thread.get("dynamicTools", [])))
                self.assertEqual(enabled, op in options["prompt"])

    def test_history_capability_is_scoped_to_one_opted_in_voice_call(self):
        for meeting, controls, prior in [(False, True, True), (False, True, False),
                                         (True, True, True), (False, False, True)]:
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True,
                             controls=controls, prior=prior)
            thread = server._request.call_args_list[0].args[1]
            allowed = prior and controls and not meeting
            ops = [op for tool in thread.get("dynamicTools", []) if tool["name"] == "galaxyssi_desktop_task"
                   for op in tool["inputSchema"]["properties"]["operation"]["enum"]]
            for op in ("previous_status", "previous_replay"):
                self.assertEqual(allowed, op in ops)
                self.assertEqual(allowed, op in thread["developerInstructions"])

    def test_stop_controls_require_a_separate_opt_in_and_are_never_meeting_tools(self):
        for meeting, prior, stop in [(False, True, True), (False, True, False),
                                     (False, False, True), (True, True, True)]:
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True,
                             controls=True, prior=prior, prior_stop=stop)
            thread = server._request.call_args_list[0].args[1]
            options = server._request.call_args_list[1].args[1]
            for field in (str(thread.get("dynamicTools", [])), thread["developerInstructions"], options["prompt"]):
                self.assertEqual(prior and stop and not meeting, "previous_stop_choice" in field)

    def test_previous_stop_binds_to_one_live_caller_turn_and_has_no_mutating_retry(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        ask = {"request": 1, "turn_id": "a", "args": {"operation": "previous_stop"}}
        choice = {"request": 2, "turn_id": "b", "args": {"operation": "previous_stop_choice"}}
        for flag in ({}, {"prior": True}, {"prior_stop": True}):
            self.assertEqual("unknown", handoff.control_once(ask, emit, **flag))

        def attempt(event, **fields):
            return handoff.control_once(dict(event, args={**event["args"], **fields}), emit,
                                        prior=True, prior_stop=True)

        for extra in ("goal", "reference", "turn_id", "choice", "proposal_id", "target"):
            self.assertEqual("unknown", attempt(ask, **{extra: "private"}))
        self.assertEqual("unknown", attempt(choice))
        emit.assert_not_called()
        self.assertIsNone(attempt(ask))
        key = emit.call_args.kwargs["control_id"]
        self.assertEqual("unknown", attempt(dict(ask, request=3)))
        receipts, respond = queue.Queue(), Mock()
        with patch("voice_agent_handoff.time.monotonic", return_value=handoff.controls[key].deadline - 2):
            handoff.resolve_controls(receipts, respond, emit)
        emit.assert_called_once_with("task_control", control_id=key, operation="previous_stop")
        receipts.put((key, "prior_stop_select"))
        receipts.put((key, "stop_requested"))
        handoff.resolve_controls(receipts, respond)
        respond.assert_called_once_with(1, "prior_stop_select")
        self.assertEqual("unknown", attempt(choice, choice=1))
        self.assertIsNone(attempt(choice))
        self.assertEqual("unknown", attempt(dict(choice, request=5, turn_id="c")))
        key = emit.call_args.kwargs["control_id"]
        emit.assert_called_with("task_control", control_id=key, operation="previous_stop_choice")
        receipts.put((key, "prior_cancelled"))
        handoff.resolve_controls(receipts, respond)
        respond.assert_called_with(2, "unknown")
        self.assertFalse(handoff.references or handoff.active or handoff.queue or handoff.pending)

    def test_previous_stop_requires_current_pairing_and_does_not_leak_selection(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server, results = fixture.server, queue.Queue()
        server.signals.put(("sdp", {"sdp": "answer"}))
        server.control_receipt.side_effect = lambda *row: results.put(row)

        def send(op, binding="binding", **fields):
            fixture.calls.receive("phone", binding, {"op": op, "session_id": "1"*32, **fields},
                                  lambda msg: fixture.events.put(msg) or True, lambda: True)

        send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True,
             direct_codex_v1=True, prior_tasks_v1=True, prior_stop_v1=True)
        self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
        self.assertTrue(server.negotiate.call_args.kwargs["prior_stop"])
        for index, (op, state) in enumerate([("previous_stop", "prior_stop_select"),
                                              ("previous_stop_choice", "stop_requested")]):
            server.signals.put(("control", {"request": index, "turn_id": str(index), "args": {"operation": op}}))
            cmd = fixture.events.get(timeout=2)
            self.assertEqual({"type", "session_id", "op", "operation", "control_id"}, set(cmd))
            self.assertEqual(op, cmd["operation"])
            send("task_control_receipt", binding="other", control_id=cmd["control_id"], state="prior_none")
            send("task_control_receipt", control_id=cmd["control_id"], state=state)
            self.assertEqual((index, state), results.get(timeout=2))
        send("stop")
        self.assertTrue(fixture.done.wait(2))

    def test_history_lookup_needs_no_proposal_and_cannot_carry_history_or_reexecute(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        event = {"request": 1, "turn_id": "turn", "args": {"operation": "previous_status"}}
        self.assertEqual("unknown", handoff.control_once(event, emit))
        for extra in ("goal", "reference", "proposal_id", "target"):
            bad = dict(event, args={**event["args"], extra: "ignored"})
            self.assertEqual("unknown", handoff.control_once(bad, emit, prior=True))
        self.assertIsNone(handoff.control_once(event, emit, prior=True))
        key = emit.call_args.kwargs["control_id"]
        self.assertEqual("unknown", handoff.control_once(dict(event, request=2), emit, prior=True))
        emit.assert_called_once_with("task_control", control_id=key, operation="previous_status")
        receipts, respond = queue.Queue(), Mock()
        receipts.put((key, "prior_failed_stored"))
        receipts.put((key, "prior_reply"))
        handoff.resolve_controls(receipts, respond)
        respond.assert_called_once_with(1, "prior_failed_stored")
        self.assertFalse(handoff.references or handoff.active or handoff.queue or handoff.pending)

    def test_current_and_historical_receipts_are_not_interchangeable(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        handoff.propose({"goal": "Find a file", "target": "desktop"}, emit)
        for n, (op, code, expected) in enumerate([
            ("status", "prior_reply_stored", "unknown"), ("previous_status", "executing", "unknown"),
            ("previous_status", "prior_running", "prior_running"), ("status", "prior_running", "unknown"),
            ("previous_status", "prior_input", "prior_input"), ("previous_status", "prior_queued", "prior_queued"),
            ("previous_status", "desktop_input", "unknown"), ("stop", "last_running", "unknown"),
            ("status", "prior_reply_files_all", "unknown"),
            ("previous_status", "reply_files_pending", "unknown"),
            ("previous_status", "prior_reply_files_some", "prior_reply_files_some"),
            ("previous_status", "prior_stop_select", "unknown"), ("status", "prior_inactive", "unknown"),
            ("previous_status", "stop_requested", "unknown"),
            ("previous_replay", "prior_reply_files_all", "unknown"),
            ("stop", "reply_files_all", "unknown"),
            ("previous_replay", "prior_reply", "unknown"), ("previous_replay", "prior_choose", "prior_choose"),
        ]):
            self.assertIsNone(handoff.control_once({"request": n, "args": {"operation": op}}, emit, prior=True))
            receipts, respond = queue.Queue(), Mock()
            receipts.put((emit.call_args.kwargs["control_id"], code))
            handoff.resolve_controls(receipts, respond)
            respond.assert_called_once_with(n, expected)

    def test_questions_bind_one_result_and_do_not_repeat_or_merge_targets(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.references = {"1" * 16: "a" * 32, "2" * 16: "b" * 32}
        event = dict(request=1, turn_id="turn", args={"question": "What changed?"})
        for extra in ({}, {"reference": "3" * 16}, {"reference": []}, {"reference": "1" * 16, "goal": "delete"},
                      {"reference": "1" * 16, "question": "\n"}):
            self.assertEqual(ProposalStatus.UNAVAILABLE,
                             handoff.ask_once(dict(event, args={**event["args"], **extra}), emit))
        emit.assert_not_called()
        event["args"]["reference"] = "1" * 16
        self.assertEqual(ProposalStatus.SENT, handoff.ask_once(event, emit))
        self.assertEqual("a" * 32, emit.call_args.kwargs["result_of"])
        self.assertNotEqual("a" * 32, emit.call_args.kwargs["proposal_id"])
        self.assertEqual(ProposalStatus.UNAVAILABLE, handoff.ask_once(dict(event, request=2), emit))
        event["args"]["reference"] = "2" * 16
        self.assertEqual(ProposalStatus.QUEUED, handoff.ask_once(dict(event, request=3), emit))
        self.assertEqual("b" * 32, handoff.queue[0][1]["result_of"])
        emit.assert_called_once()

    def test_questions_are_opt_in_and_never_meeting_tools(self):
        for meeting, controls, questions in [(False, True, True), (True, True, True),
                                             (False, False, True), (False, True, False)]:
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True,
                             controls=controls, questions=questions)
            tools = server._request.call_args_list[0].args[1].get("dynamicTools", [])
            self.assertEqual(not meeting and controls and questions,
                             "galaxyssi_ask_result" in [tool["name"] for tool in tools])
            for prompt in (server._request.call_args_list[0].args[1]["developerInstructions"],
                           server._request.call_args_list[1].args[1]["prompt"]):
                self.assertEqual(not meeting and controls and questions, "galaxyssi_ask_result" in prompt)
                if "galaxyssi_ask_result" in prompt:
                    self.assertIn("fresh lookup or new computer work use galaxyssi_propose_task", prompt)
                    self.assertIn("ask one spoken question", prompt)

    def test_new_lookup_after_a_reply_does_not_select_or_replay_the_previous_answer(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.references = {"1" * 16: "a" * 32}
        event = dict(request=1, call_id="new", turn_id="next",
                     args={"goal": "Check the latest figures again", "target": "desktop"})
        self.assertEqual(ProposalStatus.SENT, handoff.propose_once(event, emit))
        self.assertNotIn("result_of", emit.call_args.kwargs)
        self.assertFalse(emit.call_args.kwargs.get("needs_display"))
        self.assertNotEqual("a" * 32, emit.call_args.kwargs["proposal_id"])
        self.assertEqual(ProposalStatus.UNAVAILABLE, handoff.propose_once(dict(event, request=2), emit))
        emit.assert_called_once()

    def test_desktop_goals_share_one_path_and_do_not_accept_legacy_mail_actions(self):
        for goal in ("Review today's email", "Find my latest quote", "Check the order status"):
            handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
            event = dict(request=1, call_id="single", turn_id="turn", args=dict(target="desktop", goal=goal))
            self.assertEqual(ProposalStatus.SENT, handoff.propose_once(event, emit))
            self.assertEqual(ProposalStatus.UNAVAILABLE, handoff.propose_once(dict(event, request=2), emit))
            self.assertEqual(goal, emit.call_args.kwargs["goal"])
            self.assertNotIn("inbox_schedule", emit.call_args.kwargs)
            self.assertEqual(1, emit.call_count)

    def test_inbox_schedule_removed_even_in_fully_enabled_call(self):
        for meeting in (False, True):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True, controls=True)
            thread = server._request.call_args_list[0].args[1]
            tools = [t["name"] for t in thread.get("dynamicTools", [])]
            self.assertEqual(not meeting, "galaxyssi_propose_task" in tools)
            self.assertNotIn("galaxyssi_schedule_inbox", tools)
            server._handle_event({"id": 1, "method": "item/tool/call",
                                  "params": {"threadId": "voice", "tool": "galaxyssi_schedule_inbox"}})
            self.assertEqual(-32601, server._write.call_args.args[0]["error"]["code"])
            self.assertTrue(server.signals.empty())

    def test_revision_only_suggests_a_goal_for_the_original_review(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.propose({"goal": "Inspect files", "target": "desktop"}, emit)
        pending = handoff.pending
        args = {"operation": "revise", "reference": handoff.last_reference}
        for goal in ["", "x"*481, "line\nline", "a\u202eb", None]:
            self.assertEqual("unknown", handoff.control_once({"request": 1, "args": dict(args, goal=goal)}, emit))
        revised = dict(args, goal="Only Friday's signed files")
        for key in ["target", "attachments", "needs_display"]:
            self.assertEqual("unknown", handoff.control_once({"request": 2, "args": {**revised, key: True}}, emit))
        emit.assert_called_once()
        event = {"request": 3, "args": revised, "call_id": "change-1"}
        self.assertIsNone(handoff.control_once(event, emit))
        self.assertEqual("unknown", handoff.control_once(dict(event, request=4), emit))
        self.assertEqual(2, emit.call_count)
        self.assertEqual(pending, handoff.pending)
        self.assertEqual(pending.token, emit.call_args.kwargs["proposal_id"])
        self.assertFalse(handoff.active)
        self.assertFalse(handoff.queue)

    def test_queue_edit_and_withdraw_use_exact_slot_without_resetting_deadline(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.propose({"goal": "First", "target": "desktop"}, emit)
        first = handoff.pending.token
        handoff.propose({"goal": "Draft", "target": "desktop", "needs_display": True}, emit)
        ref = handoff.last_reference
        deadline, _, token = handoff.queue[0]
        handoff.propose({"goal": "Other", "target": "desktop"}, emit)
        other = handoff.last_reference
        edit = {"operation": "revise", "reference": ref}
        for i, duplicate in enumerate(("First", "Other")):
            self.assertEqual("not_editable", handoff.control_once(
                dict(request=i, args=dict(edit, goal=duplicate)), emit))
        update = dict(request=3, args=dict(edit, goal="Final only"))
        self.assertEqual("queue_edited", handoff.control_once(update, emit))
        self.assertEqual("unknown", handoff.control_once(update, emit))
        self.assertEqual((deadline, dict(goal="Final only", target="desktop", needs_display=True), token),
                         handoff.queue[0])
        self.assertEqual("withdrawn", handoff.control_once(
            dict(request=4, args=dict(operation="stop", reference=other)), emit))
        self.assertEqual("withdrawn", handoff.control_once(
            dict(request=5, args=dict(operation="status", reference=other)), emit))
        emit.assert_called_once()
        handoff.update(first, "declined")
        handoff.advance(emit)
        self.assertEqual(token, handoff.pending.token)
        self.assertEqual("Final only", emit.call_args.kwargs["goal"])
        self.assertFalse(handoff.queue)

    def test_running_revision_needs_phone_review_and_is_not_a_second_proposal(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.propose(dict(goal="Find quotes", target="desktop"), emit)
        token = handoff.pending.token
        handoff.update(token, "submitted")
        self.assertIsNone(handoff.control_once(
            dict(request=1, args=dict(operation="revise", goal="Only the latest signed quote")), emit))
        receipts, reply = queue.Queue(), Mock()
        receipts.put((emit.call_args.kwargs["control_id"], "replace_review"))
        handoff.resolve_controls(receipts, reply)
        reply.assert_called_once_with(1, "replace_review")
        self.assertEqual({token: "submitted"}, handoff.active)
        self.assertIsNone(handoff.pending)
        self.assertFalse(handoff.queue)
        self.assertIn("not submitted", handoff.update(token, "revision_refused"))
        self.assertIn("pending", handoff.update(token, "replanned"))
        self.assertIsNone(handoff.update(token, "replanned"))
        handoff.update(token, "answered")
        self.assertIsNone(handoff.update(token, "replanned"))
        self.assertFalse(handoff.active)

    def test_controls_require_explicit_opt_in_and_cannot_be_used_in_meetings(self):
        for mode, controls in [("voice", True), ("meeting", True), ("voice", False)]:
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(return_value={"thread": {"id": "voice"}})
            server._write = Mock()
            server.negotiate(OFFER, "isolated", meeting=mode == "meeting", display=True, tasks=True, controls=controls)
            allowed = mode == "voice" and controls
            thread = server._request.call_args_list[0].args[1]
            self.assertEqual(allowed, "galaxyssi_desktop_task" in [t["name"] for t in thread.get("dynamicTools", [])])
            for owner in ("other", "voice"):
                server._handle_event({"method": "item/tool/call", "id": 4, "params": {
                    "threadId": owner, "tool": "galaxyssi_desktop_task", "arguments": {"operation": "status"}}})
                self.assertEqual(owner == "voice" and allowed, not server.signals.empty())

    def test_desktop_controls_follow_the_queued_proposal_and_never_guess_between_tasks(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        handoff.propose({"goal": "Mail", "target": "desktop"}, emit)
        first, mail = handoff.last_reference, emit.call_args.kwargs["proposal_id"]
        handoff.propose({"goal": "File", "target": "desktop"}, emit)
        second = handoff.last_reference
        def query(n, **kwargs):
            return handoff.control_once({"request": n, "args": {"operation": "status", **kwargs}}, emit)
        self.assertEqual("ambiguous", query(1))
        self.assertEqual("queued", query(2, reference=second))
        self.assertEqual("unknown", query(4, reference=mail))
        self.assertEqual("unknown", query(5, reference=first, goal="replace"))
        emit.assert_called_once()
        self.assertIsNone(query(3, reference=first))
        receipts, respond = queue.Queue(), Mock()
        receipts.put((emit.call_args.kwargs["control_id"], "reply_stored"))
        handoff.resolve_controls(receipts, respond)
        respond.assert_called_once_with(3, "reply_stored")
        handoff.update(mail, "submitted")
        handoff.advance(emit)
        file = emit.call_args.kwargs["proposal_id"]
        handoff.update(file, "submitted")
        handoff.update(mail, "answered")
        self.assertIsNone(query(6, reference=first, operation="replay"))
        replay = emit.call_args.kwargs
        self.assertEqual(mail, replay["proposal_id"])
        self.assertIsNone(query(7, reference=second, operation="stop"))
        stop = emit.call_args.kwargs
        self.assertEqual(file, stop["proposal_id"])
        self.assertEqual("unknown", query(7, reference=second, operation="stop"))
        self.assertEqual(5, emit.call_count)
        receipts = queue.Queue()
        for token, code in [(stop, "stop_review"), (stop, "executing"), (replay, "stop_review")]:
            receipts.put((token["control_id"], code))
        results = []
        handoff.resolve_controls(receipts, lambda *row: results.append(row))
        self.assertEqual([(7, "stop_review"), (6, "unknown")], results)
        self.assertIn(file, handoff.active)
        for request, op in ((8, "stop"), (9, "status")):
            self.assertIsNone(query(request, reference=second, operation=op))
            receipts.put((emit.call_args.kwargs["control_id"], "stop_requested"))
            handoff.resolve_controls(receipts, lambda *row: results.append(row))
            self.assertEqual((request, "stop_requested"), results[-1])
            self.assertIn(file, handoff.active)

    def test_unconfirmed_publish_is_correlated_without_resubmitting_or_blocking_others(self):
        h = VoiceAgentHandoff(False)
        emit = Mock(side_effect=[TimeoutError("private transport details"), True, True])
        goal = {"target": "desktop", "goal": "First"}
        self.assertEqual(ProposalStatus.UNCONFIRMED, h.propose(goal, emit))
        first = emit.call_args.kwargs["proposal_id"]
        ref = h.last_reference
        self.assertEqual(first, h.references[ref])
        self.assertIn(first, h.issued)
        self.assertEqual(ProposalStatus.UNAVAILABLE, h.propose(goal, emit))
        self.assertEqual(ProposalStatus.SENT, h.propose(dict(goal, goal="Second"), emit))
        second = h.pending
        self.assertIsNone(h.control_once({"request": 2, "args": {"operation": "status", "reference": ref}}, emit))
        self.assertEqual(first, emit.call_args.kwargs["proposal_id"])
        self.assertNotIn("goal", emit.call_args.kwargs)
        h.update(first, "submitted")
        self.assertIs(second, h.pending)
        self.assertNotIn(first, h.unconfirmed)
        self.assertTrue(h.update(first, "answered"))
        self.assertIsNone(h.update(first, "answered"))
        self.assertIs(second, h.pending)
        self.assertEqual(["task_proposal", "task_proposal", "task_control"], [r.args[0] for r in emit.call_args_list])

    def test_worker_survives_an_uncertain_proposal_and_preserves_reference(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server = fixture.server
        server.signals.put(("sdp", {"sdp": "answer"}))
        replies = queue.Queue()
        server.proposal_receipt.side_effect = lambda *row: replies.put(row)

        def publish(event):
            fixture.events.put(event)
            if event.get("goal") == "First":
                raise TimeoutError("private error")
            return True

        def send(op, **fields):
            fixture.calls.receive("phone", "binding", {"op": op, "session_id": "1"*32, **fields},
                                  publish, lambda: True)

        send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True)
        self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
        for request, goal, outcome in ((1, "First", ProposalStatus.UNCONFIRMED), (2, "Second", ProposalStatus.SENT)):
            server.signals.put(("task", {"request": request, "args": {"goal": goal, "target": "desktop"}}))
            self.assertEqual(goal, fixture.events.get(timeout=2)["goal"])
            number, status, reference = replies.get(timeout=2)
            self.assertEqual((request, outcome), (number, status))
            self.assertTrue(reference)
        send("stop")
        self.assertTrue(fixture.done.wait(2))

    def test_transient_control_failure_only_retries_the_read_only_probe(self):
        h = VoiceAgentHandoff(False)
        emit, respond, receipts = Mock(return_value=True), Mock(), queue.Queue()
        h.propose({"target": "desktop", "goal": "Only once"}, emit)
        h.update(emit.call_args.kwargs["proposal_id"], "submitted")
        emit.side_effect = [TimeoutError(), False, ConnectionError()]
        with patch("voice_agent_handoff.time.monotonic", return_value=10) as now:
            self.assertIsNone(h.control_once({"request": 1, "args": {"operation": "stop"}}, emit))
            stop = emit.call_args.kwargs["control_id"]
            self.assertIsNone(h.control_once({"request": 2, "args": {"operation": "status"}}, emit))
            now.return_value = 14
            h.resolve_controls(receipts, respond, emit)
            receipts.put((stop, "stop_requested"))
            h.resolve_controls(receipts, respond, emit)
            now.return_value = 18
            h.resolve_controls(receipts, respond, emit)
        self.assertEqual(["stop", "status", "status"], [r.kwargs["operation"] for r in emit.call_args_list[1:]])
        self.assertEqual([(1, "stop_requested"), (2, "unknown")], [r.args for r in respond.call_args_list])
        self.assertFalse(h.controls)

    def test_one_read_only_status_retry_can_use_either_receipt_without_reexecuting(self):
        for newest_first in (False, True):
            h = VoiceAgentHandoff(False)
            emit, respond, receipts = Mock(return_value=True), Mock(), queue.Queue()
            h.propose({"goal": "private goal", "target": "desktop"}, emit)
            token = emit.call_args.kwargs["proposal_id"]
            h.update(token, "submitted")
            with patch("voice_agent_handoff.time.monotonic", return_value=100) as now:
                self.assertIsNone(h.control_once({"request": 9, "args": {"operation": "status"}}, emit))
                original = emit.call_args.kwargs["control_id"]
                now.return_value = 103.9
                h.resolve_controls(receipts, respond, emit)
                self.assertEqual(2, emit.call_count)
                now.return_value = 104
                h.resolve_controls(receipts, respond, emit)
                retry = emit.call_args.kwargs["control_id"]
                self.assertNotEqual(original, retry)
                emit.assert_called_with("task_control", proposal_id=token, control_id=retry, operation="status")
                now.return_value = 105
                h.resolve_controls(receipts, respond, emit)
                ids = [retry, original] if newest_first else [original, retry]
                receipts.put((ids[0], "executing"))
                receipts.put((ids[1], "sent"))
                h.resolve_controls(receipts, respond, emit)
                now.return_value = 109
                h.resolve_controls(receipts, respond, emit)
                respond.assert_called_once_with(9, "executing")
                self.assertEqual(3, emit.call_count)
                self.assertFalse(h.controls)

    def test_lost_control_receipts_never_duplicate_effects_or_extend_deadline(self):
        h = VoiceAgentHandoff(False)
        emit, respond, receipts = Mock(return_value=True), Mock(), queue.Queue()
        h.propose({"goal": "private goal", "target": "desktop"}, emit)
        h.update(emit.call_args.kwargs["proposal_id"], "submitted")
        with patch("voice_agent_handoff.time.monotonic", return_value=0) as now:
            for i, op in enumerate(("stop", "replay", "revise", "status")):
                args = {"operation": op}
                if op == "revise":
                    args["goal"] = "corrected goal"
                self.assertIsNone(h.control_once({"request": i, "args": args}, emit))
            now.return_value = 5
            emit.return_value = False
            h.resolve_controls(receipts, respond, emit)
            now.return_value = 6
            h.resolve_controls(receipts, respond, emit)
            now.return_value = 8
            receipts.put((emit.call_args.kwargs["control_id"], "executing"))
            h.resolve_controls(receipts, respond, emit)
        self.assertEqual(["stop", "replay", "revise", "status", "status"],
                         [row.kwargs["operation"] for row in emit.call_args_list[1:]])
        self.assertEqual([(n, "unknown") for n in range(4)], sorted(row.args for row in respond.call_args_list))
        self.assertFalse(h.controls)

    def test_withdrawn_and_unsent_expiry_survive_reconnect_without_contacting_phone(self):
        h = VoiceAgentHandoff(True)
        emit = Mock(return_value=True)
        refs = []
        with patch("voice_agent_handoff.time.monotonic", return_value=0) as now:
            for name in ("sent", "withdraw", "expire"):
                h.propose({"target": "desktop", "goal": name}, emit)
                refs.append(h.last_reference)
            def ask(ref, op, request):
                return h.control_once({"request": request, "args": {"operation": op, "reference": ref}}, emit)
            self.assertEqual("withdrawn", ask(refs[1], "stop", 1))
            now.return_value = 91
            notice = h.advance(emit)
            self.assertIn("未发送", notice)
            self.assertIn("未能确认", notice)
            self.assertEqual("withdrawn", ask(refs[1], "status", 2))
            self.assertEqual("queue_expired", ask(refs[2], "status", 3))
            self.assertIsNone(h.advance(emit))
            emit.assert_called_once()
            self.assertIsNone(ask(refs[0], "status", 4))
            self.assertEqual("status", emit.call_args.kwargs["operation"])

    def test_local_withdrawal_does_not_need_a_free_phone_control_slot(self):
        handoff, emit = VoiceAgentHandoff(False), Mock(return_value=True)
        handoff.propose({"target": "desktop", "goal": "First"}, emit)
        first = handoff.last_reference
        handoff.propose({"target": "desktop", "goal": "Second"}, emit)
        second = handoff.last_reference
        for request in range(4):
            self.assertIsNone(handoff.control_once({"request": request,
                "args": {"operation": "status", "reference": first}}, emit))
        self.assertEqual("withdrawn", handoff.control_once({"request": 4,
            "args": {"operation": "stop", "reference": second}}, emit))
        self.assertFalse(handoff.queue)
        self.assertEqual(5, emit.call_count)

    def test_control_timeout_and_late_receipt_do_not_reissue_the_task(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        handoff.propose({"goal": "Inspect", "target": "desktop"}, emit)
        handoff.update(emit.call_args.kwargs["proposal_id"], "submitted")
        event = {"request": 1, "call_id": "stop", "args": {"operation": "stop"}}
        with patch("voice_agent_handoff.time.monotonic", return_value=1):
            self.assertIsNone(handoff.control_once(event, emit))
        receipts, respond = queue.Queue(), Mock()
        with patch("voice_agent_handoff.time.monotonic", return_value=10):
            handoff.resolve_controls(receipts, respond)
            receipts.put((emit.call_args.kwargs["control_id"], "stop_review"))
            handoff.resolve_controls(receipts, respond)
            self.assertEqual("unknown", handoff.control_once(dict(event, request=2), emit))
        respond.assert_called_once_with(1, "unknown")
        self.assertEqual(2, emit.call_count)

    def test_control_receipt_requires_this_call_and_pair_and_forwards_only_a_state(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server = fixture.server
        server.signals.put(("sdp", {"sdp": "answer"}))
        def send(op, binding="binding", session="1"*32, **fields):
            fixture.calls.receive("phone", binding, {"op": op, "session_id": session, **fields},
                                  lambda msg: fixture.events.put(msg) or True, lambda: True)
        send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True)
        self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
        server.signals.put(("task", {"request": 1, "args": {"target": "desktop", "goal": "File"}}))
        proposal = fixture.events.get(timeout=2)
        results = queue.Queue()
        server.control_receipt.side_effect = lambda *row: results.put(row)
        server.signals.put(("control", {"request": 2, "args": {"operation": "stop"}}))
        cmd = fixture.events.get(timeout=2)
        self.assertEqual(proposal["proposal_id"], cmd["proposal_id"])
        self.assertEqual("task_control", cmd["op"])
        self.assertNotIn("mail_status_v1", cmd)
        for overrides in [{"binding": "other"}, {"session": "2"*32}, {"state": "private body"}, {"state": "stop_review"}]:
            send("task_control_receipt", **dict({"control_id": cmd["control_id"], "state": "reply"}, **overrides))
        self.assertEqual((2, "stop_review"), results.get(timeout=2))
        send("stop")
        self.assertTrue(fixture.done.wait(2))
        server.control_receipt.assert_called_once_with(2, "stop_review")

    def test_mail_status_is_negotiated_per_query_and_only_for_the_paired_call(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server = fixture.server
        server.signals.put(("sdp", {"sdp": "answer"}))
        results = queue.Queue()
        server.control_receipt.side_effect = lambda *row: results.put(row)

        def send(op, binding="binding", session="1"*32, **fields):
            fixture.calls.receive("phone", binding, {"op": op, "session_id": session, **fields},
                                  lambda msg: fixture.events.put(msg) or True, lambda: True)

        send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True, language="zh")
        self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
        server.signals.put(("task", {"request": 1, "args": {"target": "desktop", "goal": "Inbox"}}))
        token = fixture.events.get(timeout=2)["proposal_id"]
        send("task_progress", proposal_id=token, status="submitted", mail_issue="mail_login_required")
        states = ("mail_confirming", "mail_no_decision", "mail_unclear", "mail_connection_unverified",
                  "mail_tool_unavailable", "project_queued", "project_active", "project_occupied",
                  "mail_interaction_required", "mail_login_required", "partial_reply", "approval",
                  "desktop_queued", "desktop_input", "last_running", "last_unverified",
                  "reply_files_pending", "reply_files_some", "reply_files_all", "partial_reply_files_all")
        for n, state in enumerate(states, 2):
            server.signals.put(("control", {"request": n, "call_id": f"query-{n}", "turn_id": f"turn-{n}",
                                            "args": {"operation": "status"}}))
            cmd = fixture.events.get(timeout=2)
            self.assertEqual("task_control", cmd["op"])
            self.assertEqual(token, cmd["proposal_id"])
            self.assertIs(True, cmd["mail_status_v1"])
            self.assertIs(True, cmd["project_status_v1"])
            self.assertIs(True, cmd["partial_reply_v1"])
            self.assertIs(True, cmd["file_status_v1"])
            self.assertIs(True, cmd["status_probe_v1"])
            key = cmd["control_id"]
            send("task_control_receipt", binding="other", control_id=key, state="mail_declined")
            send("task_control_receipt", session="2"*32, control_id=key, state="mail_expired")
            send("task_control_receipt", control_id=key, state="private body")
            send("task_control_receipt", control_id=key, state=state, text="private body")
            self.assertEqual((n, state), results.get(timeout=2))
        announced = threading.Event()
        server.announce.side_effect = lambda *_: announced.set()
        send("task_progress", binding="other", proposal_id=token, status="stopped", mail_issue="mail_login_required")
        for issue in ("mail_no_decision", "mail_no_decision", "mail_login_required"):
            send("task_progress", proposal_id=token, status="stopped", mail_issue=issue, text="private body")
        self.assertTrue(announced.wait(3))
        send("stop")
        self.assertTrue(fixture.done.wait(2))
        self.assertEqual(len(states), server.control_receipt.call_count)
        server.announce.assert_called_once_with("手机未能完成语音确认，没有发起邮件查询。")

    def test_mail_outcome_never_reads_free_text_or_promotes_an_uncertain_stop(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        call = Call("1"*32, "binding", handoff=VoiceAgentHandoff(False), controls=True)
        fixture.calls.calls["phone"] = call
        for status, issue, expected in (
            ("stopped", "private email body", "The task stopped."),
            ("stopped", ["mail_login_required"], "The task stopped."),
            ("stopped", "mail_confirming", "The task stopped."),
            ("stopped", "mail_login_required", "The mail service requires sign-in"),
            ("stopped", "mail_tool_unavailable", "No inbox tool was available"),
            ("stopped", "mail_offline_voice_missing", "No offline voice was available"),
            ("stopped", "mail_readout_restricted", "This conversation doesn't allow the spoken check"),
            ("stopped", "mail_answer_unavailable", "The phone couldn't start listening"),
            ("stopped", "mail_scope_partial", "Only some messages could be checked."),
            ("stopped", "mail_clue_ambiguous", "The previews mention several documents."),
            ("stopped", "mail_clue_missing", "No file name or reference appeared"),
            ("unconfirmed", "mail_login_required", "Desktop outcome unconfirmed."),
            ("unconfirmed", "mail_read_unverified", "The computer couldn't verify the mail results."),
        ):
            emit = Mock(return_value=True)
            self.assertTrue(call.handoff.propose({"target": "desktop", "goal": "Inbox"}, emit))
            token = emit.call_args.kwargs["proposal_id"]
            call.handoff.update(token, "submitted")
            fixture.calls.receive("phone", "binding", {"op": "task_progress", "session_id": "1"*32,
                "proposal_id": token, "status": status, "mail_issue": issue}, Mock(), lambda: True)
            speech = call.progress_speech()
            self.assertTrue(speech.startswith(expected), speech)
            self.assertNotIn("private", speech)
            self.assertNotIn(token, call.handoff.active)

    def test_terminal_failure_before_submission_cannot_revive_or_block_a_different_task(self):
        for status in ("mail_no_decision", "stopped", "unconfirmed"):
            with self.subTest(status=status):
                call = Call("session", "phone", handoff=VoiceAgentHandoff(False))
                emit = Mock(return_value=True)
                handoff = call.handoff
                handoff.propose({"target": "desktop", "goal": "Inbox"}, emit)
                first = emit.call_args.kwargs["proposal_id"]
                handoff.propose({"target": "desktop", "goal": "File"}, emit)
                second = handoff.references[handoff.last_reference]
                self.assertIsNone(handoff.update(second, status))
                self.assertEqual(first, handoff.pending.token)
                for early in ("answered", status, "submitted", "waiting", status):
                    call.enqueue_progress(first, early, False)
                self.assertTrue(call.progress_speech())
                self.assertFalse(handoff.active)
                self.assertIsNone(handoff.pending)
                self.assertTrue(handoff.needs_advance())
                self.assertIsNone(handoff.advance(emit))
                self.assertEqual(second, handoff.pending.token)
                self.assertIsNone(handoff.update(first, "submitted"))
                self.assertIsNone(handoff.update(second, "submitted"))
                self.assertEqual({second}, set(handoff.active))
                self.assertEqual(2, emit.call_count)

    def test_independent_proposals_queue_only_reviews_then_finish_in_reverse_order(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        email = {"request": 1, "turn_id": "one", "call_id": "mail",
                 "args": {"goal": "Summarize today's mail", "target": "desktop", "needs_display": True}}
        timer = {"request": 2, "turn_id": "one", "call_id": "timer",
                 "args": {"goal": "设置30秒倒计时", "target": "phone", "needs_display": False}}
        self.assertIs(ProposalStatus.SENT, handoff.propose_once(email, emit))
        mail_token = emit.call_args.kwargs["proposal_id"]
        self.assertIs(ProposalStatus.QUEUED, handoff.propose_once(timer, emit))
        self.assertFalse(handoff.propose_once(dict(timer, request=3, call_id="timer-replay"), emit))
        self.assertFalse(handoff.propose_once(dict(timer, request=4, turn_id="", call_id="other"), emit))
        timer["args"]["goal"] = "changed after admission"
        handoff.update("unrelated", "declined")
        self.assertIsNone(handoff.advance(emit))
        emit.assert_called_once()
        handoff.update(mail_token, "submitted")
        self.assertTrue(handoff.needs_advance())
        self.assertIsNone(handoff.advance(emit))
        token = emit.call_args.kwargs["proposal_id"]
        self.assertNotEqual(mail_token, token)
        emit.assert_called_with("task_proposal", proposal_id=token, goal="设置30秒倒计时",
                                target="phone", needs_display=False)
        handoff.update(mail_token, "declined")
        handoff.update(token, "submitted")
        self.assertEqual({mail_token, token}, set(handoff.active))
        self.assertTrue(handoff.update(token, "answered"))
        self.assertIsNone(handoff.update(token, "answered"))
        self.assertTrue(handoff.update(mail_token, "answered"))
        self.assertFalse(handoff.active)
        self.assertEqual(2, emit.call_count)

    def test_decline_releases_only_matching_review_and_lost_send_is_never_retried(self):
        handoff = VoiceAgentHandoff(True)
        emit = Mock(side_effect=[True, False, True])
        for request in range(3):
            self.assertTrue(handoff.propose_once({"request": request, "args": {
                "goal": f"Private {request}", "target": "desktop"}}, emit))
        first = emit.call_args.kwargs["proposal_id"]
        handoff.update(first, "declined")
        self.assertNotIn("Private", handoff.advance(emit))
        self.assertIsNone(handoff.advance(emit))
        self.assertEqual(["Private 0", "Private 1", "Private 2"],
                         [call.kwargs["goal"] for call in emit.call_args_list])
        handoff.update(first, "submitted")
        self.assertFalse(handoff.active)
        self.assertFalse(handoff.needs_advance())

    def test_review_capacity_and_expiry_cannot_resurrect_an_old_instruction(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        with patch("voice_agent_handoff.time.monotonic", return_value=10):
            for n in range(9):
                accepted = handoff.propose({"goal": f"task {n}", "target": "phone"}, emit)
                self.assertEqual(n < 8, bool(accepted))
            self.assertFalse(handoff.needs_advance())
            old = emit.call_args.kwargs["proposal_id"]
        with patch("voice_agent_handoff.time.monotonic", return_value=101):
            self.assertTrue(handoff.needs_advance())
            self.assertIn("Could not confirm", handoff.advance(emit))
            handoff.update(old, "submitted")
            self.assertFalse(handoff.active)
            self.assertIsNone(handoff.advance(emit))
            emit.assert_called_once()
            self.assertIs(ProposalStatus.SENT, handoff.propose({"goal": "new", "target": "phone"}, emit))

    def test_ordinary_handoff_does_not_ask_for_phone_confirmation_or_claim_success(self):
        from voice_agent_handoff import TASK_PROMPT, TASK_INSTRUCTIONS

        server = VoiceServer("codex", {}, Mock())
        server._write_server_response = Mock()
        server.proposal_receipt(1, ProposalStatus.SENT)
        response = server._write_server_response.call_args.args[1]["contentItems"][0]["text"]
        self.assertIn("Not proof of execution", response)
        self.assertIn("Do not request handoff confirmation", response)
        self.assertNotIn("Ask the caller to review", TASK_PROMPT)
        self.assertIn("Never ask for a second confirmation", TASK_INSTRUCTIONS)

    def test_queued_tool_receipt_is_not_a_delivery_or_execution_receipt(self):
        server = VoiceServer("codex", {}, Mock())
        server._write_server_response = Mock()
        server.proposal_receipt(1, ProposalStatus.QUEUED)
        result = server._write_server_response.call_args.args[1]
        self.assertIs(result["success"], True)
        self.assertIn("Not yet sent or executed", result["contentItems"][0]["text"])
        server.proposal_receipt(2, ProposalStatus.UNAVAILABLE)
        self.assertIs(server._write_server_response.call_args.args[1]["success"], False)
        server.proposal_receipt(3, ProposalStatus.UNCONFIRMED, "original")
        result = server._write_server_response.call_args.args[1]
        self.assertFalse(result["success"])
        self.assertIn("Do not resubmit", result["contentItems"][0]["text"])
        self.assertIn("original", result["contentItems"][0]["text"])

    def test_call_worker_does_not_deliver_queued_work_after_stop_or_revocation(self):
        for outcome in ("submitted", "declined", "stop", "revoked"):
            with self.subTest(outcome=outcome):
                fixture = voice_fixture.VoiceTests()
                fixture.setUp()
                self.addCleanup(fixture.doCleanups)
                server = fixture.server
                receipts = queue.Queue()
                server.proposal_receipt.side_effect = lambda request, status: receipts.put((request, status))
                server.signals.put(("sdp", {"sdp": "answer"}))
                def send(op, **fields):
                    fixture.calls.receive("phone", "binding", {"op": op, "session_id": "1"*32, **fields},
                        lambda msg: fixture.events.put(msg) or True, lambda: fixture.authorized)
                send("start", sdp=OFFER, agent_tasks=True, display_text=True)
                self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
                for request, target in enumerate(("desktop", "phone")):
                    server.signals.put(("task", {"request": request, "turn_id": "one", "call_id": target,
                        "args": {"target": target, "goal": "Mail" if request == 0 else "设置30秒倒计时"}}))
                first = fixture.events.get(timeout=2)
                self.assertEqual((0, ProposalStatus.SENT), receipts.get(timeout=2))
                self.assertEqual((1, ProposalStatus.QUEUED), receipts.get(timeout=2))
                self.assertTrue(fixture.events.empty())
                if outcome == "stop":
                    send("stop")
                else:
                    fixture.authorized = outcome != "revoked"
                    send("task_progress", proposal_id=first["proposal_id"],
                         status=outcome if fixture.authorized else "submitted")
                    if fixture.authorized:
                        next_review = fixture.events.get(timeout=2)
                        self.assertEqual("phone", next_review["target"])
                        self.assertNotEqual(first["proposal_id"], next_review["proposal_id"])
                        send("stop")
                self.assertTrue(fixture.done.wait(2))
                self.assertTrue(fixture.events.empty())
                server.announce.assert_not_called()

    def test_already_received_withdrawal_wins_over_simultaneous_slot_release(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        server = fixture.server
        results = queue.Queue()
        server.control_receipt.side_effect = lambda *args: results.put(args)

        def send(op, **fields):
            fixture.calls.receive("phone", "binding", {"op": op, "session_id": "1"*32, **fields},
                lambda msg: fixture.events.put(msg) or True, lambda: fixture.authorized)

        def proposed(request, state, reference):
            if state == ProposalStatus.QUEUED:
                # Both inputs arrive before the worker returns to dispatch the next draft.
                server.signals.put(("control", {"request": 3,
                    "args": {"operation": "stop", "reference": reference}}))
                send("task_progress", proposal_id=first["proposal_id"], status="submitted")

        server.proposal_receipt.side_effect = proposed
        server.signals.put(("sdp", {"sdp": "answer"}))
        send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True)
        try:
            self.assertEqual("answer", fixture.events.get(timeout=2)["op"])
            server.signals.put(("task", {"request": 1, "args": {"target": "desktop", "goal": "First"}}))
            first = fixture.events.get(timeout=2)
            server.signals.put(("task", {"request": 2, "args": {"target": "desktop", "goal": "Second"}}))
            self.assertEqual((3, "withdrawn"), results.get(timeout=2))
        finally:
            send("stop")
        self.assertTrue(fixture.done.wait(2))
        self.assertTrue(fixture.events.empty())

    def test_interleaved_tasks_finish_independently_and_each_notice_is_single_use(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        tokens = []
        for request, target in enumerate(("desktop", "phone")):
            event = {"request": request, "turn_id": "same-turn", "call_id": target,
                     "args": {"target": target, "goal": "Show device time"}}
            self.assertTrue(handoff.propose_once(event, emit))
            token = emit.call_args.kwargs["proposal_id"]
            tokens.append(token)
            self.assertIsNone(handoff.update(token, "submitted"))
            self.assertFalse(handoff.propose_once(event, emit))
        first, second = tokens
        self.assertNotEqual(first, second)
        self.assertTrue(handoff.update(second, "answered"))
        self.assertIsNone(handoff.update(second, "answered"))
        self.assertEqual({first: "submitted"}, handoff.active)
        self.assertTrue(handoff.update(first, "waiting"))
        self.assertIsNone(handoff.update(first, "waiting"))
        self.assertTrue(handoff.update(first, "stopped"))
        self.assertIsNone(handoff.update(first, "answered"))
        self.assertFalse(handoff.active)

    def test_redelivery_after_decline_cannot_reopen_but_new_turn_can_repeat(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=True)
        event = {"request": 7, "call_id": "tool1", "turn_id": "turn1",
                 "args": {"target": "phone", "goal": "Start a 30 second timer"}}
        self.assertTrue(handoff.propose_once(event, emit))
        handoff.update(emit.call_args.kwargs["proposal_id"], "declined")
        self.assertFalse(handoff.propose_once(event, emit))
        self.assertFalse(handoff.propose_once(dict(event, request=8), emit))
        self.assertFalse(handoff.propose_once(dict(event, request=9, call_id="tool2"), emit))
        self.assertTrue(handoff.propose_once(dict(event, request=10, call_id="tool3", turn_id="turn2"), emit))
        self.assertEqual(2, emit.call_count)

    def test_unverified_send_is_not_retried_under_a_fresh_token(self):
        handoff = VoiceAgentHandoff(False)
        emit = Mock(return_value=False)
        event = {"request": 1, "args": {"target": "desktop", "goal": "Find the quote"}}
        self.assertFalse(handoff.propose_once(event, emit))
        self.assertFalse(handoff.propose_once(event, emit))
        self.assertFalse(handoff.propose_once(dict(event, call_id=[]), emit))
        emit.assert_called_once()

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
        server.proposal_receipt.assert_called_once_with(22, ProposalStatus.SENT)
        server.announce.assert_called_once_with("A task reply is available in chat.")

    def test_progress_delivery_receipts_are_opt_in_per_call(self):
        for supported, resume in ((False, True), (True, False), (True, True)):
            fixture = voice_fixture.VoiceTests()
            fixture.setUp()
            self.addCleanup(fixture.doCleanups)
            fixture.server.signals.put(("sdp", {"sdp": "answer"}))
            def send(op, **fields):
                fixture.calls.receive("phone", "binding", {"session_id": "1"*32, "op": op, **fields},
                                      lambda msg: fixture.events.put(msg) or True, lambda: True)
            send("start", sdp=OFFER, agent_tasks=True, display_text=True, task_control_v1=True,
                 progress_receipts_v1=supported, progress_resume_v1=resume)
            answer = fixture.events.get(timeout=2)
            self.assertEqual("answer", answer["op"])
            self.assertEqual(supported, answer.get("progress_receipts_v1") is True)
            self.assertEqual(supported and resume, answer.get("progress_resume_v1") is True)
            send("stop")
            self.assertTrue(fixture.done.wait(2))

    def test_disposition_retry_releases_only_the_matching_proposal_once(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        for state in ("declined", "routine_saved"):
            handoff = VoiceAgentHandoff(False)
            call = Call("1"*32, "binding", handoff=handoff, controls=True, progress_receipts=True)
            fixture.calls.calls["phone"] = call
            emit, publish = Mock(return_value=True), Mock(return_value=True)
            handoff.propose({"target": "phone", "goal": "First"}, emit)
            token = emit.call_args.kwargs["proposal_id"]
            handoff.propose({"target": "desktop", "goal": "Second"}, emit)
            frame = {"op": "task_progress", "session_id": call.key, "proposal_id": token,
                     "status": state, "progress_id": "a"*32}
            fixture.calls.receive("phone", "binding", frame, publish, lambda: True)
            publish.assert_not_called()
            self.assertTrue(call.updates.empty())
            call.progress_resume = True
            fixture.calls.receive("phone", "binding", frame, publish, lambda: True)
            self.assertEqual(state != "declined", bool(call.progress_speech()))
            handoff.advance(emit)
            pending = handoff.pending
            self.assertNotEqual(token, pending.token)
            fixture.calls.receive("phone", "binding", frame, publish, lambda: True)
            self.assertEqual(2, publish.call_count)
            self.assertEqual("", call.progress_speech())
            self.assertIs(pending, handoff.pending)
            self.assertEqual(2, emit.call_count)

    def test_task_receipts_require_negotiation_admission_and_current_authority(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        call = Call("1"*32, "binding", handoff=VoiceAgentHandoff(True), controls=True, progress_receipts=True)
        fixture.calls.calls["phone"] = call
        emit, publish = Mock(return_value=True), Mock(return_value=True)
        call.handoff.propose({"target": "desktop", "goal": "Inbox"}, emit)
        token = emit.call_args.kwargs["proposal_id"]

        def send(state, uid, binding="binding", authorized=True, **extra):
            fixture.calls.receive("phone", binding, {"op": "task_progress", "session_id": call.key,
                "proposal_id": token, "status": state, "progress_id": uid, **extra}, publish, lambda: authorized)

        send("submitted", "a"*32, authorized=False)
        send("submitted", "a"*32, binding="stale")
        send("submitted", "untrusted")
        send("waiting", "a"*32)
        send("answered", "b"*32)
        publish.assert_not_called()
        self.assertTrue(call.updates.empty())
        send("submitted", "a"*32)
        send("submitted", "a"*32)
        send("answered", "a"*32)
        self.assertEqual(2, publish.call_count)
        self.assertEqual(1, call.updates.qsize())
        send("stopped", "b"*32, mail_issue="mail_unclear", text="private")
        self.assertEqual("没听清你的答复，没有发起邮件查询。", call.progress_speech())
        send("stopped", "b"*32, mail_issue="mail_unclear")
        publish.assert_called_with({"type": "codex_voice_event", "session_id": call.key,
                                    "op": "task_progress_ack", "proposal_id": token, "progress_id": "b"*32})
        self.assertEqual("", call.progress_speech())
        self.assertFalse(call.submitted_progress)

    def test_project_late_receipt_replaces_uncertainty_but_not_cancellation(self):
        for outcome in ("local", "chat", "stopped", "stopped_local"):
            with self.subTest(outcome=outcome):
                call = Call("session", "phone", handoff=VoiceAgentHandoff(False),
                            project_chat="a" * 64, progress_receipts=True)
                emit = Mock(return_value=True)
                call.handoff.propose({"target": "desktop", "goal": "Continue the fix"}, emit)
                token = emit.call_args.kwargs["proposal_id"]
                self.assertTrue(call.enqueue_progress(token, "submitted", False, "start"))
                self.assertTrue(call.enqueue_progress(token, "unconfirmed", False, "lost"))
                self.assertFalse(call.submitted_progress)
                self.assertFalse(call.enqueue_progress("other", "answered", False, "another"))
                if outcome.startswith("stopped"):
                    local = outcome == "stopped_local"
                    self.assertTrue(call.enqueue_progress(token, "stopped", local, "cancel"))
                    self.assertTrue(call.enqueue_progress(token, "unconfirmed", False, "stale"))
                    self.assertFalse(call.enqueue_progress(token, "answered", False, "late"))
                    self.assertEqual("" if local else "The task stopped. Check the chat for details.",
                                     call.progress_speech())
                    self.assertFalse(call.uncertain_progress)
                    self.assertEqual("", call.progress_speech())
                    continue
                self.assertTrue(call.enqueue_progress(token, "answered", outcome == "local", "late"))
                self.assertTrue(call.enqueue_progress(token, "answered", outcome == "local", "late"))
                self.assertEqual("" if outcome == "local" else "A task reply is available in chat.",
                                 call.progress_speech())
                self.assertFalse(call.uncertain_progress)
                self.assertFalse(call.handoff.active)
                self.assertEqual("", call.progress_speech())

    def test_queued_or_failed_delivery_never_owns_a_phone_receipt(self):
        fixture = voice_fixture.VoiceTests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        handoff = VoiceAgentHandoff(False)
        call = Call("1"*32, "binding", handoff=handoff, progress_receipts=True)
        fixture.calls.calls["phone"] = call
        emit, publish = Mock(return_value=True), Mock(return_value=True)
        handoff.propose({"target": "desktop", "goal": "First"}, emit)
        first = emit.call_args.kwargs["proposal_id"]
        handoff.propose({"target": "desktop", "goal": "Queued"}, emit)
        second = handoff.references[handoff.last_reference]
        def early(token):
            fixture.calls.receive("phone", "binding", {"op":"task_progress", "session_id":call.key,
                "proposal_id":token, "status":"submitted", "progress_id":"a"*32}, publish, lambda: True)
        early(second)
        self.assertEqual({first}, handoff.issued)
        self.assertFalse(call.submitted_progress)
        self.assertTrue(call.updates.empty())
        publish.assert_not_called()
        handoff.update(first, "submitted")
        handoff.advance(Mock(return_value=False))
        early(second)
        self.assertEqual({first}, handoff.issued)
        publish.assert_not_called()
        early(first)
        publish.assert_called_once()

    def test_no_late_reopening_after_receipt_and_status_eviction(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False), progress_receipts=True)
        for index, outcome in enumerate(("stopped", "answered", "declined", "mail_no_decision",
                                         "routine_saved", "unconfirmed")):
            token = "original-" + str(index)
            if outcome not in ("declined", "routine_saved"):
                self.assertTrue(call.enqueue_progress(token, "submitted", False, "initial-" + token))
            self.assertTrue(call.enqueue_progress(token, outcome, False, "final-" + token))
            call.progress_speech()
        for n in range(70):
            self.assertTrue(call.enqueue_progress(str(n), "submitted", False, f"s{n}"))
            self.assertTrue(call.enqueue_progress(str(n), "answered", True, f"a{n}"))
            call.progress_speech()
        for n in range(6):
            token = f"original-{n}"
            self.assertTrue(call.enqueue_progress(token, "submitted", False, "initial-" + token))
            self.assertTrue(call.enqueue_progress(token, "waiting", False))
            self.assertTrue(call.updates.empty())
        self.assertFalse(call.submitted_progress)
        self.assertFalse(call.enqueue_progress("original-0", "answered", False, "invalid"))
        self.assertTrue(call.enqueue_progress("original-1", "answered", False, "repeat"))
        self.assertTrue(call.updates.empty())

    def test_long_task_keeps_its_admission_after_recent_receipts_roll_over(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False), progress_receipts=True)
        self.assertTrue(call.enqueue_progress("long", "submitted", False, "original"))
        for index in range(70):
            self.assertTrue(call.enqueue_progress(str(index), "submitted", False, f"s{index}"))
            self.assertTrue(call.enqueue_progress(str(index), "answered", True, f"a{index}"))
            call.progress_speech()
        self.assertEqual({"long"}, call.submitted_progress)
        self.assertEqual(64, len(call.accepted_progress))
        self.assertTrue(call.enqueue_progress("long", "answered", True, "final"))
        self.assertFalse(call.submitted_progress)

    def test_full_progress_queue_must_not_ack_a_dropped_receipt(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False), progress_receipts=True)
        for n in range(call.updates.maxsize):
            call.enqueue_progress(str(n), "waiting", False)
        self.assertFalse(call.enqueue_progress("new", "submitted", False, "one"))
        self.assertNotIn("one", call.accepted_progress)
        call.progress_speech()
        self.assertTrue(call.enqueue_progress("new", "submitted", False, "one"))

    def test_duplicate_bursts_cannot_starve_another_turn_or_erase_state_changes(self):
        call = Call("call", "binding", handoff=VoiceAgentHandoff(False))
        emit = Mock(return_value=True)
        tokens = []
        for text in ("mail", "countdown"):
            call.handoff.propose({"target": "phone", "goal": text}, emit)
            tokens.append(emit.call_args.kwargs["proposal_id"])
            call.handoff.update(tokens[-1], "submitted")
        for _ in range(100):
            for token in tokens:
                call.enqueue_progress(token, "waiting", False)
        call.enqueue_progress(tokens[1], "answered", True)
        call.enqueue_progress(tokens[0], "answered", False)
        self.assertEqual(4, call.updates.qsize())
        self.assertEqual("A task reply is available in chat.", call.progress_speech())
        self.assertFalse(call.handoff.active)
        for n in range(100):
            call.enqueue_progress(str(n), "submitted", False)
            call.progress_speech()
        self.assertLessEqual(len(call.last_progress), call.updates.maxsize)

    def test_catch_up_consumes_all_tokens_without_stale_or_duplicate_speech(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False))
        for final in ("answered", "answered", "stopped"):
            emit = Mock(return_value=True)
            self.assertTrue(call.handoff.propose({"target": "phone", "goal": "Private goal"}, emit))
            token = emit.call_args.kwargs["proposal_id"]
            call.handoff.update(token, "submitted")
            for status in ("waiting", final, "waiting"):
                call.updates.put((token, status, False))
        self.assertEqual("A task reply is available in chat. The task stopped. Check the chat for details.",
                         call.progress_speech())
        self.assertEqual({}, call.handoff.active)
        self.assertEqual("", call.progress_speech())

    def test_uncertain_desktop_stop_does_not_announce_success_or_cancel_another_task(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False))
        tokens = []
        for goal in ("Read inbox", "Find report"):
            emit = Mock(return_value=True)
            self.assertTrue(call.handoff.propose({"target": "desktop", "goal": goal}, emit))
            token = emit.call_args.kwargs["proposal_id"]
            call.handoff.update(token, "submitted")
            tokens.append(token)
        for status in ("waiting", "unconfirmed", "stopped", "answered"):
            call.enqueue_progress(tokens[0], status, False)
        self.assertEqual("Desktop outcome unconfirmed. Check the original chat before repeating the action.",
                         call.progress_speech())
        self.assertEqual({tokens[1]}, set(call.handoff.active))

    def test_local_readout_consumes_only_the_matching_completed_notice(self):
        call = Call("session", "phone", handoff=VoiceAgentHandoff(False))
        for final, local in (("answered", True), ("stopped", True)):
            emit = Mock(return_value=True)
            self.assertTrue(call.handoff.propose({"target": "phone", "goal": "Private goal"}, emit))
            token = emit.call_args.kwargs["proposal_id"]
            call.handoff.update(token, "submitted")
            for status in ("waiting", final, final):
                call.updates.put((token, status, local))
        self.assertEqual("The task stopped. Check the chat for details.", call.progress_speech())
        self.assertEqual({}, call.handoff.active)

    def test_speech_rpc_failure_does_not_end_peer(self):
        server = VoiceServer("codex", {}, Mock())
        server.voice_thread = "thread"
        server._request = Mock(side_effect=TimeoutError)
        server.announce("Update")
        server._request.assert_called_once_with("thread/realtime/appendSpeech",
            {"threadId": "thread", "text": "Update"}, timeout=3)

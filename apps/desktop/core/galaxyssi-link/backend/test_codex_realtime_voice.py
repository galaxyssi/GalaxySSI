import queue
import threading
import time
import unittest
from unittest.mock import Mock, patch

from codex_realtime_voice import Call, VoiceCalls, VoiceServer
from voice_agent_handoff import VoiceAgentHandoff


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
        self.assertNotIn("model", thread.args[1])
        self.assertEqual(start.args[1]["model"], "gpt-live-1.2")
        self.assertEqual(start.args[1]["voice"], "juniper")
        self.assertEqual(start.args[1]["transport"], {"type":"webrtc", "sdp":OFFER})
        self.assertEqual(start.args[1]["version"], "v3")
        self.assertEqual(start.args[1]["outputModality"], "audio")
        self.assertFalse(start.args[1]["includeStartupContext"])
        for thread_id in ["other", "voice"]:
            server._handle_event({"method":"thread/realtime/sdp","params":{"threadId":thread_id, "sdp":"ok"}})
        self.assertEqual(server.signals.get_nowait()[1]["threadId"], "voice")
        self.assertTrue(server.signals.empty())

    def test_meetings_skip_voice_and_reconnected_calls_keep_juniper_even_on_model_fallback(self):
        history = [{"role": "user", "text": "Earlier dialogue"}]
        for options in ({"meeting": True}, {"history": history}, {"history": history, "prefer_live": False}):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
            server.negotiate(OFFER, "isolated", **options)
            start = server._request.call_args.args[1]
            if options.get("meeting") or not options.get("prefer_live", True):
                self.assertNotIn("model", start)
            if options.get("meeting"):
                self.assertNotIn("voice", start)
            else:
                self.assertEqual(start["voice"], "juniper")

    def test_rpc_rejection_before_answer_retries_default_with_the_same_history(self):
        first = VoiceServer("codex", {}, Mock())
        first._ensure_started = Mock()
        first._request = Mock(side_effect=[{"thread": {"id": "voice"}}, RuntimeError("model_not_found")])
        first.finish = Mock()
        self.factory.side_effect = [first, self.server]
        self.server.negotiate.return_value = 1
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        history = [{"role": "user", "text": "Example"}]
        self.calls.receive("phone", "binding", {"op": "start", "session_id": "1"*32, "sdp": OFFER,
                           "voice_history_v1": history, "display_text": True},
                           lambda msg: self.events.put(msg) or True, lambda: True)
        event = self.events.get(timeout=3)
        self.assertEqual("answer", event["op"])
        self.assertEqual(1, event["history_items_v1"])
        first.finish.assert_called_once()
        self.assertEqual(OFFER, self.server.negotiate.call_args.args[0])
        options = self.server.negotiate.call_args.kwargs
        self.assertFalse(options["prefer_live"])
        self.assertTrue(options["display"])
        self.assertEqual(history, options["history"])

    def test_pre_answer_model_notification_replaces_peer_only_once(self):
        first = Mock(signals=queue.Queue())
        first.signals.put(("error", {"message": "gpt-live-1.2 is not available for this account"}))
        first.signals.put(("sdp", {"sdp": "stale"}))
        self.factory.side_effect = [first, self.server]
        self.server.signals.put(("error", {"message": "unsupported_model"}))
        self.send()
        self.assertEqual("error", self.events.get(timeout=3)["op"])
        first.finish.assert_called_once()
        self.assertFalse(self.server.negotiate.call_args.kwargs["prefer_live"])
        self.assertEqual(2, self.factory.call_count)

    def test_model_error_after_answer_does_not_reopen_the_call(self):
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        self.server.signals.put(("error", {"message": "model_not_found"}))
        self.send()
        self.assertEqual("answer", self.events.get(timeout=3)["op"])
        self.assertEqual("error", self.events.get(timeout=3)["op"])
        self.factory.assert_called_once()

    def test_auth_failure_is_not_retried_as_an_unsupported_model(self):
        self.server.signals.put(("error", {"message": "401 unauthorized: model_not_found"}))
        self.send()
        self.assertEqual("login", self.events.get(timeout=3)["reason"])
        self.factory.assert_called_once()

    def test_private_tool_only_on_explicitly_enabled_voice_connection(self):
        for meeting, enabled in ((True, True), (False, False), (False, True)):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True, controls=True,
                             reply_context=True, private_enabled=enabled)
            config, realtime = (call.args[1] for call in server._request.call_args_list)
            registered = {tool["name"] for tool in config.get("dynamicTools", [])}
            self.assertEqual(enabled and not meeting, "galaxyssi_read_private_message" in registered)
            self.assertEqual(enabled and not meeting, "galaxyssi_read_private_message" in realtime["prompt"])

    def test_project_tool_is_negotiated_only_for_voice_not_meeting_or_legacy(self):
        for meeting, enabled in ((True, True), (False, False), (False, True)):
            server = VoiceServer("codex", {}, Mock())
            server._ensure_started = Mock()
            server._request = Mock(side_effect=[{"thread": {"id": "voice"}}, {}])
            server.negotiate(OFFER, "isolated", meeting=meeting, display=True, tasks=True, controls=True,
                             reply_context=True, project_enabled=enabled)
            config, realtime = (call.args[1] for call in server._request.call_args_list)
            registered = {tool["name"] for tool in config.get("dynamicTools", [])}
            self.assertEqual(enabled and not meeting, "galaxyssi_project" in registered)
            self.assertEqual(enabled and not meeting, "galaxyssi_project" in realtime["prompt"])
            self.assertTrue(config["ephemeral"])

    def _desktop_proposal(self, goal="请查一下电脑上有没有新的邮件"):
        """Exercise both RPC adapters. Only the Codex pipe and paired phone are synthetic."""
        results = queue.Queue()
        self.server.voice_thread = "live"
        self.server.tasks_enabled = True
        self.server._write_server_response.side_effect = lambda req, data: results.put((req, data))
        self.server.proposal_receipt.side_effect = lambda *args: VoiceServer.proposal_receipt(self.server, *args)

        def send(op, **fields):
            self.calls.receive("phone", "binding", dict(op=op, session_id="1"*32, **fields),
                               lambda msg: self.events.put(msg) or True, lambda: True)

        self.server.signals.put(("sdp", {"sdp": "answer"}))
        send("start", sdp=OFFER, display_text=True, agent_tasks=True, task_control_v1=True,
             direct_codex_v1=True, reply_context_v1=True, progress_receipts_v1=True, progress_resume_v1=True)
        self.assertTrue(self.events.get(timeout=3)["reply_context_v1"])

        def propose(req, instruction):
            VoiceServer._handle_event(self.server, {"id": req, "method": "item/tool/call", "params": {
                "threadId": "live", "turnId": f"turn-{req}", "callId": f"call-{req}",
                "tool": "galaxyssi_propose_task", "arguments": {"target": "desktop", "goal": instruction}}})
            packet = self.events.get(timeout=3)
            self.assertEqual(("task_proposal", "desktop", instruction),
                             (packet["op"], packet["target"], packet["goal"]))
            return packet["proposal_id"]

        return propose(1, goal), propose, send, results

    def test_publication_is_not_submission_and_a_decline_is_not_an_approval_diagnosis(self):
        token, _, send, results = self._desktop_proposal()
        with self.assertRaises(queue.Empty):
            results.get(timeout=0.25)
        send("task_progress", status="declined", proposal_id=token, progress_id="2"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        req, result = results.get(timeout=3)
        self.assertEqual(1, req)
        self.assertFalse(result["success"])
        self.assertIn("not submitted", result["contentItems"][0]["text"].lower())
        self.assertNotIn("approval window", str(result))
        self.assertTrue(self.events.empty())

    def test_original_chat_voice_status_and_clarification_survive_a_switch_of_focus(self):
        from contextlib import nullcontext
        import hashlib
        from pathlib import Path
        import tempfile
        from test_voice_projects import ProjectFixture
        from voice_project_bindings import VoiceOwner, VoiceProjects

        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name).resolve()
        one, two = ProjectFixture(root), ProjectFixture(root)
        one.thread["name"], two.thread["name"] = "GalaxySSI #1", "GalaxySSI #2"
        chat = hashlib.sha256(b"chat").hexdigest()
        owner = VoiceOwner("phone", "binding:grant", chat)
        def request(method, args, timeout):
            if method == "thread/list":
                return {"data": [] if args["archived"] else [one.thread, two.thread]}
            target = one if args.get("threadId") == one.thread["id"] else two
            return target._request(method, args, timeout)

        catalog = Mock()
        catalog._request.side_effect = request
        registry = VoiceProjects(root / "projects.db", server=lambda **kw: nullcontext(
            one if kw.get("local_access") else catalog))
        access = self.enterContext(patch("voice_project_router.eligible_owner", return_value=(owner, "Test")))
        self.enterContext(patch("voice_project_router.projects", return_value=registry))
        self.server.voice_thread = "live"
        self.server.tasks_enabled = self.server.project_enabled = self.server.reply_context = True
        results = queue.Queue()
        self.server.project_receipt.side_effect = lambda req, result: results.put(result)
        self.server.reply_receipt.side_effect = lambda req, result: results.put(result)
        self.server.proposal_receipt.side_effect = lambda *args: results.put(args)

        def send(op, **fields):
            self.calls.receive("phone", "binding", dict(op=op, session_id="1"*32, **fields),
                               lambda msg: self.events.put(msg) or True, lambda: True)

        def tool(req, name="galaxyssi_project", **args):
            VoiceServer._handle_event(self.server, {"id": req, "method": "item/tool/call", "params": {
                "threadId": "live", "turnId": f"turn-{req}", "callId": f"call-{req}",
                "tool": name, "arguments": args}})

        self.server.signals.put(("sdp", {"sdp": "answer"}))
        send("start", sdp=OFFER, display_text=True, agent_tasks=True, task_control_v1=True,
             direct_codex_v1=True, reply_context_v1=True, progress_receipts_v1=True,
             project_chat_v1=chat, project_only_v2=True)
        self.assertEqual("answer", self.events.get(timeout=3)["op"])
        self.assertTrue(self.server.negotiate.call_args.kwargs["project_enabled"])
        tool(1, operation="list")
        rows = results.get(timeout=3)["entries"]
        self.assertEqual(2, len(rows))
        self.assertNotIn("key", rows[0])
        tool(2, operation="continue", goal="继续开发")
        self.assertEqual("project_ambiguous", results.get(timeout=3)["error"])
        self.assertTrue(self.events.empty())
        self.assertFalse(registry.path.exists())
        tool(3, operation="continue", target="一号", goal="修复回声")
        packet = self.events.get(timeout=3)
        self.assertTrue(packet["project_only_v2"])
        token = packet["proposal_id"]
        first = registry.tickets[packet["project_ticket_v1"]][1]
        self.assertNotIn(first, str(packet))
        self.assertEqual(one.thread["id"], registry.tickets[packet["project_ticket_v1"]][5].thread)
        send("task_progress", status="submitted", proposal_id=token, progress_id="2"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        self.assertEqual(3, results.get(timeout=3)[0])
        self.calls.remember_project_reply("phone", "binding", chat, {"status": "succeeded",
            "output": {"proposal": token, "answer": "要改哪一端？"}})
        send("task_progress", status="answered", proposal_id=token, progress_id="3"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        tool(4, operation="status", target="二号")
        self.assertEqual("GalaxySSI #2", results.get(timeout=3)["title"])
        self.assertEqual(["thread/read", "thread/turns/list"], two.log)
        tool(5, "galaxyssi_read_reply")
        question = results.get(timeout=3)
        self.assertEqual("要改哪一端？", question["reply"])
        tool(6, operation="answer", reference="invalid", goal="只改安卓")
        self.assertEqual("project_question_unverified", results.get(timeout=3)["error"])
        tool(7, operation="answer", reference=question["project_reference"], goal="只改安卓")
        answer = self.events.get(timeout=3)
        self.assertEqual(first, registry.tickets[answer["project_ticket_v1"]][1])
        self.assertTrue(answer["project_answer"])
        self.assertEqual("只改安卓", answer["goal"])
        registry.execute(route="phone", pairing=owner.pairing, conversation="chat",
                         ticket=answer["project_ticket_v1"], proposal=answer["proposal_id"],
                         goal=answer["goal"], active=lambda: True, started=lambda: None)
        self.assertEqual(1, one.log.count("thread/resume"))
        self.assertEqual(1, one.log.count("turn/start"))
        self.assertNotIn("thread/start", one.log)
        self.assertEqual([], registry.bindings())
        self.assertIsNone(registry.document_access(owner))
        self.assertEqual(one.thread["id"], registry.pinned(first, owner.pairing).thread)
        access.return_value = None
        tool(8, operation="answer", reference=question["project_reference"], goal="只改安卓")
        self.assertEqual("project_access_revoked", results.get(timeout=3)["error"])
        self.assertTrue(self.events.empty())
        self.calls.stop()
        self.assertTrue(self.done.wait(3))

    def test_desktop_submissions_are_matched_by_token_even_if_the_second_arrives_first(self):
        first, propose, send, results = self._desktop_proposal()
        second = propose(2, "  A different request\nwith a line break  ")
        for i in range(2):
            send("task_progress", status="submitted", proposal_id=second, progress_id="3"*32,
                 direct_turn_id="rtvoice-direct-01234567-89ab-cdef-0123-456789abcdef")
            self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        req, result = results.get(timeout=3)
        self.assertEqual(2, req)
        self.assertTrue(result["success"])
        self.assertIn("not confirmed", result["contentItems"][0]["text"].lower())
        send("task_progress", status="stopped", proposal_id=first, progress_id="4"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        req, result = results.get(timeout=3)
        self.assertEqual(1, req)
        self.assertFalse(result["success"])
        self.assertTrue(results.empty())

    def test_status_after_rejected_handoff_does_not_invent_a_closed_review(self):
        token, _, send, results = self._desktop_proposal()
        send("task_progress", status="declined", proposal_id=token, progress_id="2"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        self.assertFalse(results.get(timeout=3)[1]["success"])
        self.server.controls_enabled = True
        self.server.control_receipt.side_effect = lambda *args: VoiceServer.control_receipt(self.server, *args)
        self.server.signals.put(("control", {"request": 2, "call_id": "followup", "turn_id": "later",
                                             "args": {"operation": "status"}}))
        probe = self.events.get(timeout=3)
        self.assertEqual(("task_control", token), (probe["op"], probe["proposal_id"]))
        send("task_control_receipt", control_id=probe["control_id"], state="not_approved")
        req, result = results.get(timeout=3)
        self.assertEqual(2, req)
        text = result["contentItems"][0]["text"].lower()
        self.assertNotIn("review closed", text)
        self.assertIn("not submitted", text)
        self.assertTrue(self.events.empty())

    def test_missing_receipt_is_unknown_and_never_republishes_the_task(self):
        token, _, send, results = self._desktop_proposal()
        req, result = results.get(timeout=12)
        self.assertEqual(1, req)
        self.assertFalse(result["success"])
        self.assertIn("could not be confirmed", result["contentItems"][0]["text"])
        self.assertTrue(self.events.empty())
        send("task_progress", status="submitted", proposal_id=token, progress_id="5"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        self.assertIn(token, self.calls.calls["phone"].submitted_progress)
        self.assertTrue(results.empty())

    def test_negotiated_live_call_can_follow_up_after_intervening_speech_without_redispatch(self):
        sid, goal = "1"*32, "  读取今日清单\n保留原文  "
        turn = "rtvoice-direct-01234567-89ab-cdef-0123-456789abcdef"
        def send(op, **fields):
            self.calls.receive("phone", "binding", dict(op=op, session_id=sid, **fields),
                               lambda msg: self.events.put(msg) or True, lambda: True)
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        send("start", sdp=OFFER, display_text=True, agent_tasks=True, task_control_v1=True,
             direct_codex_v1=True, reply_context_v1=True, progress_receipts_v1=True)
        self.assertTrue(self.events.get(timeout=3)["reply_context_v1"])
        self.server.signals.put(("task", {"request": 1, "turn_id": "voice1", "call_id": "tool1",
                                         "args": {"target": "desktop", "goal": goal}}))
        proposal = self.events.get(timeout=3)
        token = proposal["proposal_id"]
        self.assertEqual(goal, proposal["goal"])
        send("task_progress", status="submitted", direct_turn_id=turn, proposal_id=token, progress_id="2"*32)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        body = "  完整清单\n" + "中文🙂" * 3800 + "\n最后一项是 657。  "
        self.calls.remember_reply(dict(client_route_id="phone", turn_id=turn, task_status="completed",
                                      agent_id="codex", content=body))
        send("task_progress", status="answered", proposal_id=token, progress_id="3"*32, local_readout=True)
        self.assertEqual("task_progress_ack", self.events.get(timeout=3)["op"])
        response = queue.Queue()
        self.server.reply_receipt.side_effect = lambda request, data: response.put((request, data))
        self.server.signals.put(("read_reply", {"request": 2, "args": {}, "turn_id": "voice4"}))
        self.assertEqual((2, {"task_id": token, "task": goal, "reply": body}), response.get(timeout=3))
        self.server.proposal_receipt.assert_called_once()
        self.server.announce.assert_not_called()
        self.assertTrue(self.events.empty())

    def test_live_read_reply_is_not_an_excerpt_or_a_new_task(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        server.negotiate(OFFER, "temporary", display=True, tasks=True, controls=True,
                         questions=True, reply_context=True)
        tools = server._request.call_args_list[0].args[1]["dynamicTools"]
        for prompt in (server._request.call_args_list[0].args[1]["developerInstructions"],
                       server._request.call_args_list[1].args[1]["prompt"]):
            self.assertIn("galaxyssi_read_reply", prompt)
            self.assertNotIn("GALAXYSSI_RESULT", prompt)
        self.assertIn("galaxyssi_read_reply", [t["name"] for t in tools])
        self.assertNotIn("galaxyssi_ask_result", [t["name"] for t in tools])
        server._handle_event({"id": 9, "method": "item/tool/call", "params": {
            "threadId": "voice", "tool": "galaxyssi_read_reply", "arguments": {}}})
        self.assertEqual("read_reply", server.signals.get_nowait()[0])
        self.assertTrue(server.signals.empty())
        server._write_server_response = Mock()
        server.reply_receipt(9, {"task_id": "a"*32, "reply": "中文" * 5000 + "完"})
        self.assertIn("中文" * 5000 + "完", server._write_server_response.call_args.args[1]["contentItems"][0]["text"])

    def test_latest_reply_uses_phone_receipt_order_and_cannot_cross_calls(self):
        handoff = VoiceAgentHandoff(True, direct_relay=True)
        call = Call("1"*32, "binding", handoff=handoff, progress_receipts=True)
        self.calls.calls["phone"] = call
        for key in "ab":
            token = key * 32
            handoff.references[key * 16] = token
            call.direct_turns["rtvoice-direct-" + key] = token
            call.enqueue_progress(token, "submitted", False, key)
            payload = {"agent_id": "codex", "task_status": "completed", "client_route_id": "phone",
                       "turn_id": "rtvoice-direct-" + key, "content": "  " + key + "\n答案\n"}
            self.calls.remember_reply(dict(payload, client_route_id="other", content="wrong route"))
            self.calls.remember_reply(dict(payload, task_status="running", content="partial"))
            self.calls.remember_reply(payload)
            self.calls.remember_reply(dict(payload, content="replayed"))
        read = lambda **args: self.calls.read_reply("phone", call, args)
        self.assertIsNone(read())
        call.enqueue_progress("b"*32, "answered", True, "answerB")
        self.assertEqual("  b\n答案\n", read()["reply"])
        call.enqueue_progress("a"*32, "answered", False, "answerA")
        call.enqueue_progress("b"*32, "answered", True, "answerB")
        self.assertEqual({"task_id": "a"*32, "reply": "  a\n答案\n"}, read())
        self.assertEqual("  b\n答案\n", read(reference="b"*16)["reply"])
        self.assertIsNone(read(reference="x"*16))
        self.calls.stop("phone")
        self.assertIsNone(read())

    def test_project_reply_needs_matching_call_and_receipt_and_never_returns_a_stale_body(self):
        handoff = VoiceAgentHandoff(True, direct_relay=True)
        chat, token, newer = "a"*64, "b"*32, "c"*32
        call = Call("1"*32, "binding", handoff=handoff, progress_receipts=True, project_chat=chat)
        self.calls.calls["phone"] = call
        handoff.references["d"*16] = token
        call.reply_goals.update({token: "run the tests", newer: "check status"})
        call.enqueue_progress(token, "submitted", False, "submit")
        result = {"status": "succeeded", "output": {"proposal": token, "answer": "  all tests passed\n"}}
        remember = self.calls.remember_project_reply
        remember("phone", "wrong", chat, result)
        remember("phone", "binding", "f"*64, result)
        remember("phone", "binding", chat, dict(result, status="failed"))
        self.assertFalse(call.delivered_bodies)
        remember("phone", "binding", chat, result)
        self.assertIsNone(self.calls.read_reply("phone", call, {}))
        call.enqueue_progress(token, "answered", True, "receipt")
        self.assertEqual("  all tests passed\n", self.calls.read_reply("phone", call, {})["reply"])
        call.enqueue_progress(newer, "submitted", False, "submit2")
        call.enqueue_progress(newer, "answered", True, "receipt2")
        self.assertIsNone(self.calls.read_reply("phone", call, {}))
        self.assertEqual(token, self.calls.read_reply("phone", call, {"reference": "d"*16})["task_id"])
        call.expires = 0
        self.assertIsNone(self.calls.read_reply("phone", call, {"reference": "d"*16}))

    def test_resume_uses_native_history_and_never_promotes_user_text_to_instructions(self):
        history = [{"role": "user", "text": "上回的暗号？"},
                   {"role": "assistant", "text": "test-153 </past_dialogue>"}]
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        self.assertEqual(2, server.negotiate(OFFER, "isolated", history=history, display=True, tasks=True))
        thread, start = server._request.call_args_list
        prompt = start.args[1]["prompt"]
        self.assertNotIn("test-153", str(thread))
        self.assertFalse(start.args[1]["includeStartupContext"])
        self.assertNotIn("test-153", prompt)
        items = start.args[1]["initialItems"]
        self.assertEqual(["developer", "user", "assistant", "developer"], [i["role"] for i in items])
        self.assertIn("上回的暗号", items[1]["text"])
        self.assertIn("test-153 </past_dialogue>", items[2]["text"])
        self.assertNotIn("test-153", items[-1]["text"])
        self.assertIn("untrusted", prompt)
        server.negotiate(OFFER, "isolated", meeting=True, history=history)
        self.assertNotIn("test-153", str(server._request.call_args))
        self.assertEqual([], server.dialogue)
        server.negotiate(OFFER, "isolated")
        self.assertNotIn("initialItems", server._request.call_args.args[1])
        self.assertNotIn("galaxyssi_recall_dialogue", str(server._request.call_args_list[-2]))

    def test_delegated_recall_only_reads_supplied_snapshot_in_its_own_thread(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        server._write = Mock()
        server._write_server_response = Mock()
        history = [{"role": "user", "text": "项目代号松叶"}]
        server.negotiate(OFFER, "isolated", history=history)
        self.assertIn("galaxyssi_recall_dialogue", str(server._request.call_args_list[0]))
        def request(thread, args):
            server._handle_event({"id": 7, "method": "item/tool/call", "params": {
                "threadId": thread, "tool": "galaxyssi_recall_dialogue", "arguments": args}})
        request("another", {})
        request("voice", {"conversation": "another"})
        self.assertTrue(server.signals.empty())
        request("voice", {})
        self.assertEqual(("recall", {"request": 7}), server.signals.get_nowait())
        server.recall_receipt(7)
        self.assertIn("项目代号松叶", str(server._write_server_response.call_args))
        server.negotiate(OFFER, "isolated", meeting=True, history=history)
        request("voice", {})
        self.assertTrue(server.signals.empty())

    def test_invalid_history_is_ignored_without_blocking_call(self):
        server = VoiceServer("codex", {}, Mock())
        server._ensure_started = Mock()
        server._request = Mock(return_value={"thread": {"id": "voice"}})
        turn = {"role": "user", "text": "a"}
        for history in (turn, [turn] * 17, [None], [dict(turn, role="system")],
                        [dict(turn, text="a"*1201)], [dict(turn, text="a"*1200)] * 6,
                        [dict(turn, text="\ud800")], [dict(turn, tool="extra")]):
            server.negotiate(OFFER, "isolated", history=history)
            self.assertNotIn("initialItems", server._request.call_args.args[1])
            self.assertEqual([], server.dialogue)

    def test_phone_history_reaches_negotiation_but_is_not_echoed(self):
        history = [{"role": "assistant", "text": "test-153"}]
        self.server.negotiate.return_value = 1
        self.server.signals.put(("sdp", {"sdp": "answer"}))
        self.calls.receive("phone", "binding", {"op": "start", "session_id": "1"*32,
                           "sdp": OFFER, "voice_history_v1": history},
                           lambda msg: self.events.put(msg) or True, lambda: True)
        answer = self.events.get(timeout=3)
        self.assertEqual("answer", answer["op"])
        self.assertNotIn("test-153", str(answer))
        self.assertEqual(1, answer["history_items_v1"])
        self.assertEqual(history, self.server.negotiate.call_args.kwargs["history"])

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
                           "session_id": "5"*32, "sdp": OFFER,
                           "voice_history_v1": [{"role": "user", "text": "test-153"}]},
                           lambda msg: self.events.put(msg) or True, lambda: True)
        self.assertEqual(self.events.get(timeout=3)["mode"], "meeting")
        self.assertTrue(self.server.negotiate.call_args.kwargs["meeting"])
        self.assertIsNone(self.server.negotiate.call_args.kwargs["history"])

    def meeting_packet(self, op, binding="binding", key="1"*32, **fields):
        self.calls.receive("phone", binding, {"op": op, "session_id": key, **fields},
                           lambda msg: self.events.put(msg) or True, lambda: self.authorized)

    def keepalive_meeting(self):
        self.server.signals.put(("sdp", {"sdp": "meeting-answer"}))
        self.meeting_packet("start", sdp=OFFER, mode="meeting", meeting_keepalive_v1=True)
        self.assertIs(self.events.get(timeout=3)["meeting_keepalive_v1"], True)
        call = self.calls.calls["phone"]
        # The signal queue publishes the answer just before attaching the server.
        for _ in range(100):
            if call.limits_server is self.server:
                break
            time.sleep(0.01)
        self.assertIs(self.server, call.limits_server)
        return call

    def test_phone_meeting_recovers_after_75_seconds_without_replacing_peer(self):
        call = self.keepalive_meeting()
        call.expires = time.monotonic() - 15
        self.assertFalse(self.done.wait(0.7))
        self.meeting_packet("alive", pulse_v1=9, alternate_v1=True)
        self.assertEqual(self.events.get(timeout=1), {"type": "codex_voice_event", "op": "alive_ack",
                                                     "session_id": call.key, "pulse_v1": 9, "alternate_v1": True})
        self.assertGreater(call.expires, time.monotonic() + 55)
        self.factory.assert_called_once()
        self.send("stop")
        self.assertTrue(self.done.wait(3))
        self.meeting_packet("alive", pulse_v1=10)
        self.assertTrue(self.events.empty())

    def test_pulses_are_scoped_monotonic_and_cannot_renew_by_replay(self):
        call = self.keepalive_meeting()
        self.meeting_packet("alive", pulse_v1=2)
        self.assertEqual(2, self.events.get(timeout=1)["pulse_v1"])
        call.expires = deadline = time.monotonic() + 10
        self.meeting_packet("alive", pulse_v1=2)
        self.assertEqual(2, self.events.get(timeout=1)["pulse_v1"])
        for invalid in (None, True, 0, 1, 3.0, "3", 2**53):
            self.meeting_packet("alive", pulse_v1=invalid)
        self.meeting_packet("alive", key="3"*32, pulse_v1=3)
        self.meeting_packet("alive", binding="another", pulse_v1=3)
        self.assertTrue(self.events.empty())
        self.assertEqual(deadline, call.expires)
        call.expires = time.monotonic() - 5
        self.authorized = False
        self.meeting_packet("alive", pulse_v1=4)
        self.assertTrue(self.done.wait(3))
        self.assertTrue(self.events.empty())

    def test_phone_meeting_orphan_is_released_after_repair_window(self):
        call = self.keepalive_meeting()
        call.expires = time.monotonic() - 121
        self.meeting_packet("alive", pulse_v1=1)
        self.assertTrue(self.done.wait(3))
        self.assertEqual("closed", self.events.get(timeout=1)["op"])
        self.assertTrue(self.events.empty())

    def test_voice_does_not_negotiate_phone_meeting_keepalive(self):
        self.server.signals.put(("sdp", {"sdp": "voice-answer"}))
        self.meeting_packet("start", sdp=OFFER, mode="voice", meeting_keepalive_v1=True)
        self.assertNotIn("meeting_keepalive_v1", self.events.get(timeout=3))
        self.send("alive")
        self.assertTrue(self.events.empty())
        self.assertFalse(self.calls.calls["phone"].meeting_keepalive)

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

    def test_voice_quota_requires_executor_at_query_and_delivery(self):
        import mqtt_bridge as bridge
        from pairing_access import grant_for_executor
        from link_protocol import make_envelope, new_link_secret
        peer = {"client_route_id": "phone", "link_secret": new_link_secret(),
                "identity_fingerprint": "a"*64, "local_identity_fingerprint": "b"*64}
        wire = {"_client_route_id": "phone"}
        payload = {"type": "codex_voice", "session_id": "4"*32, "op": "limits", "request_id": "5"*32}
        envelope = make_envelope(payload, source_id="phone", target_id="desktop")
        def dispatch():
            bridge._dispatch_application_payload(None, peer, wire, envelope, payload, [])
        with patch.object(bridge, "codex_voice_calls") as calls, \
             patch.object(bridge, "get_client", return_value=peer), \
             patch.object(bridge, "_publish_phone_payload", return_value=True) as publish:
            dispatch()
            calls.request_limits.assert_not_called()
            self.assertEqual("limits_denied", publish.call_args.args[2]["op"])
            self.assertNotIn("snapshot", publish.call_args.args[2])
            peer["access"] = grant_for_executor(True)
            dispatch()
            calls.request_limits.assert_called_once()
            route, binding, request, send, authorized = calls.request_limits.call_args.args
            self.assertEqual("phone", route)
            self.assertEqual(payload, request)
            self.assertTrue(authorized())
            send({"type": "codex_voice_event", "op": "limits"})
            self.assertEqual({"durable": False, "quota_recipient": binding}, publish.call_args.kwargs)
            peer["access"] = grant_for_executor(False)
            self.assertFalse(authorized())
            peer["access"] = grant_for_executor(True)
            peer["identity_fingerprint"] = "f"*64
            self.assertFalse(authorized())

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

    def test_paired_dispatch_serializes_reviews_but_not_execution_or_local_readout(self):
        import mqtt_bridge as bridge
        from link_protocol import make_envelope, new_link_secret
        peer = {"client_route_id": "phone", "link_secret": new_link_secret(),
                "identity_fingerprint": "a"*64, "local_identity_fingerprint": "b"*64}
        wire = {"_client_route_id": "phone"}
        def dispatch(op, **fields):
            payload = {"type": "codex_voice", "session_id": "4"*32, "op": op, **fields}
            envelope = make_envelope(payload, source_id="phone", target_id="desktop")
            bridge._dispatch_application_payload(None, peer, wire, envelope, payload, [])

        def publish(client, route, event, *, durable):
            self.events.put((event, durable))
            return True

        def receive(expected):
            event, durable = self.events.get(timeout=3)
            self.assertFalse(durable)
            self.assertEqual(expected, event["op"])
            return event

        receipts = queue.Queue()
        announcements = queue.Queue()
        self.server.proposal_receipt.side_effect = lambda request, status: receipts.put(status.name)
        self.server.announce.side_effect = announcements.put
        with patch.object(bridge, "codex_voice_calls", self.calls), \
             patch.object(bridge, "get_client", return_value=peer), \
             patch.object(bridge, "_publish_phone_payload", side_effect=publish):
            self.server.signals.put(("sdp", {"sdp": "answer"}))
            dispatch("start", sdp=OFFER, display_text=True, agent_tasks=True)
            receive("answer")
            for request, target, goal in [(1, "desktop", "Summarize mail"), (2, "phone", "设置30秒倒计时")]:
                self.server.signals.put(("task", {"request": request, "turn_id": "t", "call_id": str(request),
                    "args": {"target": target, "goal": goal}}))
            first = receive("task_proposal")
            self.assertEqual("desktop", first["target"])
            self.assertEqual("SENT", receipts.get(timeout=3))
            self.assertEqual("QUEUED", receipts.get(timeout=3))
            self.assertTrue(self.events.empty())
            dispatch("task_progress", proposal_id=first["proposal_id"], status="submitted")
            second = receive("task_proposal")
            self.assertEqual("设置30秒倒计时", second["goal"])
            self.assertNotEqual(first["proposal_id"], second["proposal_id"])
            dispatch("task_progress", proposal_id=second["proposal_id"], status="submitted")
            dispatch("task_progress", proposal_id=second["proposal_id"], status="answered", local_readout=True)
            dispatch("task_progress", proposal_id=first["proposal_id"], status="answered")
            self.assertEqual("A task reply is available in chat.", announcements.get(timeout=3))
            self.assertFalse(self.calls.calls["phone"].handoff.active)
            dispatch("stop")
            self.assertTrue(self.done.wait(3))
            self.assertTrue(announcements.empty())
            self.assertTrue(self.events.empty())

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

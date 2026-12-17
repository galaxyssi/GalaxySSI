import json
import os
import tempfile
import threading
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

import codex_app_server
from agent_execution_harness import AgentExecutionMode, execution_policy_for


class PhonePlannerThreadTests(unittest.TestCase):
    def setUp(self):
        self.directory = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.dict(os.environ, {"GALAXYSSI_WORKSPACE_ROOT": self.directory,
            "GALAXYSSI_STATE_DIR": str(Path(self.directory) / "state")}))
        self.enterContext(patch.object(codex_app_server, "CONVERSATION_THREADS_PATH", Path(self.directory) / "threads.json"))
        self.enterContext(patch.object(codex_app_server.CodexAppServer, "_begin_host_config_guard"))
        self.enterContext(patch.object(codex_app_server.CodexAppServer, "_watch_run"))
        self.server = codex_app_server.CodexAppServer("codex", {}, lambda *_: None)
        self.server._ensure_started = lambda: None
        self.calls = []
        self.fail_turn = False
        self.server._request = self.request
        self.image = Path(self.directory) / "picture.png"
        self.image.write_bytes(b"public image fixture")
        self.prefix = "Stable phone goal and tool inventory.\n" * 120

    def test_inbox_elicitation_is_not_proof_of_a_login_failure(self):
        from desktop_connected_mail import MailUnavailable
        from test_desktop_connected_mail import ConnectedInboxTests

        for rpc_error in (False, True):
            peer = ConnectedInboxTests()
            peer.setUp()
            def respond(method, params, timeout):
                if method == "mcpServer/tool/call":
                    self.server._handle_event({"id": 27, "method": "mcpServer/elicitation/request",
                                               "params": {"threadId": "isolated", "message": "private"}})
                    if rpc_error:
                        raise RuntimeError("private service detail")
                return peer.rpc(method, params, timeout)
            with self.subTest(rpc_error=rpc_error), patch.object(self.server, "is_ready", return_value=True), \
                    patch.object(self.server, "_request", side_effect=respond), \
                    patch.object(self.server, "_write_server_response") as reply:
                with self.assertRaises(MailUnavailable) as failure:
                    self.server.read_connected_inbox(peer.args, lambda: False)
                self.assertEqual("mail_interaction_required", failure.exception.code)
                self.assertNotIn("private", str(failure.exception))
                reply.assert_called_once_with(27, {"action": "decline", "content": None})
                self.assertFalse(self.server._inbox_threads)
                self.assertEqual("thread/unsubscribe", peer.calls[-1][0])
                self.assertFalse(any(p.get("tool") == "gmail_search_emails" for _, p in peer.calls))

    def request(self, method, params, timeout):
        self.calls.append((method, params))
        if method == "config/read":
            return {"config": {"mcp_servers": {"fixture": {"enabled": True}}}}
        if method == "mcpServerStatus/list":
            return {"data": [{"runtimeStatus": "disabled", "tools": {}, "resources": [], "resourceTemplates": []}]}
        if method == "thread/start":
            return {"thread": {"id": f"thread-{len(self.calls)}"}}
        if method == "turn/start" and self.fail_turn:
            self.fail_turn = False
            raise RuntimeError("thread not found")
        return {"turn": {"id": f"turn-{len(self.calls)}"}}

    def start(self, number, scope="phone-planner-v1:goal", images=True):
        return self.server.start_task(f"task-{number}", self.prefix + f"Current observation: {number}\n",
            self.directory, conversation_id=scope, image_paths=[str(self.image)] if images else [])

    def turns(self):
        return [params for method, params in self.calls if method == "turn/start"]

    def voice_start(self, receipt, *, notify=None):
        self.events = []
        self.server.on_event = lambda _, event: self.events.append(event)

        def respond(method, params, timeout):
            if method != "turn/start":
                return self.request(method, params, timeout)
            self.calls.append((method, params))
            if notify:
                notify(params["threadId"])
            return receipt

        with patch.object(self.server, "_request", side_effect=respond):
            return self.server.start_task("voice", "Summarize the selected text", self.directory,
                conversation_id=codex_app_server.VOICE_EXECUTOR_PREFIX + "voice")

    def started(self, thread, turn="real-turn"):
        self.server._handle_event({"method": "turn/started", "params": {
            "threadId": thread, "turn": {"id": turn, "status": "inProgress"}}})

    def test_voice_clarification_uses_the_same_tool_format_as_the_rest_of_the_thread(self):
        self.server._voice_question = lambda *_: None
        self.voice_start({"turn": {"id": "real-turn"}})
        inventory, = [params["dynamicTools"] for method, params in self.calls if method == "thread/start"]
        self.assertIn("galaxyssi_ask_caller", [tool["name"] for tool in inventory])
        self.assertGreater(len(inventory), 1)
        self.assertEqual({"function"}, {tool.get("type") for tool in inventory})

    def test_voice_ack_persists_identity_without_claiming_progress_until_started(self):
        run = self.voice_start({"turn": {"id": "real-turn"}})
        self.assertEqual((run.thread_id, "real-turn", "starting"),
                         tuple(self.events[-1].get(k) for k in ("thread_id", "turn_id", "status")))
        self.started(run.thread_id)
        self.started(run.thread_id)
        self.assertEqual(1, sum(event.get("status") == "running" for event in self.events))
        self.assertEqual(1, len(self.turns()))

    def test_voice_ack_alone_survives_restart_without_replaying_the_goal(self):
        from agent_task_manager import AgentTaskManager
        db = Path(self.directory) / "voice.sqlite3"
        manager = AgentTaskManager(state_path=db)
        task = manager.create_external("codex", "codex", "42", "Synthetic request", lambda _: None,
            task_id="voice", client_route_id="fixture", conversation_id="client:fixture:chat",
            client_conversation_id="chat", client_turn_id="rtvoice-direct-fixture")
        run = self.voice_start({"turn": {"id": "real-turn", "status": "inProgress"}})
        for event in self.events:
            if "status" in event:
                manager.update(task.task_id, event["status"], thread_id=event.get("thread_id"),
                               turn_id=event.get("turn_id"))
        self.assertEqual("running", task.status)
        recovered, = AgentTaskManager(state_path=db).drain_recovered()
        self.assertEqual((run.thread_id, run.turn_id), (recovered["thread_id"], recovered["turn_id"]))
        self.assertEqual(1, len(self.turns()))

    def test_voice_late_ack_cannot_replace_a_confirmed_turn_or_reopen_a_finished_run(self):
        def finish(thread):
            self.started(thread)
            run = self.server._runs["voice"]
            run.finished = True
            self.server._remove_turn_mapping(run)

        run = self.voice_start({"turn": {"id": "other"}}, notify=finish)
        self.assertEqual("real-turn", run.turn_id)
        self.assertNotIn("other", self.server._turn_tasks)
        self.assertNotIn("real-turn", self.server._turn_tasks)
        self.assertEqual(1, len(self.turns()))

    def test_voice_conflicting_ack_never_binds_a_second_turn(self):
        with self.assertRaisesRegex(RuntimeError, "conflict"):
            self.voice_start({"turn": {"id": "other"}}, notify=self.started)
        self.assertNotIn("other", self.server._turn_tasks)
        self.assertEqual(1, len(self.turns()))

    def test_voice_incomplete_ack_keeps_an_earlier_matching_notification(self):
        run = self.voice_start({"turn": {}}, notify=self.started)
        self.assertEqual("real-turn", run.turn_id)
        self.assertEqual(1, sum(event.get("status") == "running" for event in self.events))
        self.assertEqual(1, len(self.turns()))

    def test_checkpoint_batches_return_small_receipts_and_preserve_explicit_reads(self):
        run = self.start(1, images=False)
        rows = [{"kind": "finding", "id": str(i), "text": f"Public finding {i}"} for i in range(12)]

        def call(arguments):
            with patch.object(self.server, "_write_server_response") as write:
                self.server._execute_dynamic_tool_call(run.task_id, {"id": 10},
                    {"tool": "research_checkpoint", "arguments": arguments}, {})
            result = write.call_args.args[1]
            self.assertTrue(result["success"])
            return json.loads(result["contentItems"][0]["text"])

        with patch.object(codex_app_server.ResearchCheckpoints, "page", side_effect=AssertionError):
            result = call({"entries": rows})
            self.assertEqual(12, result["saved"])
            self.assertNotIn("entries", result)
            self.assertEqual(0, call({"entries": rows})["saved"])
        self.assertEqual(12, len(call({"kind": "finding"})["entries"]))
        self.assertEqual(12, len(call({"entries": rows, "after": 0})["entries"]))

    def test_desktop_sources_and_passages_share_bounded_transactions(self):
        run = self.start(1, images=False)
        trace = {"queries": ["programs"], "sources": [
            {"url": f"https://example.org/{i}", "title": str(i), "excerpt": f"Excerpt for source {i}"}
            for i in range(13)]}
        with patch.object(self.server, "_save_research", wraps=self.server._save_research) as save:
            self.server._save_research_trace(run, trace, include_passages=True)
            self.assertEqual([24, 3], [len(call.args[1]) for call in save.call_args_list])
        rows = self.server._research_store().handoff(self.server._research_scope(run))["entries"]
        self.assertEqual(13, sum(row["kind"] == "finding" for row in rows))
        self.assertEqual(13, sum(row["kind"] == "source" for row in rows))

    def test_native_evidence_arrives_while_desktop_is_still_reading(self):
        run = self.start(1, images=False)
        started, release = threading.Event(), threading.Event()
        workers = []
        params = {"threadId": run.thread_id, "turnId": run.turn_id}

        def slow_fetch(*_args):
            workers.append(threading.current_thread())
            started.set()
            if not release.wait(5):
                return {"success": False}
            return {"success": True, "contentItems": [], "_galaxyssi_evidence_pack": {"items": [
                {"url": "https://example.org/program", "title": "Program", "excerpt": "Friday program"}]}}

        with patch.object(codex_app_server, "execute_codex_dynamic_fetch", side_effect=slow_fetch), \
                patch.object(self.server, "_write_server_response") as write:
            self.server._handle_event({"id": 7, "method": "item/tool/call", "params": {
                **params, "tool": "galaxyssi_fetch_public_pages",
                "arguments": {"urls": ["https://example.org/program"]}}})
            try:
                self.assertTrue(started.wait(2))
                self.server._handle_event({"method": "item/completed", "params": {**params, "item": {
                    "type": "webSearch", "id": "search", "query": "conference",
                    "sources": [{"url": "https://example.net/forum", "title": "Forum"}]}}})
                scope = self.server._research_scope(run)
                rows = self.server._research_store().page(scope, 0, kind="source")["entries"]
                self.assertEqual(["https://example.net/forum"], [row["url"] for row in rows])
                write.assert_not_called()
            finally:
                release.set()
                for worker in workers:
                    worker.join(5)
            self.assertTrue(write.call_args.args[1]["success"])
            self.assertEqual(2, len(self.server._research_store().page(scope, 0, kind="source")["entries"]))

    def test_fresh_retry_receives_saved_findings_sources_and_remaining_gaps(self):
        first = self.start(1, images=False)
        self.server._save_research(first, [
            {"id": "school", "kind": "finding", "text": "Online computing doctorate", "url": "https://school.edu/program"},
            {"id": "fee", "kind": "gap", "text": "Fee unconfirmed", "status": "open"}])
        self.server._retire_stalled_thread(first)
        first.finished = True
        self.start(2, images=False)
        prompt = self.turns()[-1]["input"][0]["text"]
        self.assertIn("Online computing doctorate", prompt)
        self.assertIn("https://school.edu/program", prompt)
        self.assertIn("Fee unconfirmed", prompt)
        self.assertIn("Current observation: 2", prompt)
        self.assertIn("Stable phone goal", prompt)

    def test_unrelated_request_does_not_inherit_prior_research(self):
        first = self.start(1, images=False)
        self.server._save_research(first, [{"id": "secret", "kind": "finding", "text": "Private previous finding"}])
        first.finished = True
        self.start(2, scope="phone-planner-v1:other", images=False)
        self.assertNotIn("Private previous finding", self.turns()[-1]["input"][0]["text"])

    def test_reviewed_material_delivered_once_then_restored_on_thread_loss(self):
        policy = replace(execution_policy_for("Plan a file export"), execution_mode=AgentExecutionMode.PLAN_ONLY)
        material = "reviewed source data\n" + json.dumps({"content": "example.invalid/" * 260}) + "\n"
        def submit(number, scope="phone-planner-v1:voice"):
            return self.server.start_task(f"voice-{number}", self.prefix + f"Current: {number}", self.directory,
                conversation_id=scope, execution_policy=policy, planner_evidence=material, sandbox="read-only")
        submit(1).finished = True
        submit(2).finished = True
        self.fail_turn = True
        submit(3).finished = True
        turns = [params["input"][0]["text"] for params in self.turns()]
        self.assertIn(material, turns[0])
        self.assertNotIn("example.invalid", turns[1])
        self.assertIn("Current: 2", turns[1])
        self.assertIn(material, turns[-1])
        self.assertIn("Current: 3", turns[-1])
        with self.assertRaises(ValueError):
            submit(4, "normal-chat")

    def test_same_goal_reuses_thread_and_submits_only_new_evidence(self):
        first = self.start(1)
        first.finished = True
        second = self.start(2)
        self.assertEqual(first.thread_id, second.thread_id)
        self.assertEqual(1, sum(method == "thread/start" for method, _ in self.calls))
        before, after = self.turns()
        self.assertGreater(len(before["input"][0]["text"]) - len(after["input"][0]["text"]), len(self.prefix) // 2)
        self.assertIn("Current observation: 2", after["input"][0]["text"])
        self.assertTrue(any(item["type"] == "localImage" for item in before["input"]))
        self.assertFalse(any(item["type"] == "localImage" for item in after["input"]))

    def test_missing_provider_thread_replays_full_prompt_and_images(self):
        self.start(1).finished = True
        self.fail_turn = True
        self.start(2)
        fallback = self.turns()[-1]["input"]
        self.assertIn(self.prefix, fallback[0]["text"])
        self.assertTrue(any(item["type"] == "localImage" for item in fallback))

    def test_compaction_and_different_goal_do_not_reuse_input_receipts(self):
        first = self.start(1)
        first.finished = True
        self.server._handle_event({"method": "thread/compacted", "params": {"threadId": first.thread_id}})
        second = self.start(2)
        second.finished = True
        third = self.start(3, scope="phone-planner-v1:different-goal")
        self.assertNotEqual(second.thread_id, third.thread_id)
        for turn in self.turns()[1:]:
            self.assertIn(self.prefix, turn["input"][0]["text"])
            self.assertTrue(any(item["type"] == "localImage" for item in turn["input"]))

    def test_ordinary_chat_keeps_existing_submission_behavior(self):
        self.start(1, scope="ordinary-chat").finished = True
        self.start(2, scope="ordinary-chat")
        self.assertIn(self.prefix, self.turns()[1]["input"][0]["text"])
        self.assertTrue(any(item["type"] == "localImage" for item in self.turns()[1]["input"]))

    def test_phone_plan_only_keeps_phone_contract_without_host_snapshot(self):
        policy = replace(execution_policy_for("Research public images"), execution_mode=AgentExecutionMode.PLAN_ONLY)
        with patch.object(self.server, "_with_execution_contract", wraps=self.server._with_execution_contract) as contract:
            run = self.server.start_task("phone-only", self.prefix, self.directory,
                conversation_id="phone-planner-v1:research", execution_policy=policy)
        contract.assert_not_called()
        self.server._begin_host_config_guard.assert_not_called()
        self.assertIsNone(run.host_config_guard)
        self.assertIn(self.prefix.strip(), self.turns()[0]["input"][0]["text"])

    def test_phone_scope_does_not_skip_contract_for_desktop_execution(self):
        with patch.object(self.server, "_with_execution_contract", wraps=self.server._with_execution_contract) as contract:
            self.server.start_task("host-work", self.prefix, self.directory,
                conversation_id="phone-planner-v1:host-work", execution_policy=execution_policy_for("Build a project"))
        contract.assert_called()
        self.server._begin_host_config_guard.assert_called_once()

    def test_phone_policy_survives_prewarm_and_turn_reuse(self):
        from codex_phone_policy import PHONE_REASONING_POLICY
        first = self.start(1)
        initial = next(params for method, params in self.calls if method == "thread/start")
        self.assertEqual(PHONE_REASONING_POLICY, initial["developerInstructions"])
        self.assertFalse(initial["config"]["features.shell_tool"])
        self.assertEqual("read-only", initial["sandbox"])
        self.assertNotIn("office_preview", [tool["name"] for tool in initial["dynamicTools"]])
        first.finished = True
        self.server._loaded_thread_ids.clear()
        self.server.prewarm_recent_threads()
        resumed = next(params for method, params in self.calls if method == "thread/resume")
        self.assertEqual(PHONE_REASONING_POLICY, resumed["developerInstructions"])
        self.assertFalse(resumed["config"]["features.shell_tool"])
        self.assertEqual("read-only", resumed["sandbox"])
        second = self.start(2)
        self.assertEqual(first.thread_id, second.thread_id)

    def test_desktop_thread_retains_its_original_policy(self):
        self.start(1, scope="ordinary-chat")
        initial = next(params for method, params in self.calls if method == "thread/start")
        self.assertEqual(codex_app_server.CODEX_TASK_POLICY, initial["developerInstructions"])

    def test_result_excerpt_never_reuses_a_thread_or_research_and_requires_text(self):
        scope = "phone-planner-v1:answer:example"
        policy = replace(execution_policy_for("Explain"), execution_mode=AgentExecutionMode.PLAN_ONLY)
        def ask(number, text="checked excerpt\n", images=None):
            return self.server.start_task(f"question-{number}", "Explain", self.directory, conversation_id=scope,
                execution_policy=policy, planner_evidence=text, image_paths=images)

        with self.assertRaises(ValueError):
            ask(1, "")
        with self.assertRaises(ValueError):
            ask(2, images=[str(self.image)])
        self.assertFalse(self.turns())
        first = ask(3)
        first.finished = True
        second = ask(4)
        self.assertNotEqual(first.thread_id, second.thread_id)
        self.assertEqual({}, self.server._conversation_threads)
        for method, params in self.calls:
            if method == "thread/start":
                self.assertTrue(params["ephemeral"])
                self.assertEqual([], params["dynamicTools"])
                self.assertEqual([], params["environments"])
                self.assertEqual("disabled", params["config"]["web_search"])
                self.assertEqual({"fixture": {"enabled": False}}, params["config"]["mcp_servers"])
        self.assertEqual(["checked excerpt\nExplain"] * 2, [t["input"][0]["text"] for t in self.turns()])

    def test_result_question_refuses_live_mcp_before_sending_text(self):
        def request(method, params, timeout):
            if method == "mcpServerStatus/list":
                return {"data": [{"runtimeStatus": "ready", "tools": {"fixture": {}}}]}
            return self.request(method, params, timeout)
        self.server._request = request
        policy = replace(execution_policy_for("Explain"), execution_mode=AgentExecutionMode.PLAN_ONLY)
        with self.assertRaisesRegex(RuntimeError, "external MCP capabilities"):
            self.server.start_task("question", "Explain", self.directory, execution_policy=policy,
                conversation_id="phone-planner-v1:answer:example", planner_evidence="excerpt")
        self.assertFalse(self.turns())

    def test_private_report_has_one_image_no_history_tools_or_persistent_thread(self):
        from codex_phone_policy import HEALTH_REPORT_POLICY, PRIVATE_REPORT_PREFIX, permits_host_tool
        scope = PRIVATE_REPORT_PREFIX + "fixture"
        policy = execution_policy_for("Transcribe this image", request_kind="screen_analysis")
        first = self.server.start_task("report", "Transcribe this image", self.directory, conversation_id=scope,
            image_paths=[str(self.image)], execution_policy=policy)
        initial = next(params for method, params in self.calls if method == "thread/start")
        self.assertTrue(initial["ephemeral"])
        self.assertEqual(HEALTH_REPORT_POLICY, initial["developerInstructions"])
        self.assertEqual([], initial["dynamicTools"])
        self.assertEqual("read-only", initial["sandbox"])
        self.assertEqual("disabled", initial["config"]["web_search"])
        self.assertEqual({"fixture": {"enabled": False}}, initial["config"]["mcp_servers"])
        self.assertFalse(permits_host_tool(scope, "galaxyssi_parallel_web_search"))
        self.assertEqual({}, self.server._conversation_threads)
        self.assertEqual("Transcribe this image", self.turns()[0]["input"][0]["text"])
        self.assertEqual(1, sum(item["type"] == "localImage" for item in self.turns()[0]["input"]))
        first.finished = True
        with self.assertRaisesRegex(ValueError, "exactly one"):
            self.server.start_task("no-image", "Transcribe this image", self.directory, conversation_id=scope,
                execution_policy=policy)

    def test_private_report_rejects_active_mcp_before_submitting_an_image(self):
        from codex_phone_policy import PRIVATE_REPORT_PREFIX

        def unisolated(method, params, timeout):
            if method == "mcpServerStatus/list":
                return {"data": [{"runtimeStatus": "ready", "tools": {"fixture": {}}}]}
            return self.request(method, params, timeout)

        self.server._request = unisolated
        with self.assertRaisesRegex(RuntimeError, "external MCP capabilities"):
            self.start(1, scope=PRIVATE_REPORT_PREFIX + "fixture")
        self.assertEqual([], self.turns())


if __name__ == "__main__":
    unittest.main()

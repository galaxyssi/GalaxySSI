import json
import os
import tempfile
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

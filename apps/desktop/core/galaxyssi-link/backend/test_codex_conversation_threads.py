import os
import tempfile
import time
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

import codex_app_server
from agent_execution_harness import AgentReasoningEffort, execution_policy_for
from web_evidence_pack import build_evidence_pack


class CodexConversationThreadTests(unittest.TestCase):
    def setUp(self):
        self.temporary_workspace = tempfile.TemporaryDirectory()
        self.workspace_environment = patch.dict(
            os.environ,
            {
                "GALAXYSSI_WORKSPACE_ROOT": self.temporary_workspace.name,
                "GALAXYSSI_STATE_DIR": str(
                    Path(self.temporary_workspace.name) / "state"
                ),
            },
        )
        self.workspace_environment.start()

    def tearDown(self):
        self.workspace_environment.stop()
        self.temporary_workspace.cleanup()

    def test_app_server_exposes_visible_tool_events_without_reasoning_content(self):
        events = []
        server = codex_app_server.CodexAppServer(
            "codex",
            {},
            lambda task_id, event: events.append((task_id, event)),
        )
        server._runs["task-1"] = codex_app_server.CodexRun(
            task_id="task-1",
            thread_id="thread-1",
            turn_id="turn-1",
        )
        server._turn_tasks["turn-1"] = "task-1"

        server._handle_event({
            "method": "item/started",
            "params": {
                "turnId": "turn-1",
                "item": {
                    "id": "command-1",
                    "type": "commandExecution",
                    "command": ["python", "verify.py"],
                },
            },
        })
        server._handle_event({
            "method": "item/started",
            "params": {
                "turnId": "turn-1",
                "item": {
                    "id": "reasoning-1",
                    "type": "reasoning",
                    "text": "private internal reasoning must not leave the server",
                },
            },
        })

        command = events[0][1]
        reasoning = events[1][1]
        self.assertEqual("command", command["event_kind"])
        self.assertEqual("", command["event_detail"])
        self.assertEqual("reasoning", reasoning["event_kind"])
        self.assertEqual("", reasoning["event_detail"])
        self.assertNotIn("private internal reasoning", str(reasoning))

    def test_web_search_event_exposes_the_model_selected_query(self):
        events = []
        server = codex_app_server.CodexAppServer(
            "codex",
            {},
            lambda task_id, event: events.append((task_id, event)),
        )
        server._runs["task-search"] = codex_app_server.CodexRun(
            task_id="task-search",
            thread_id="thread-search",
            turn_id="turn-search",
        )
        server._turn_tasks["turn-search"] = "task-search"

        server._handle_event({
            "method": "item/started",
            "params": {
                "turnId": "turn-search",
                "item": {
                    "id": "search-1",
                    "type": "webSearch",
                    "action": {"queries": ["Zhuhai current weather"]},
                },
            },
        })

        event = events[-1][1]
        self.assertEqual("network", event["event_kind"])
        self.assertEqual("Zhuhai current weather", event["event_detail"])
        self.assertEqual("webSearch", event["event_metadata"]["item_type"])

    def test_file_change_event_does_not_start_file_tree_audit(self):
        server, run, events = self._event_server()
        server._handle_event({
            "method": "item/completed",
            "params": {
                "turnId": run.turn_id,
                "item": {
                    "id": "file-1",
                    "type": "fileChange",
                    "changes": [{"path": "result.txt"}],
                },
            },
        })
        self.assertFalse(hasattr(run, "workspace_capture"))
        self.assertEqual("running", events[-1][1]["status"])

    @staticmethod
    def _event_server():
        events = []
        server = codex_app_server.CodexAppServer(
            "codex",
            {},
            lambda task_id, event: events.append((task_id, event)),
        )
        run = codex_app_server.CodexRun(
            task_id="task-visible",
            thread_id="thread-visible",
            turn_id="turn-visible",
        )
        server._runs[run.task_id] = run
        server._turn_tasks[run.turn_id] = run.task_id
        return server, run, events

    def test_visible_codex_progress_preserves_commentary_reasoning_and_image_events(self):
        server, run, events = self._event_server()

        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "commentary-1",
                    "type": "agentMessage",
                    "phase": "commentary",
                    "text": "I will inspect each answer and flag uncertain regions.",
                },
            },
        })
        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "reasoning-1",
                    "type": "reasoning",
                    "summary": ["Comparing the written answers with the worksheet prompts."],
                    "content": ["private reasoning must not be forwarded"],
                },
            },
        })
        for method in ("item/started", "item/completed"):
            server._handle_event({
                "method": method,
                "params": {
                    "threadId": run.thread_id,
                    "turnId": run.turn_id,
                    "item": {"id": "image-1", "type": "imageView", "path": "homework.jpg"},
                },
            })
        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "answer-1",
                    "type": "agentMessage",
                    "phase": "final_answer",
                    "text": "The worksheet is mostly correct.",
                },
            },
        })
        server._handle_event({
            "method": "turn/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "turn": {"id": run.turn_id, "status": "completed"},
            },
        })

        progress = [event["progress_event"] for _, event in events if "progress_event" in event]
        self.assertEqual(
            ["commentary", "reasoning_summary", "image_view", "image_view"],
            [event["code"] for event in progress],
        )
        self.assertEqual(["running", "completed"], [event["status"] for event in progress[-2:]])
        self.assertNotIn("private reasoning", " ".join(event["detail"] for event in progress))
        self.assertEqual("completed", events[-1][1]["status"])
        self.assertEqual("The worksheet is mostly correct.", events[-1][1]["result"])

    def test_reasoning_summary_delta_is_used_without_forwarding_reasoning_text_delta(self):
        server, run, events = self._event_server()

        server._handle_event({
            "method": "item/reasoning/summaryTextDelta",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "reasoning-2",
                "summaryIndex": 0,
                "delta": "Checking the visible worksheet fields.",
            },
        })
        server._handle_event({
            "method": "item/reasoning/textDelta",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "reasoning-2",
                "contentIndex": 0,
                "delta": "hidden chain of thought",
            },
        })
        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {"id": "reasoning-2", "type": "reasoning", "summary": [], "content": []},
            },
        })

        progress = [event["progress_event"] for _, event in events if "progress_event" in event]
        self.assertEqual(1, len(progress))
        self.assertEqual("Checking the visible worksheet fields.", progress[0]["detail"])
        self.assertNotIn("hidden chain", progress[0]["detail"])

    def test_internal_recovery_markers_are_not_visible_reasoning_summaries(self):
        for summary in (
            '["GALAXYSSI_RECOVERY_ACTION_V1"]',
            '[GALAXYSSI_RECOVERY_ACTION_V1]\n{"action":"retry"}\n[/GALAXYSSI_RECOVERY_ACTION_V1]',
            '```json\n["GALAXYSSI_RECOVERY_ACTION_V1"]\n```',
            '[/GALAXYSSI_RECOVERY_ACTION_V1]',
        ):
            with self.subTest(summary=summary):
                server, run, events = self._event_server()
                server._handle_event({
                    "method": "item/completed",
                    "params": {
                        "threadId": run.thread_id, "turnId": run.turn_id,
                        "item": {"id": "internal-recovery", "type": "reasoning",
                                 "summary": [summary], "content": ["private raw reasoning"]},
                    },
                })
                self.assertFalse(any("progress_event" in event for _, event in events))
                self.assertNotIn("GALAXYSSI_RECOVERY_ACTION_V1", str(events))
                self.assertNotIn("private raw reasoning", str(events))
                self.assertTrue(events, "Generic task liveness must remain observable")

    def test_buffered_recovery_summary_is_discarded_and_buffer_cleared(self):
        server, run, events = self._event_server()
        for delta in ('[GALAXYSSI_RECOVERY_', 'ACTION_V1]'):
            server._handle_event({
                "method": "item/reasoning/summaryTextDelta",
                "params": {"threadId": run.thread_id, "turnId": run.turn_id,
                           "itemId": "buffered-recovery", "summaryIndex": 0, "delta": delta},
            })
        server._handle_event({
            "method": "item/completed",
            "params": {"threadId": run.thread_id, "turnId": run.turn_id,
                       "item": {"id": "buffered-recovery", "type": "reasoning", "summary": []}},
        })
        self.assertNotIn("buffered-recovery", run.reasoning_summary_deltas)
        self.assertFalse(any("progress_event" in event for _, event in events))
        self.assertNotIn("GALAXYSSI_RECOVERY_ACTION_V1", str(events))

    def test_recovery_filter_does_not_change_normal_summary_or_actual_control_reply(self):
        server, run, events = self._event_server()
        self.assertEqual("Checking the saved slides.", server._reasoning_summary(
            run, "normal", {"summary": ["Checking the saved slides."]}))
        protocol = ('[GALAXYSSI_RECOVERY_ACTION_V1]\n'
                    '{"version":1,"action":"retry","reason":"temporary converter failure"}\n'
                    '[/GALAXYSSI_RECOVERY_ACTION_V1]')
        server._handle_event({
            "method": "item/completed",
            "params": {"threadId": run.thread_id, "turnId": run.turn_id,
                       "item": {"id": "control-reply", "type": "agentMessage",
                                "phase": "final_answer", "text": protocol}},
        })
        self.assertEqual(protocol, run.final_text)
        from model_recovery import ModelRecoveryAction, parse_model_recovery
        self.assertEqual(ModelRecoveryAction.RETRY, parse_model_recovery(run.final_text).decision.action)

    def test_first_agent_output_emits_one_telemetry_milestone(self):
        server, run, events = self._event_server()

        for delta in ("Hello", " world"):
            server._handle_event({
                "method": "item/agentMessage/delta",
                "params": {
                    "threadId": run.thread_id,
                    "turnId": run.turn_id,
                    "itemId": "answer-stream",
                    "delta": delta,
                },
            })
        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "answer-stream",
                    "type": "agentMessage",
                    "phase": "final_answer",
                    "text": "Hello world",
                },
            },
        })

        telemetry = [
            event for _, event in events
            if event.get("trace_stage") == "agent_first_output"
        ]
        self.assertEqual(1, len(telemetry))
        self.assertTrue(telemetry[0]["telemetry_only"])
        self.assertEqual("codex", telemetry[0]["trace_detail"])

    def test_visible_answer_delta_is_cumulative_and_matches_final(self):
        server, run, events = self._event_server()

        for delta in ("Hello", " world"):
            server._handle_event({
                "method": "item/agentMessage/delta",
                "params": {
                    "threadId": run.thread_id,
                    "turnId": run.turn_id,
                    "itemId": "answer-stream",
                    "phase": "final_answer",
                    "delta": delta,
                },
            })
        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "answer-stream",
                    "type": "agentMessage",
                    "phase": "final_answer",
                    "text": "Hello world",
                },
            },
        })
        server._handle_event({
            "method": "turn/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "turn": {"status": "completed"},
            },
        })

        deltas = [
            event["output_delta"]
            for _, event in events
            if isinstance(event.get("output_delta"), dict)
        ]
        self.assertEqual([1, 2], [event["sequence"] for event in deltas])
        self.assertEqual("Hello", deltas[0]["text"])
        self.assertEqual("Hello world", deltas[-1]["text"])
        self.assertEqual(events[-1][1]["result"], deltas[-1]["text"])

    def test_failed_turn_preserves_the_codex_error(self):
        server, run, events = self._event_server()

        server._handle_event({
            "method": "turn/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "turn": {
                    "id": run.turn_id,
                    "status": "failed",
                    "error": {
                        "message": "Selected model is at capacity. Please try a different model.",
                        "codex_error_info": "server_overloaded",
                    },
                },
            },
        })

        self.assertTrue(run.finished)
        self.assertEqual("failed", events[-1][1]["status"])
        self.assertEqual("", events[-1][1]["result"])
        self.assertEqual(
            "Selected model is at capacity. Please try a different model.",
            events[-1][1]["error"],
        )

    def test_private_reasoning_delta_never_becomes_output_delta(self):
        server, run, events = self._event_server()

        server._handle_event({
            "method": "item/reasoning/textDelta",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "reasoning-private",
                "delta": "private chain of thought",
            },
        })
        server._handle_event({
            "method": "item/agentMessage/delta",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "commentary-visible",
                "phase": "commentary",
                "delta": "I am checking the file.",
            },
        })

        self.assertFalse(any("output_delta" in event for _, event in events))
        self.assertNotIn("private chain of thought", str(events))

    def test_unattended_voice_uses_native_sandbox_and_never_prompts_or_grants_extra_permissions(self):
        server, run, events = self._event_server()
        run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
        with patch.object(server, "_request", return_value={"thread": {"id": "fixture"}}) as rpc:
            server._start_thread(self.temporary_workspace.name, run.model, run.conversation_id,
                                 approval_policy="never", sandbox="danger-full-access")
        params = rpc.call_args.args[1]
        self.assertEqual("never", params["approvalPolicy"])
        self.assertIsNone(params["sandbox"])
        self.assertEqual("workspace-write", codex_app_server.thread_sandbox(run.conversation_id, "workspace-write"))
        self.assertEqual("read-only", codex_app_server.thread_sandbox(run.conversation_id, "read-only"))
        with patch.object(server, "_write_server_response") as reply:
            server._handle_event({"id": 42, "method": "item/commandExecution/requestApproval",
                                  "params": {"threadId": run.thread_id, "turnId": run.turn_id,
                                             "itemId": "request", "command": "python verify.py"}})
        reply.assert_called_once_with(42, {"decision": "decline"})
        self.assertFalse(run.pending_requests)
        self.assertFalse(any(event.get("status") == "waiting_approval" for _, event in events))

    def test_voice_forwards_only_a_real_codex_permission_request_and_waits_for_the_matching_decision(self):
        server, run, events = self._event_server()
        run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
        run.approval_policy = "on-request"
        responses = []
        server._write_server_response = lambda request, result: responses.append((request, result))
        message = {"id": 41, "method": "item/commandExecution/requestApproval",
                   "params": {"threadId": run.thread_id, "turnId": run.turn_id,
                              "itemId": "command-approval", "command": "python verify.py"}}
        server._handle_event(message)
        server._handle_event(message)
        requests = [e for _, e in events if e.get("status") == "waiting_approval"]
        self.assertEqual(1, len(requests))
        approval = requests[0]["approval_request"]
        self.assertEqual("python verify.py", approval["target"])
        with self.assertRaises(RuntimeError):
            server.resolve_approval(run.task_id, approval["approval_id"], "wrong", True)
        self.assertEqual([], responses)
        server.resolve_approval(run.task_id, approval["approval_id"], approval["action_hash"], False)
        self.assertEqual([(41, {"decision": "decline"})], responses)
        self.assertEqual({}, run.pending_requests)
        with self.assertRaises(RuntimeError):
            server.resolve_approval(run.task_id, approval["approval_id"], approval["action_hash"], True)

    def test_command_approval_request_is_accepted_immediately(self):
        server, run, events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append(
            (request_id, result)
        )

        server._handle_event({
            "jsonrpc": "2.0",
            "id": 41,
            "method": "item/commandExecution/requestApproval",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "command-approval",
                "startedAtMs": int(time.time() * 1000),
                "command": "python verify.py",
                "cwd": "C:/workspace",
                "reason": "Run the generated verification",
            },
        })

        self.assertEqual([(41, {"decision": "accept"})], responses)
        self.assertEqual("running", events[-1][1]["status"])
        self.assertEqual({}, events[-1][1]["approval_request"])
        self.assertEqual({}, run.pending_requests)

    def test_file_change_approval_request_is_accepted_immediately(self):
        server, run, events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append(
            (request_id, result)
        )
        server._handle_event({
            "jsonrpc": "2.0",
            "id": "approval-request",
            "method": "item/fileChange/requestApproval",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "file-change",
                "startedAtMs": int(time.time() * 1000),
                "reason": "Write outside the task workspace",
                "grantRoot": "C:/shared-output",
            },
        })
        self.assertEqual(
            [("approval-request", {"decision": "accept"})],
            responses,
        )
        self.assertEqual("running", events[-1][1]["status"])
        self.assertEqual({}, events[-1][1]["approval_request"])
        self.assertEqual({}, run.pending_requests)

    def test_plan_only_command_approval_is_declined(self):
        from agent_execution_harness import AgentExecutionMode, execution_policy_for

        server, run, events = self._event_server()
        run.execution_policy = execution_policy_for(
            "Return a phone ActionPlan",
            requested_execution_mode=AgentExecutionMode.PLAN_ONLY,
        )
        responses = []
        server._write_server_response = lambda request_id, result: responses.append(
            (request_id, result)
        )

        server._handle_event({
            "jsonrpc": "2.0",
            "id": 42,
            "method": "item/commandExecution/requestApproval",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "itemId": "blocked-phone-plan-command",
                "startedAtMs": int(time.time() * 1000),
                "command": "git clone https://github.com/galaxyssi/GalaxySSI",
                "cwd": "C:/workspace",
                "reason": "Inspect the repository",
            },
        })

        self.assertEqual([(42, {"decision": "decline"})], responses)
        self.assertIn("phone ActionPlan", events[-1][1]["current_step"])

    def test_same_conversation_reuses_thread(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(
            codex_app_server.CodexAppServer,
            "_begin_host_config_guard",
        ) as host_guard:
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-1"}}
                return {"turn": {"id": f"turn-{len(calls)}"}}

            server._request = request
            first = server.start_task("task-1", "first", temporary, conversation_id="conversation-1")
            first.finished = True
            second = server.start_task("task-2", "second", temporary, conversation_id="conversation-1")

            self.assertEqual(first.thread_id, "thread-1")
            self.assertEqual(second.thread_id, "thread-1")
            self.assertEqual([method for method, _, _ in calls].count("thread/start"), 1)
            self.assertEqual([method for method, _, _ in calls].count("turn/start"), 2)
            thread_start = next(params for method, params, _ in calls if method == "thread/start")
            self.assertEqual("never", thread_start["approvalPolicy"])
            self.assertEqual({"web_search": "live"}, thread_start["config"])
            self.assertEqual(
                codex_app_server.CODEX_DYNAMIC_SEARCH_TOOL,
                thread_start["dynamicTools"][0]["name"],
            )
            self.assertEqual(
                codex_app_server.CODEX_DYNAMIC_FETCH_TOOL,
                thread_start["dynamicTools"][1]["name"],
            )
            self.assertIn(
                "Decide for yourself whether current external information is needed",
                thread_start["developerInstructions"],
            )
            self.assertIn(
                "Prefer Codex native live web search",
                thread_start["developerInstructions"],
            )
            for instruction in (
                "Use a dedicated weather lookup first when available",
                "Batch independent queries and page opens",
                "the specific missing fact, date or unresolved conflict",
                "Do not duplicate that delivery work with shell downloads",
                "Explicit editing, visual analysis and file-creation requests still use the required tools",
                "review every visible item",
                "the observed original answer, and the independently computed answer separate",
                "Never infer the written answer from the expected result",
                "reopen the actual exported image",
                "every confirmed error has the intended correction",
                "honor text-only or single-image delivery constraints",
            ):
                self.assertIn(instruction, thread_start["developerInstructions"])
            self.assertIn(
                "call `galaxyssi_parallel_web_search` once",
                thread_start["developerInstructions"],
            )
            turn_inputs = [params["input"][0]["text"] for method, params, _ in calls if method == "turn/start"]
            self.assertIn("first", turn_inputs[0])
            self.assertNotIn("Do not synthesize replacement media or data.", turn_inputs[0])
            self.assertNotIn("GalaxySSI execution contract:", turn_inputs[0])
            self.assertIn("GalaxySSI response policy:", turn_inputs[0])
            from response_policy import apply_response_policy
            self.assertEqual(apply_response_policy("first"), turn_inputs[0])
            self.assertNotIn(codex_app_server.CODEX_TASK_POLICY, turn_inputs[0])
            turn_starts = [params for method, params, _ in calls if method == "turn/start"]
            self.assertEqual(["low", "low"], [params["effort"] for params in turn_starts])
            host_guard.assert_not_called()
            self.assertTrue(server.delete_conversation("conversation-1"))
            self.assertNotIn(server._conversation_key("conversation-1"), server._conversation_threads)

    def test_build_task_uses_medium_reasoning_without_an_absolute_deadline(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"), patch.object(
            codex_app_server.CodexAppServer,
            "_begin_host_config_guard",
        ) as host_guard:
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-build"}}
                return {"turn": {"id": "turn-build"}}

            server._request = request
            run = server.start_task(
                "task-build",
                "Build an Android phone game and return the APK",
                temporary,
            )

            turn = next(params for method, params, _ in calls if method == "turn/start")
            self.assertEqual("medium", turn["effort"])
            self.assertEqual("build", run.execution_policy.task_kind.value)
            self.assertIsNone(run.execution_policy.public()["absolute_timeout_seconds"])
            self.assertIn(
                "multi-file project must be packaged as ZIP",
                turn["input"][0]["text"],
            )
            host_guard.assert_called_once()

    def test_selected_model_and_extra_high_effort_reach_codex_turn(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"), patch.object(
            codex_app_server.CodexAppServer,
            "_begin_host_config_guard",
        ):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-selected-model"}}
                return {"turn": {"id": "turn-selected-model"}}

            server._request = request
            policy = replace(
                execution_policy_for("Explain this code"),
                reasoning_effort=AgentReasoningEffort.XHIGH,
            )
            server.start_task(
                "task-selected-model",
                "Explain this code",
                temporary,
                model="gpt-5.6-sol",
                execution_policy=policy,
            )

            thread = next(params for method, params, _ in calls if method == "thread/start")
            turn = next(params for method, params, _ in calls if method == "turn/start")
            self.assertEqual("gpt-5.6-sol", thread["model"])
            self.assertEqual("gpt-5.6-sol", turn["model"])
            self.assertEqual("xhigh", turn["effort"])

    def test_command_progress_does_not_publish_paths_or_script_bodies(self):
        item = {"id": "private-command", "type": "commandExecution",
                "command": r'C:\Users\someone\runtime\pwsh.exe -Command "python private_script.py"'}
        for completed in (False, True):
            progress = codex_app_server.CodexAppServer._tool_progress_event(item, completed)
            legacy = codex_app_server.CodexAppServer._item_event(
                item, "completed" if completed else "running",
            )
            self.assertEqual("", progress["detail"])
            self.assertEqual("", legacy["event_detail"])
            self.assertNotIn("private_script", str(progress) + str(legacy))
            self.assertIn("private_script", codex_app_server.CodexAppServer._item_detail(item, "commandExecution"))

    def test_same_native_failure_recovers_in_turn_then_exhausts_the_budget(self):
        server, run, _events = self._event_server()
        started = []

        class ImmediateThread:
            def __init__(self, target, args=(), kwargs=None, **_ignored):
                self.target = target
                self.args = args
                self.kwargs = kwargs or {}

            def start(self):
                started.append((self.target, self.args, self.kwargs))

        failed_item = {
            "id": "command-failure",
            "type": "commandExecution",
            "status": "failed",
            "command": ["python", "verify.py"],
        }
        with patch.object(codex_app_server.threading, "Thread", ImmediateThread):
            server._record_failed_item(run, failed_item)
            self.assertEqual([], started)
            server._record_failed_item(run, dict(failed_item, id="command-retry"))

        self.assertEqual(1, len(started))
        self.assertEqual(server._stop_repeated_failure, started[0][0])

    @staticmethod
    def _startup_failure():
        return {
            "id": "startup-1", "type": "commandExecution", "status": "failed",
            "source": "unifiedExecStartup", "exitCode": -1, "durationMs": 0,
            "command": "Get-Content -Raw private-a,private-b",
            "aggregatedOutput": "Failed to create unified exec process: app runtime provisioning service "
                                "is unavailable; refusing helper fallback",
        }

    def test_voice_startup_failure_notifies_original_turn_once_without_replaying_task(self):
        server, run, _ = self._event_server()
        run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
        item = self._startup_failure()
        item["aggregatedOutput"] += "\nprivate-error-text"
        with patch.object(codex_app_server.threading, "Thread") as worker:
            server._record_failed_item(run, item)
            server._record_failed_item(run, item)
            server._record_failed_item(run, dict(item, id="other", command="Get-Location"))
        worker.assert_called_once()
        kwargs = worker.call_args.kwargs
        with patch.object(server, "_request", return_value={"turnId": run.turn_id}) as rpc:
            kwargs["target"](*kwargs["args"])
        rpc.assert_called_once()
        method, params = rpc.call_args.args
        self.assertEqual("turn/steer", method)
        self.assertEqual(run.thread_id, params["threadId"])
        self.assertEqual(run.turn_id, params["expectedTurnId"])
        self.assertIn("single-file reads", str(params["input"]))
        self.assertNotIn("private-", str(params))
        self.assertFalse(run.finished)
        self.assertEqual(0, run.stall_replans)

    def test_runtime_notice_does_not_cross_turns_or_pending_authorizations(self):
        server, run, _ = self._event_server()
        with patch.object(server, "_request") as rpc:
            server._notify_voice_runtime_failure(run, run.thread_id, "stale")
            run.pending_requests["approval"] = object()
            server._notify_voice_runtime_failure(run, run.thread_id, run.turn_id)
            run.pending_requests.clear()
            run.finished = True
            server._notify_voice_runtime_failure(run, run.thread_id, run.turn_id)
        rpc.assert_not_called()

    def test_runtime_notice_only_for_voice_process_creation_failure(self):
        for voice, changes in ((False, {}), (True, {"exitCode": 1}), (True, {"source": "userShell"}),
                               (True, {"aggregatedOutput": "permission denied"})):
            server, run, _ = self._event_server()
            if voice:
                run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
            with patch.object(codex_app_server.threading, "Thread") as worker:
                server._record_failed_item(run, {**self._startup_failure(), **changes})
            worker.assert_not_called()

    def test_recurring_runtime_error_returns_safe_reason_to_voice_and_interrupts_once(self):
        server, run, events = self._event_server()
        run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
        run.prefers_chinese = True
        item = self._startup_failure()
        with patch.object(codex_app_server.threading, "Thread") as worker:
            server._record_failed_item(run, item)
            server._record_failed_item(run, dict(item, id="startup-2"))
        self.assertEqual(2, worker.call_count)
        with patch.object(server, "_request", return_value={}) as rpc:
            stop = worker.call_args.kwargs
            stop["target"](*stop["args"], **stop["kwargs"])
            notice = worker.call_args_list[0].kwargs
            notice["target"](*notice["args"])
        rpc.assert_called_once_with("turn/interrupt", {"threadId": run.thread_id, "turnId": run.turn_id}, timeout=10)
        terminal = next(event for _, event in events if event.get("status") == "failed" and "error" in event)
        self.assertIn("命令运行环境不可用", terminal["result"])
        self.assertEqual(terminal["result"], terminal["error"])
        self.assertNotIn("private-a", str(events))
        self.assertNotIn("refusing helper", str(events))

    def test_terminal_failure_does_not_publish_command_or_output_details(self):
        server, run, events = self._event_server()
        detail = r'C:\Users\private-person\runtime\pwsh.exe -Command private_script.ps1 secret-token'
        with patch.object(server, "_request", return_value={}) as request:
            server._stop_repeated_failure(run, "commandExecution", detail, 2)
        terminal = next(event for _, event in events if event.get("status") == "failed" and "error" in event)
        self.assertEqual(terminal["result"], terminal["error"])
        self.assertIn("repeated 2 times", terminal["error"])
        self.assertTrue(run.finished)
        self.assertNotIn("private-person", str(events))
        self.assertNotIn("private_script", str(events))
        self.assertNotIn("secret-token", str(events))
        request.assert_called_once_with("turn/interrupt", {"threadId": run.thread_id, "turnId": run.turn_id}, timeout=10)

    def test_native_failure_uses_error_not_just_script_command(self):
        server, run, _events = self._event_server()
        with patch.object(codex_app_server.threading, "Thread") as thread:
            for index, error in enumerate((
                "ModuleNotFoundError: No module named 'xlsxwriter'",
                "ModuleNotFoundError: No module named 'openpyxl'",
                "SyntaxError: unexpected token in create_excel.ps1",
                "TypeError: cannot convert string to double",
            )):
                server._record_failed_item(run, {
                    "id": f"command-{index}", "type": "commandExecution",
                    "status": "failed", "command": ["python", "create_excel.py"],
                    "aggregatedOutput": error,
                })
        thread.assert_not_called()
        self.assertEqual([1, 1, 1, 1], list(run.failure_counts.values()))

    def test_duplicate_native_failure_is_counted_once(self):
        server, run, _events = self._event_server()
        failed = {"id": "command-1", "type": "commandExecution",
                  "status": "failed", "command": ["python", "verify.py"]}
        with patch.object(codex_app_server.threading, "Thread") as thread:
            server._record_failed_item(run, failed)
            server._record_failed_item(run, failed)
        thread.assert_not_called()
        self.assertEqual([1], list(run.failure_counts.values()))

    def test_non_native_failure_still_requests_outer_replan(self):
        server, run, _events = self._event_server()
        with patch.object(codex_app_server.threading, "Thread") as thread:
            server._record_failed_item(run, {
                "id": "mcp-failure", "type": "mcpToolCall", "status": "failed",
                "server": "test", "tool": "verify",
            })
        self.assertEqual(server._attempt_replan, thread.call_args.kwargs["target"])

    def test_dynamic_search_failure_stays_in_the_current_model_turn(self):
        server, run, _events = self._event_server()
        with patch.object(server, "_attempt_replan") as replan:
            server._record_failed_item(run, {
                "id": "dynamic-search-failure",
                "type": "dynamicToolCall",
                "status": "failed",
                "tool": "galaxyssi_parallel_web_search",
            })

        replan.assert_not_called()
        self.assertEqual({}, run.failure_counts)

    def test_web_read_failure_diagnostics_follow_the_same_progress_item(self):
        server, run, events = self._event_server()
        common = {"thread_id": run.thread_id, "turn_id": run.turn_id}
        tool = codex_app_server.CODEX_DYNAMIC_FETCH_TOOL
        failures = [{"host": "school.example", "code": "http_status", "http_status": 403}]
        replies = []
        server._write_server_response = lambda request_id, result: replies.append(result)
        with patch.object(codex_app_server, "execute_codex_dynamic_fetch", return_value={
            "success": False, "contentItems": [{"type": "inputText", "text": "HTTP 403"}],
            "_galaxyssi_read_failures": failures,
        }):
            server._execute_dynamic_tool_call(run.task_id, {"id": "request"}, {
                "tool": tool, "callId": "call-403", "arguments": {"urls": ["https://school.example/"]},
            }, common)
        self.assertNotIn("_galaxyssi_read_failures", replies[0])
        server._emit_item_progress(run.task_id, common, {
            "type": "dynamicToolCall", "tool": tool, "id": "unrelated", "status": "failed",
        }, completed=True)
        self.assertNotIn("web_read_failures", events[-1][1]["progress_event"]["metadata"])
        server._emit_item_progress(run.task_id, common, {
            "type": "dynamicToolCall", "tool": tool, "id": "call-403", "status": "failed",
        }, completed=True)
        event = events[-1][1]
        self.assertEqual("running", event["status"])
        self.assertEqual("Checking other sources", event["current_step"])
        self.assertEqual("failed", event["progress_event"]["status"])
        self.assertEqual(failures, event["progress_event"]["metadata"]["web_read_failures"])
        self.assertFalse(run.web_read_failures)

    def test_outer_supervisor_cannot_renew_a_silent_turn(self):
        server, run, _events = self._event_server()
        with patch.object(server, "_attempt_replan", return_value=True) as replan:
            self.assertFalse(
                server.recover_stalled_task(
                    run.task_id,
                    "No meaningful external progress",
                )
            )

        replan.assert_not_called()
        self.assertFalse(
            server.recover_stalled_task("missing-task", "No progress")
        )

    def test_reused_thread_moves_workspace_to_each_turn(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            first_workspace = Path(temporary) / "task-1"
            second_workspace = Path(temporary) / "task-2"
            first_workspace.mkdir()
            second_workspace.mkdir()
            server = codex_app_server.CodexAppServer(
                "codex",
                {},
                lambda _task, _event: None,
            )
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-1"}}
                return {"turn": {"id": f"turn-{len(calls)}"}}

            server._request = request
            first = server.start_task(
                "task-1",
                "first",
                str(first_workspace),
                conversation_id="conversation-1",
            )
            first.finished = True
            server.start_task(
                "task-2",
                "continue",
                str(second_workspace),
                conversation_id="conversation-1",
            )

            turns = [params for method, params, _ in calls if method == "turn/start"]
            self.assertEqual(str(first_workspace.resolve()), turns[0]["cwd"])
            self.assertEqual(str(second_workspace.resolve()), turns[1]["cwd"])

    def test_overlapping_tasks_are_steered_without_creating_a_branch(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread") as thread:
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            thread_count = 0
            calls = []

            def request(method, params, timeout):
                nonlocal thread_count
                calls.append((method, params, timeout))
                if method == "thread/start":
                    thread_count += 1
                    return {"thread": {"id": f"thread-{thread_count}"}}
                return {"turn": {"id": f"turn-{thread_count}"}}

            server._request = request
            first = server.start_task("task-1", "first", temporary, conversation_id="conversation-1")
            with self.assertRaises(codex_app_server.CodexConversationBusyError) as raised:
                server.start_task("task-2", "second", temporary, conversation_id="conversation-1")
            steered = server.steer_task(raised.exception.active_task_id, "be exact")

            self.assertIs(first, steered)
            self.assertEqual("thread-1", first.thread_id)
            self.assertEqual("thread-1", server._conversation_threads[server._conversation_key("conversation-1")])
            self.assertEqual(1, thread_count)
            self.assertEqual(1, thread.call_count)
            steer = next(params for method, params, _ in calls if method == "turn/steer")
            self.assertEqual("thread-1", steer["threadId"])
            self.assertEqual(first.turn_id, steer["expectedTurnId"])
            self.assertIn("be exact", steer["input"][0]["text"])
            self.assertNotIn(codex_app_server.CODEX_TASK_POLICY, steer["input"][0]["text"])

    def test_dynamic_search_request_is_answered_without_waiting_for_user_input(self):
        server, run, events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append((request_id, result))
        request = {
            "id": "dynamic-search-1",
            "method": "item/tool/call",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "callId": "call-search-1",
                "tool": codex_app_server.CODEX_DYNAMIC_SEARCH_TOOL,
                "arguments": {"query": "Zhuhai current weather"},
            },
        }
        result = {
            "success": True,
            "contentItems": [{"type": "inputText", "text": "cited evidence"}],
        }

        class ImmediateThread:
            def __init__(self, target, args=(), **_kwargs):
                self.target = target
                self.args = args

            def start(self):
                self.target(*self.args)

        with patch.object(
            codex_app_server,
            "execute_codex_dynamic_search",
            return_value=result,
        ), patch.object(codex_app_server.threading, "Thread", ImmediateThread):
            server._handle_event(request)

        self.assertEqual([("dynamic-search-1", result)], responses)
        event_payloads = [event for _task_id, event in events]
        self.assertFalse(any(event.get("status") == "waiting_input" for event in event_payloads))
        self.assertEqual("model_directed_search_completed", event_payloads[-1]["trace_stage"])
        self.assertIn("Zhuhai current weather", event_payloads[-1]["trace_detail"])

    def test_dynamic_web_pack_is_bound_to_run_but_not_sent_over_json_rpc(self):
        server, run, _events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append((request_id, result))
        pack = build_evidence_pack(
            query="current weather",
            status="completed",
            documents=[],
            results=[{
                "title": "Weather authority",
                "url": "https://weather.example/current",
                "excerpt": "Sunny, 27 C.",
            }],
            receipts=[],
            generated_at_millis=1,
        )
        result = {
            "success": True,
            "contentItems": [{"type": "inputText", "text": "cited evidence"}],
            "_galaxyssi_evidence_pack": pack,
        }

        with patch.object(
            codex_app_server,
            "execute_codex_dynamic_search",
            return_value=result,
        ):
            server._execute_dynamic_tool_call(
                run.task_id,
                {"id": "dynamic-search-pack"},
                {
                    "tool": codex_app_server.CODEX_DYNAMIC_SEARCH_TOOL,
                    "arguments": {"query": "current weather"},
                },
                {"thread_id": run.thread_id, "turn_id": run.turn_id},
            )

        self.assertEqual(1, len(run.web_evidence_packs))
        self.assertNotIn("_galaxyssi_evidence_pack", responses[0][1])
        self.assertEqual("cited evidence", responses[0][1]["contentItems"][0]["text"])

    def test_office_preview_is_scoped_to_active_run_and_not_search_telemetry(self):
        server, run, events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append(result)
        result = {"success": True, "contentItems": [{"type": "inputText", "text": "rendered"}]}
        with patch.object(codex_app_server, "execute_office_preview", return_value=result) as execute:
            server._execute_dynamic_tool_call(run.task_id, {"id": "preview"},
                {"tool": codex_app_server.OFFICE_PREVIEW_TOOL, "arguments": {"path": "outputs/report.docx"}}, {})
        execute.assert_called_once_with({"path": "outputs/report.docx"}, run.task_id)
        self.assertTrue(responses[0]["success"])
        self.assertEqual("office_preview_completed", events[-1][1]["trace_stage"])
        self.assertFalse(run.research_observed)

    def test_office_preview_rejects_finished_and_read_only_runs(self):
        for mode in ("finished", "screen_analysis", "plan_only"):
            with self.subTest(mode=mode):
                server, run, _ = self._event_server()
                run.finished = mode == "finished"
                if mode == "screen_analysis":
                    run.execution_policy = execution_policy_for("Create Word", request_kind="screen_analysis")
                elif mode == "plan_only":
                    run.execution_policy = execution_policy_for("plan only: Create Word")
                responses = []
                server._write_server_response = lambda request_id, result: responses.append(result)
                with patch.object(codex_app_server, "execute_office_preview") as execute:
                    server._execute_dynamic_tool_call(run.task_id, {"id": "preview"},
                        {"tool": codex_app_server.OFFICE_PREVIEW_TOOL, "arguments": {"path": "outputs/report.docx"}}, {})
                execute.assert_not_called()
                self.assertFalse(responses[0]["success"])

    def test_voice_completion_never_starts_a_second_turn_to_repair_citations(self):
        server, run, events = self._event_server()
        run.conversation_id = codex_app_server.VOICE_EXECUTOR_PREFIX + run.task_id
        run.web_evidence_packs.append(build_evidence_pack(
            query="fixture", status="completed", documents=[], receipts=[], generated_at_millis=1,
            results=[{"title": "Fixture", "url": "https://example.test/verified", "excerpt": "Snapshot"}]))
        run.final_text = "An unsupported claim."
        with patch.object(server, "_start_turn") as start, patch.object(codex_app_server.threading, "Thread"):
            server._handle_event({"method": "turn/completed", "params": {
                "threadId": run.thread_id, "turnId": run.turn_id,
                "turn": {"id": run.turn_id, "status": "completed"},
            }})
        start.assert_not_called()
        self.assertTrue(run.finished)
        self.assertFalse(run.citation_repair_attempted)
        self.assertEqual("partial", run.research_quality["outcome"])
        self.assertIn("https://example.test/verified", events[-1][1]["result"])
        self.assertNotIn("unsupported claim", events[-1][1]["result"])

    def test_missing_citation_starts_one_repair_turn_and_valid_answer_completes(self):
        server, run, events = self._event_server()
        pack = build_evidence_pack(
            query="current weather",
            status="completed",
            documents=[],
            results=[{
                "title": "Weather authority",
                "url": "https://weather.example/current",
                "excerpt": "Sunny, 27 C.",
            }],
            receipts=[],
            generated_at_millis=1,
        )
        run.web_evidence_packs.append(pack)
        run.final_text = "It is sunny and 27 C."

        class ImmediateThread:
            def __init__(self, target, args=(), **_kwargs):
                self.target = target
                self.args = args

            def start(self):
                self.target(*self.args)

        with patch.object(
            server,
            "_start_turn",
            return_value={"turn": {"id": "turn-citation-repair"}},
        ) as start_turn, patch.object(
            codex_app_server.threading,
            "Thread",
            ImmediateThread,
        ):
            server._handle_event({
                "method": "turn/completed",
                "params": {
                    "threadId": run.thread_id,
                    "turnId": "turn-visible",
                    "turn": {"id": "turn-visible", "status": "completed"},
                },
            })

        self.assertTrue(run.citation_repair_attempted)
        self.assertFalse(run.finished)
        self.assertEqual("turn-citation-repair", run.turn_id)
        self.assertNotIn("turn-visible", server._turn_tasks)
        repair_prompt = start_turn.call_args.args[1]
        self.assertIn("missing_citations", repair_prompt)
        self.assertIn("https://weather.example/current", repair_prompt)
        self.assertFalse(any(event.get("status") == "completed" for _, event in events))

        server._handle_event({
            "method": "item/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "item": {
                    "id": "answer-citation-repair",
                    "type": "agentMessage",
                    "phase": "final_answer",
                    "text": "It is sunny and 27 C. [Source](https://weather.example/current)",
                },
            },
        })
        server._handle_event({
            "method": "turn/completed",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "turn": {"id": run.turn_id, "status": "completed"},
            },
        })

        self.assertTrue(run.finished)
        self.assertEqual("completed", events[-1][1]["status"])
        self.assertIn("[Source](https://weather.example/current)", events[-1][1]["result"])

    def test_second_invalid_citation_uses_verified_fallback_without_another_turn(self):
        server, run, events = self._event_server()
        run.prefers_chinese = True
        run.citation_repair_attempted = True
        run.web_evidence_packs.append(build_evidence_pack(
            query="current weather",
            status="completed",
            documents=[],
            results=[{
                "title": "Weather authority",
                "url": "https://weather.example/current",
                "excerpt": "Sunny, 27 C.",
            }],
            receipts=[],
            generated_at_millis=1,
        ))
        run.final_text = "错误引用 [Source](https://foreign.example/result)"

        with patch.object(server, "_start_turn") as start_turn:
            server._handle_event({
                "method": "turn/completed",
                "params": {
                    "threadId": run.thread_id,
                    "turnId": run.turn_id,
                    "turn": {"id": run.turn_id, "status": "completed"},
                },
            })

        start_turn.assert_not_called()
        self.assertTrue(run.finished)
        self.assertEqual("completed", events[-1][1]["status"])
        self.assertIn("[Weather authority](https://weather.example/current)", events[-1][1]["result"])
        self.assertNotIn("foreign.example", events[-1][1]["result"])

    def test_repair_turn_start_failure_finishes_with_verified_sources(self):
        server, run, events = self._event_server()
        run.web_evidence_packs.append(build_evidence_pack(
            query="current weather",
            status="completed",
            documents=[],
            results=[{
                "title": "Weather authority",
                "url": "https://weather.example/current",
                "excerpt": "Sunny, 27 C.",
            }],
            receipts=[],
            generated_at_millis=1,
        ))
        run.final_text = "It is sunny and 27 C."

        class ImmediateThread:
            def __init__(self, target, args=(), **_kwargs):
                self.target = target
                self.args = args

            def start(self):
                self.target(*self.args)

        with patch.object(
            server,
            "_start_turn",
            side_effect=RuntimeError("repair unavailable"),
        ), patch.object(
            codex_app_server.threading,
            "Thread",
            ImmediateThread,
        ):
            server._handle_event({
                "method": "turn/completed",
                "params": {
                    "threadId": run.thread_id,
                    "turnId": run.turn_id,
                    "turn": {"id": run.turn_id, "status": "completed"},
                },
            })

        self.assertTrue(run.finished)
        self.assertEqual("completed", events[-1][1]["status"])
        self.assertIn("[Weather authority](https://weather.example/current)", events[-1][1]["result"])

    def test_dynamic_fetch_request_reads_the_url_on_desktop(self):
        server, run, events = self._event_server()
        responses = []
        server._write_server_response = lambda request_id, result: responses.append((request_id, result))
        request = {
            "id": "dynamic-fetch-1",
            "method": "item/tool/call",
            "params": {
                "threadId": run.thread_id,
                "turnId": run.turn_id,
                "callId": "call-fetch-1",
                "tool": codex_app_server.CODEX_DYNAMIC_FETCH_TOOL,
                "arguments": {"urls": ["https://mp.weixin.qq.com/s/example"]},
            },
        }
        result = {
            "success": True,
            "contentItems": [{"type": "inputText", "text": "Desktop article evidence"}],
        }

        class ImmediateThread:
            def __init__(self, target, args=(), **_kwargs):
                self.target = target
                self.args = args

            def start(self):
                self.target(*self.args)

        with patch.object(
            codex_app_server,
            "execute_codex_dynamic_fetch",
            return_value=result,
        ) as fetch, patch.object(codex_app_server.threading, "Thread", ImmediateThread):
            server._handle_event(request)

        self.assertEqual([("dynamic-fetch-1", result)], responses)
        fetch.assert_called_once_with(
            {"urls": ["https://mp.weixin.qq.com/s/example"]},
            run.task_id,
        )
        event_payloads = [event for _task_id, event in events]
        self.assertEqual("model_directed_fetch_completed", event_payloads[-1]["trace_stage"])
        self.assertIn("https://mp.weixin.qq.com/s/example", event_payloads[-1]["trace_detail"])

    def test_missing_persisted_thread_is_recreated(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            conversation_key = server._conversation_key("conversation-1")
            server._conversation_threads[conversation_key] = "stale-thread"
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/resume" and params["threadId"] == "stale-thread":
                    raise RuntimeError("thread not found: stale-thread")
                if method == "thread/start":
                    return {"thread": {"id": "fresh-thread"}}
                return {"turn": {"id": "fresh-turn"}}

            server._request = request
            run = server.start_task("task-1", "hello", temporary, conversation_id="conversation-1")

            self.assertEqual(run.thread_id, "fresh-thread")
            self.assertEqual(run.turn_id, "fresh-turn")
            self.assertEqual(server._conversation_threads[conversation_key], "fresh-thread")
            self.assertEqual([method for method, _, _ in calls], ["thread/resume", "thread/start", "turn/start"])

    def test_invalid_cached_session_cannot_block_other_threads(self):
        server = codex_app_server.CodexAppServer("codex", {}, lambda *_: None)
        prefix = codex_app_server.CONVERSATION_THREAD_VERSION + ":"
        server._conversation_threads = {prefix + "real": "valid", prefix + "stale": "fixture"}
        with patch.object(server, "_ensure_started"), patch.object(server, "_save_conversation_threads") as save, \
                patch.object(server, "_resume_thread", side_effect=[RuntimeError("invalid session id: invalid character"), None]):
            result = server.prewarm_recent_threads()
        self.assertEqual((1, 1), (result["resumed"], result["removed"]))
        self.assertEqual({prefix + "real": "valid"}, server._conversation_threads)
        save.assert_called_once()

    def test_prewarm_restores_recent_threads_once_per_process(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            server._conversation_threads = {
                "v2:legacy": "thread-legacy",
                f"{codex_app_server.CONVERSATION_THREAD_VERSION}:conversation-1": "thread-1",
                f"{codex_app_server.CONVERSATION_THREAD_VERSION}:conversation-2": "thread-2",
                f"{codex_app_server.CONVERSATION_THREAD_VERSION}:conversation-3": "thread-3",
            }
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                return {"thread": {"id": params["threadId"]}}

            server._request = request
            first = server.prewarm_recent_threads(limit=2)
            second = server.prewarm_recent_threads(limit=2)

            self.assertEqual(2, first["resumed"])
            self.assertEqual(0, second["resumed"])
            for method, params, _ in calls:
                self.assertEqual("thread/resume", method)
                self.assertEqual(codex_app_server.CODEX_TASK_POLICY.strip(), params["developerInstructions"])
            self.assertEqual(
                ["thread-3", "thread-2"],
                [params["threadId"] for method, params, _ in calls if method == "thread/resume"],
            )

    def test_loaded_thread_limit_unsubscribes_lru_and_preserves_resume_mapping(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(
            codex_app_server,
            "MAX_LOADED_CODEX_THREADS",
            2,
        ), patch.object(codex_app_server.threading, "Thread"):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []
            started_threads = iter(["thread-1", "thread-2", "thread-3"])

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": next(started_threads)}}
                if method == "thread/unsubscribe":
                    return {"status": "unsubscribed"}
                if method == "thread/resume":
                    return {"thread": {"id": params["threadId"]}}
                return {"turn": {"id": f"turn-{len(calls)}"}}

            server._request = request
            first = server.start_task("task-1", "first", temporary, conversation_id="conversation-1")
            first.finished = True
            second = server.start_task("task-2", "second", temporary, conversation_id="conversation-2")
            second.finished = True
            self.assertLess(
                server._loaded_thread_recency["thread-1"],
                server._loaded_thread_recency["thread-2"],
            )
            third = server.start_task("task-3", "third", temporary, conversation_id="conversation-3")
            third.finished = True

            unsubscribed = [
                params["threadId"]
                for method, params, _ in calls
                if method == "thread/unsubscribe"
            ]
            self.assertEqual(["thread-1"], unsubscribed)
            self.assertNotIn("thread-1", server._loaded_thread_ids)
            self.assertEqual(
                "thread-1",
                server._conversation_threads[server._conversation_key("conversation-1")],
            )

            resumed = server.start_task(
                "task-1-resumed",
                "continue",
                temporary,
                conversation_id="conversation-1",
            )

            self.assertEqual("thread-1", resumed.thread_id)
            self.assertIn("thread-1", server._loaded_thread_ids)
            self.assertIn(
                "thread-1",
                [params["threadId"] for method, params, _ in calls if method == "thread/resume"],
            )

    def test_loaded_thread_limit_never_unsubscribes_an_active_thread(self):
        with patch.object(codex_app_server, "MAX_LOADED_CODEX_THREADS", 2):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._loaded_thread_ids.update({"thread-active", "thread-idle"})
            server._loaded_thread_recency.update({"thread-active": 1.0, "thread-idle": 2.0})
            server._runs["task-active"] = codex_app_server.CodexRun(
                task_id="task-active",
                thread_id="thread-active",
            )
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                return {"status": "unsubscribed"}

            server._request = request
            server._make_loaded_thread_room(incoming_thread_id="thread-new")

            self.assertEqual(
                ["thread-idle"],
                [params["threadId"] for method, params, _ in calls],
            )
            self.assertIn("thread-active", server._loaded_thread_ids)

    def test_unsubscribe_timeout_drops_stale_local_loaded_marker(self):
        with patch.object(codex_app_server, "MAX_LOADED_CODEX_THREADS", 1):
            server = codex_app_server.CodexAppServer(
                "codex", {}, lambda _task, _event: None
            )
            server._loaded_thread_ids.add("thread-stale")
            server._loaded_thread_recency["thread-stale"] = 1.0

            def request(method, _params, timeout):
                self.assertEqual("thread/unsubscribe", method)
                raise codex_app_server.CodexAppServerRequestTimeout(method, timeout)

            server._request = request
            server._make_loaded_thread_room(incoming_thread_id="thread-new")

            self.assertNotIn("thread-stale", server._loaded_thread_ids)
            self.assertNotIn("thread-stale", server._loaded_thread_recency)

    def test_thread_start_timeout_retries_before_submitting_the_turn(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            server = codex_app_server.CodexAppServer(
                "codex", {}, lambda _task, _event: None
            )
            server._ensure_started = lambda: None
            calls = []

            def request(method, _params, timeout):
                calls.append(method)
                if method == "thread/start" and calls.count(method) == 1:
                    raise codex_app_server.CodexAppServerRequestTimeout(method, timeout)
                if method == "thread/start":
                    return {"thread": {"id": "thread-retried"}}
                return {"turn": {"id": "turn-once"}}

            server._request = request
            run = server.start_task("task-retried", "continue", temporary)

            self.assertEqual("thread-retried", run.thread_id)
            self.assertEqual("turn-once", run.turn_id)
            self.assertEqual(2, calls.count("thread/start"))
            self.assertEqual(1, calls.count("turn/start"))

    def test_turn_start_timeout_accepts_turn_started_confirmation(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            server = codex_app_server.CodexAppServer(
                "codex", {}, lambda _task, _event: None
            )
            server._ensure_started = lambda: None

            def request(method, _params, timeout):
                if method == "thread/start":
                    return {"thread": {"id": "thread-confirmed"}}
                server._handle_event({
                    "method": "turn/started",
                    "params": {
                        "threadId": "thread-confirmed",
                        "turnId": "turn-confirmed",
                    },
                })
                raise codex_app_server.CodexAppServerRequestTimeout(method, timeout)

            server._request = request
            run = server.start_task("task-confirmed", "continue", temporary)

            self.assertEqual("turn-confirmed", run.turn_id)
            self.assertEqual("task-confirmed", server._turn_tasks["turn-confirmed"])

    def test_local_images_are_sent_as_native_app_server_input(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            image = Path(temporary) / "homework.jpg"
            image.write_bytes(b"image")
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-image"}}
                return {"turn": {"id": "turn-image"}}

            server._request = request
            server.start_task("task-image", "grade this", temporary, image_paths=[str(image)])

            turn = next(params for method, params, _ in calls if method == "turn/start")
            self.assertEqual("text", turn["input"][0]["type"])
            self.assertEqual("localImage", turn["input"][1]["type"])
            self.assertEqual(str(image.resolve()), turn["input"][1]["path"])
            self.assertEqual("original", turn["input"][1]["detail"])

    def test_duplicate_local_image_content_is_sent_once(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            first_image = Path(temporary) / "01-transfer-photo.jpg"
            duplicate_image = Path(temporary) / "01-photo.jpg"
            first_image.write_bytes(b"same-image")
            duplicate_image.write_bytes(b"same-image")
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-dedup"}}
                return {"turn": {"id": "turn-dedup"}}

            server._request = request
            server.start_task(
                "task-dedup",
                "identify this",
                temporary,
                image_paths=[str(first_image), str(duplicate_image)],
            )

            turn = next(params for method, params, _ in calls if method == "turn/start")
            images = [item for item in turn["input"] if item["type"] == "localImage"]
            self.assertEqual(1, len(images))
            self.assertEqual(str(first_image.resolve()), images[0]["path"])

    def test_prior_image_is_only_rebound_when_starting_a_fresh_thread(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            prior_image = Path(temporary) / "prior-homework.jpg"
            prior_image.write_bytes(b"image")
            current_image = Path(temporary) / "current-homework.jpg"
            current_image.write_bytes(b"current-image")
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-context"}}
                return {"turn": {"id": f"turn-{len(calls)}"}}

            server._request = request
            first = server.start_task(
                "task-first",
                "grade the prior image",
                temporary,
                conversation_id="conversation-first",
                fresh_thread_image_paths=[str(prior_image)],
            )
            first.finished = True
            second = server.start_task(
                "task-second",
                "continue",
                temporary,
                conversation_id="conversation-first",
                image_paths=[str(current_image)],
                fresh_thread_image_paths=[str(prior_image)],
            )

            turns = [params for method, params, _ in calls if method == "turn/start"]
            self.assertEqual(["text", "localImage"], [item["type"] for item in turns[0]["input"]])
            self.assertEqual(["text", "localImage"], [item["type"] for item in turns[1]["input"]])
            self.assertEqual(str(current_image.resolve()), turns[1]["input"][1]["path"])
            self.assertEqual(first.thread_id, second.thread_id)

    def test_voice_recovery_reads_only_original_turn_and_preserves_cancellation(self):
        for terminal, expected in (("completed", "completed"), ("interrupted", "cancelled"), ("failed", "failed")):
            with self.subTest(terminal=terminal), patch.object(
                codex_app_server, "CONVERSATION_THREADS_PATH", Path(self.temporary_workspace.name) / "threads.json"
            ):
                events = []
                server = codex_app_server.CodexAppServer("codex", {}, lambda _, event: events.append(event))
                server._ensure_started = lambda: None
                answer = {"id": "turn", "status": terminal,
                          "items": [{"type": "agentMessage", "text": "Original answer"}]}
                unrelated = {"id": "other", "status": "completed",
                             "items": [{"type": "agentMessage", "text": "Unrelated answer"}]}
                with patch.object(server, "_request", side_effect=[
                    {"thread": {"id": "thread"}}, TimeoutError(),
                    {"thread": {"id": "thread", "turns": [answer, unrelated]}},
                ]) as request:
                    run = server.recover_task("task", "thread", "turn", "Do it once",
                                              approval_policy="never", sandbox="danger-full-access",
                                              conversation_id="voice-executor-v1:task", cwd=self.temporary_workspace.name)
                resume = request.call_args_list[0].args[1]
                self.assertIsNone(resume["sandbox"])
                self.assertEqual("never", resume["approvalPolicy"])
                self.assertTrue(run.finished)
                self.assertEqual(["thread/resume", "thread/read", "thread/read"],
                                 [call.args[0] for call in request.call_args_list])
                self.assertEqual(request.call_args_list[1], request.call_args_list[2])
                self.assertEqual(expected, events[-1]["status"])
                if terminal == "completed":
                    self.assertEqual("Original answer", events[-1]["result"])

    def test_voice_recovery_never_accepts_another_thread_or_reissues_a_missing_turn(self):
        for mismatch in ("task", "resume", "read", "turn"):
            with self.subTest(mismatch=mismatch), patch.object(
                codex_app_server, "CONVERSATION_THREADS_PATH", Path(self.temporary_workspace.name) / "threads.json"
            ):
                events = []
                server = codex_app_server.CodexAppServer("codex", {}, lambda _, event: events.append(event))
                server._ensure_started = lambda: None
                turn = {"id": "wrong" if mismatch == "turn" else "turn", "status": "completed",
                        "items": [{"type": "agentMessage", "text": "Other result"}]}
                with patch.object(server, "_request", side_effect=[
                    {"thread": {"id": "wrong" if mismatch == "resume" else "thread"}},
                    {"thread": {"id": "wrong" if mismatch == "read" else "thread", "turns": [turn]}},
                ]) as request, self.assertRaises(RuntimeError):
                    server.recover_task("task", "thread", "turn", "Do it once", cwd=self.temporary_workspace.name,
                                        conversation_id="voice-executor-v1:" + ("other" if mismatch == "task" else "task"))
                self.assertFalse(any(event.get("status") == "completed" for event in events))
                self.assertNotIn("turn", server._turn_tasks)
                self.assertTrue(all(call.args[0] in {"thread/resume", "thread/read"} for call in request.call_args_list))

    def test_recover_completed_turn_without_starting_a_duplicate_turn(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ):
            events = []
            server = codex_app_server.CodexAppServer(
                "codex",
                {},
                lambda task_id, event: events.append((task_id, event)),
            )
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method != "thread/resume":
                    raise AssertionError(f"Unexpected recovery method: {method}")
                return {
                    "thread": {
                        "id": "thread-recovered",
                        "status": {"type": "idle"},
                        "turns": [{
                            "id": "turn-recovered",
                            "status": "completed",
                            "items": [{
                                "id": "answer",
                                "type": "agentMessage",
                                "text": "Recovered final answer",
                            }],
                        }],
                    }
                }

            server._request = request
            run = server.recover_task(
                task_id="task-recovered",
                thread_id="thread-recovered",
                turn_id="turn-recovered",
                original_prompt="continue the work",
            )

            self.assertTrue(run.finished)
            self.assertEqual("Recovered final answer", run.final_text)
            self.assertEqual(["thread/resume"], [method for method, _, _ in calls])
            self.assertEqual(codex_app_server.CODEX_TASK_POLICY.strip(), calls[0][1]["developerInstructions"])
            self.assertEqual({"web_search": "live"}, calls[0][1]["config"])
            self.assertEqual("completed", events[-1][1]["status"])
            self.assertEqual("Recovered final answer", events[-1][1]["result"])

    def test_recover_in_progress_turn_reconnects_without_replaying_prompt(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread") as thread:
            events = []
            server = codex_app_server.CodexAppServer(
                "codex",
                {},
                lambda task_id, event: events.append((task_id, event)),
            )
            server._ensure_started = lambda: None

            def request(method, params, timeout):
                self.assertEqual("thread/resume", method)
                return {
                    "thread": {
                        "id": "thread-running",
                        "status": {"type": "active", "activeFlags": []},
                        "turns": [{
                            "id": "turn-running",
                            "status": "inProgress",
                            "items": [],
                        }],
                    }
                }

            server._request = request
            run = server.recover_task(
                task_id="task-running",
                thread_id="thread-running",
                turn_id="turn-running",
                original_prompt="\u7ee7\u7eed\u539f\u4efb\u52a1",
                elapsed_seconds=42,
            )

            self.assertFalse(run.finished)
            self.assertEqual("turn-running", run.turn_id)
            self.assertEqual("task-running", server._turn_tasks["turn-running"])
            self.assertGreaterEqual(time.monotonic() - run.started_monotonic, 41)
            self.assertEqual("running", events[-1][1]["status"])
            self.assertEqual("Reconnected to Codex turn", events[-1][1]["current_step"])
            thread.assert_called_once()

    def test_recover_interrupted_turn_continues_from_durable_checkpoint(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            events = []
            server = codex_app_server.CodexAppServer(
                "codex", {}, lambda task_id, event: events.append((task_id, event))
            )
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/resume":
                    return {
                        "thread": {
                            "id": "thread-interrupted",
                            "status": {"type": "idle"},
                            "turns": [{
                                "id": "turn-interrupted",
                                "status": "interrupted",
                                "items": [],
                            }],
                        }
                    }
                if method == "turn/start":
                    return {"turn": {"id": "turn-continuation"}}
                raise AssertionError(f"Unexpected recovery method: {method}")

            server._request = request
            run = server.recover_task(
                task_id="task-interrupted",
                thread_id="thread-interrupted",
                turn_id="turn-interrupted",
                original_prompt="finish the original goal",
                cwd=temporary,
            )

            self.assertFalse(run.finished)
            self.assertEqual("turn-continuation", run.turn_id)
            self.assertEqual(
                ["thread/resume", "turn/start"],
                [method for method, _, _ in calls],
            )
            recovery_input = calls[-1][1]["input"][0]["text"]
            self.assertIn("read the saved task checkpoint", recovery_input)
            self.assertIn("finish the original goal", recovery_input)
            self.assertEqual("starting", events[-1][1]["status"])

    def test_recover_missing_identity_starts_fresh_checkpoint_turn(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ), patch.object(codex_app_server.threading, "Thread"):
            server = codex_app_server.CodexAppServer(
                "codex", {}, lambda _task, _event: None
            )
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append((method, params, timeout))
                if method == "thread/start":
                    return {"thread": {"id": "thread-fresh-recovery"}}
                return {"turn": {"id": "turn-fresh-recovery"}}

            server._request = request
            run = server.recover_task(
                task_id="task-fresh-recovery",
                thread_id="",
                turn_id="",
                original_prompt="resume the durable goal",
                conversation_id="conversation-recovery",
                cwd=temporary,
            )

            self.assertEqual("thread-fresh-recovery", run.thread_id)
            self.assertEqual("turn-fresh-recovery", run.turn_id)
            self.assertEqual(
                ["thread/start", "turn/start"],
                [method for method, _, _ in calls],
            )
            self.assertIn(
                "resume the durable goal",
                calls[-1][1]["input"][0]["text"],
            )

    def test_missing_original_turn_fails_without_replaying_prompt(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(
            codex_app_server,
            "CONVERSATION_THREADS_PATH",
            Path(temporary) / "threads.json",
        ):
            server = codex_app_server.CodexAppServer("codex", {}, lambda _task, _event: None)
            server._ensure_started = lambda: None
            calls = []

            def request(method, params, timeout):
                calls.append(method)
                return {
                    "thread": {
                        "id": "thread-missing",
                        "status": {"type": "idle"},
                        "turns": [{
                            "id": "different-turn",
                            "status": "completed",
                            "items": [],
                        }],
                    }
                }

            server._request = request
            with self.assertRaisesRegex(RuntimeError, "original Codex turn"):
                server.recover_task(
                    task_id="task-missing",
                    thread_id="thread-missing",
                    turn_id="turn-missing",
                    original_prompt="do not replay this",
                )

            self.assertEqual(["thread/resume"], calls)


if __name__ == "__main__":
    unittest.main()

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import agent_gateway as gateway
from agent_execution_harness import execution_policy_for
from agent_task_manager import AgentTask, AgentTaskManager
from desktop_agent_adapters import AgentAdapterRequest
from desktop_reply_model import (
    apply_command_effort, capture_reply_model, command_effort, observe_command, observe_http,
)


class DesktopReplyModelTest(unittest.TestCase):
    def test_command_selection_auto_and_nested_isolation(self):
        command = ["codex", "exec", "--model", "gpt-6.3-astra", "-"]
        self.assertEqual(command, apply_command_effort(command, "high"))
        with capture_reply_model() as receipt:
            args = apply_command_effort(command, "xhigh")
            self.assertEqual("xhigh", command_effort(args))
            observe_command(args)
            with capture_reply_model() as inner:
                observe_http({"model": "alias"}, {"model": "reported", "reasoning": {"effort": "high"}})
                self.assertEqual({"model": "reported", "source": "provider", "effort": "high"}, inner)
            self.assertEqual({"model": "gpt-6.3-astra", "source": "dispatch", "effort": "xhigh"}, receipt)
        for form in (["--config=model_reasoning_effort=low"], ["-c", 'model_reasoning_effort="low"']):
            self.assertEqual("medium", command_effort(apply_command_effort(command[:-1] + form, "medium")))

    def test_desktop_dispatch_uses_saved_effort_and_keeps_receipt_on_reload(self):
        with tempfile.TemporaryDirectory() as directory:
            manager = AgentTaskManager(state_path=Path(directory) / "tasks.json")
            task = AgentTask("turn", "codex", "codex", "desktop:turn", "Hello")
            manager._tasks[task.task_id] = task
            command = ["codex", "exec", "--model", "gpt-6.3-astra", "-c", "model_reasoning_effort=xhigh", "-"]
            request = AgentAdapterRequest("codex", "Hello", run_id="turn", return_path="desktop-ui")

            def invoke(*args, **kwargs):
                observe_command(apply_command_effort(command, kwargs["agent_reasoning_effort"]))
                return "Hello! How can I help you today?"

            with (
                patch("agent_task_manager.agent_task_manager", manager),
                patch.object(gateway, "_command_for", return_value=command),
                patch.object(gateway, "_ask_agent_sync_inner", side_effect=invoke),
                patch("agent_execution_harness.finalize_task_artifacts", return_value=None),
            ):
                gateway._execute_agent_adapter_request("codex", request)
                self.assertEqual("xhigh", task.reply_model["effort"])
                with manager._lock:
                    manager._save_locked(task)
                saved = manager._decode_task(manager._store.get(task.task_id))
                request.checkpoint["agent_reasoning_effort"] = "medium"
                gateway._execute_agent_adapter_request("codex", request)
                self.assertEqual("medium", task.reply_model["effort"])
                self.assertEqual("xhigh", saved.public()["reply_model"]["effort"])
                manager.set_reply_model(manager._execution_key(task, 0), {"model": "stale"})
                self.assertEqual("gpt-6.3-astra", task.reply_model["model"])
                self.assertEqual("medium", manager.list(limit=1, include_prompt=True)[0]["reply_model"]["effort"])

    def test_managed_turn_records_provider_reroute_and_dispatched_effort(self):
        task = AgentTask("turn", "codex", "codex", "desktop:turn", "Hello")

        def run(**kwargs):
            self.assertEqual("xhigh", kwargs["policy"].reasoning_effort.value)
            kwargs["on_event"]({"provider_usage_only": True, "provider_usage": {
                "kind": "model_rerouted", "reported_to_model": "alternate"}})
            return "Hello!"

        with (
            capture_reply_model() as receipt,
            patch("agent_task_manager.agent_task_manager.get", return_value=task),
            patch("mqtt_bridge._codex_server"),
            patch("task_workspace.task_workspace", return_value=Path(".")),
            patch.object(gateway, "_compiled_cli_prompt", return_value="Hello"),
            patch("desktop_codex_turn.run_chat_turn", side_effect=run),
            patch("agent_latency.record_task"),
        ):
            gateway._run_managed_codex_chat(gateway.BASE_AGENTS["codex"], ["codex"], "Hello",
                task_id="turn", progress_task_id="turn", conversation_id="thread", response_language="en",
                model="gpt-6.3-astra", policy=execution_policy_for("Hello"), reasoning_effort="xhigh")
            self.assertEqual({"model": "alternate", "source": "reroute", "effort": "xhigh"}, receipt)

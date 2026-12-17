"""Execute the production final callback with a real workspace and isolated transport."""
import ast
import inspect
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from agent_execution_harness import (
    COLLABORATION_WORKSPACE_RESULT, AgentExecutionMode, ArtifactFinalization, execution_policy_for,
)
import artifact_delivery as delivery
import mqtt_bridge
import response_policy
import test_blob_artifact_peer as fixtures


class BlobArtifactFinalCallbackTests(unittest.TestCase):
    setUp = fixtures.BlobArtifactPeerTests.setUp
    stop = fixtures.BlobArtifactPeerTests.stop
    enable = fixtures.BlobArtifactPeerTests.enable

    def callback(self, execution=None, policy_prompt="Return the generated file", request="Return the generated file",
                 policy=None, private_report=False, direct_voice=False):
        # Compile the unchanged production callback body; only its surrounding
        # provider loop is omitted, so no external model or real phone is used.
        tree = ast.parse(inspect.getsource(mqtt_bridge._start_remote_agent_task))
        function = next(node for node in tree.body[0].body if isinstance(node, ast.FunctionDef)
                        and node.name == "publish_result")
        module = ast.Module(body=[function], type_ignores=[])
        execution = execution if execution is not None else SimpleNamespace(accepts=lambda _task: True)
        namespace = {**mqtt_bridge.__dict__, "fast_chat_delivery": False, "plan_only": False,
            "private_report": private_report,
            "direct_voice": direct_voice, "result_question": False, "voice_schedule": False,
            "AgentExecutionMode": AgentExecutionMode,
            "read_only_screen_analysis": False, "execution_policy_prompt": policy_prompt,
            "execution_policy": policy if policy is not None else execution_policy_for(policy_prompt),
            "managed_task_id": {"value": self.payload["task_id"], "execution": execution},
            "agent_id": "codex", "full_desktop_executor": False, "structured_connector_response": False,
            "contact_id": self.payload["contact_id"], "source_message_id": self.payload["source_message_id"],
            "client_conversation_id": self.payload["conversation_id"], "client_route_id": self.route,
            "wire_payload": {"scheme": "signal", "_client_route_id": self.route}, "mqttc": None,
            "current_user_request": request, "add_task_trace": Mock(),
            "task_trace_snapshot": Mock(return_value=[]), "_task_reputation_evidence": Mock(return_value=(None, None)),
            "_log_task_latency": Mock(), "_wire_down_topic": Mock(return_value="test"),
            "response_language_tag": response_policy.response_language_tag}
        exec(compile(module, inspect.getfile(mqtt_bridge), "exec"), namespace)
        return namespace["publish_result"]

    def test_voice_replay_uses_only_registered_outputs_and_never_rescans_or_runs_codex(self):
        from agent_task_manager import AgentTaskManager
        turn = "rtvoice-direct-return"
        task_id = self.artifact.task_id
        for folder in ("downloads", "screenshots"):
            (self.root / folder).mkdir(exist_ok=True)
            (self.root / folder / "private.txt").write_bytes(b"unrelated")
        files = AgentTaskManager._task_artifacts(task_id, "Ready", turn)
        self.assertEqual(["outputs/report.txt"], [f["relative_path"] for f in files])
        (self.root / "outputs" / "new.txt").write_bytes(b"unrelated")
        task = {**self.payload, "status": "completed", "result": "Ready",
                "client_conversation_id": self.payload["conversation_id"], "client_turn_id": turn,
                "output_files": files + [{"relative_path": "downloads/private.txt"}]}
        stored = SimpleNamespace(task_id=task_id, client_route_id=self.route, status="completed",
                                 result=task["result"], public=lambda: dict(task),
                                 source_message_id=task["source_message_id"], contact_id="codex",
                                 client_conversation_id=task["client_conversation_id"], agent_id="codex")
        with patch("blob_pair_configuration.can_receive_artifacts", return_value=False), \
                patch("agent_execution_harness.finalize_task_artifacts") as package, \
                patch("remote_reply_images.prepare_reply_images") as fetch, \
                patch.object(mqtt_bridge, "_publish_or_queue_task_result", return_value=True) as send, \
                patch.object(mqtt_bridge, "mobile_connector_agents", return_value=[]), \
                patch.object(mqtt_bridge, "agent_task_manager", SimpleNamespace(get=lambda _: stored)), \
                patch("agent_latency.record_task"):
            self.callback(direct_voice=True)(task)
            self.assertEqual(1, send.call_count)
            self.assertTrue(mqtt_bridge.republish_agent_task_result(task_id)["ok"])
            self.assertEqual(2, send.call_count)
            for publication in send.call_args_list:
                cards = publication.args[2]["rich_output"]["blocks"]
                self.assertEqual([self.artifact.artifact_uri], [c["uri"] for c in cards if c.get("uri")])
            self.source.write_bytes(b"new contents!")
            self.assertFalse(mqtt_bridge.republish_agent_task_result(task_id)["ok"])
            self.assertEqual(2, send.call_count)
            package.assert_not_called()
            fetch.assert_not_called()

    def test_terminal_outcome_cleans_workspace_only_for_private_reports(self):
        task = {**self.payload, "status": "failed", "result": "Synthetic failure"}
        outcome = {"type": "agent_message", "task_id": task["task_id"], "status": "failed"}
        for private_report in (False, True):
            with self.subTest(private_report=private_report), \
                    patch("agent_task_terminal_outcome.terminal_outcome", return_value=outcome), \
                    patch.object(mqtt_bridge, "_drop_queued_task_progress"), \
                    patch.object(mqtt_bridge, "_publish_or_queue_task_result") as publish, \
                    patch("task_workspace.cleanup_task_workspace") as cleanup:
                self.callback(private_report=private_report)(task)
                publish.assert_called_once()
                self.assertEqual(outcome, publish.call_args.args[2])
                if private_report:
                    cleanup.assert_called_once_with(task["task_id"], missing_ok=True)
                else:
                    cleanup.assert_not_called()

    def test_unavailable_transport_reports_failure_and_manual_retry_restores_original_card(self):
        with self.source.open("wb") as stream:
            stream.truncate(delivery.MAX_ARTIFACT_BYTES + 1)
        files = [{"name": self.source.name, "relative_path": self.artifact.relative_path,
                  "size": self.source.stat().st_size}]
        task = {**self.payload, "status": "completed", "result": "Generated report.",
            "client_conversation_id": self.payload["conversation_id"], "client_turn_id": self.payload["turn_id"],
            "output_files": files}
        with patch("blob_pair_configuration.can_receive_artifacts", return_value=False), \
                patch("agent_execution_harness.finalize_task_artifacts",
                      return_value=ArtifactFinalization(output_files=tuple(files), verification={"status": "passed"})), \
                patch.object(mqtt_bridge, "_publish_or_queue_task_result") as final, \
                patch("agent_latency.record_task"):
            self.callback()(task)
        final.assert_not_called()
        notice = self.bridge._publish_to_registered_client.call_args.args[2]
        self.assertEqual("artifact_blob_transport_required", notice["artifact_delivery"]["error_code"])
        self.assertNotIn("rich_output", notice)
        self.assertTrue(self.source.exists())
        self.assertFalse(self.archive.path.exists())
        stored = SimpleNamespace(task_id=task["task_id"], client_route_id=self.route, status="completed",
                                 result=task["result"], public=lambda: task)
        with patch.object(mqtt_bridge, "agent_task_manager", SimpleNamespace(get=lambda _: stored)):
            result = mqtt_bridge.republish_agent_task_result(task["task_id"])
        self.assertTrue(result["ok"], result)
        self.assertEqual({"held": 1}, self.runtime.sender.journal.snapshot())
        self.runtime.sender._register_batches()
        final_wire = self.bridge._publish_to_registered_client.call_args.args[2]
        self.assertIn("rich_output", final_wire)
        self.assertNotIn("artifact_delivery", final_wire)
        self.assertEqual(task["turn_id"], final_wire["turn_id"])
        self.assertTrue(self.source.exists())
        self.bridge._publish_task_artifacts.assert_not_called()

    def test_stale_execution_cannot_finalize_or_publish_artifacts(self):
        task = {**self.payload, "status": "completed", "result": "Generated report."}
        execution = Mock()
        execution.accepts.return_value = False
        with patch("agent_execution_harness.finalize_task_artifacts") as finalize, \
                patch.object(mqtt_bridge, "_publish_or_queue_task_result") as publish:
            self.callback(execution)(task)
        execution.accepts.assert_called_once_with(task)
        finalize.assert_not_called()
        publish.assert_not_called()
        self.bridge._publish_to_registered_client.assert_not_called()
        self.assertTrue(self.source.exists())

    def test_finalization_uses_assignment_intent_not_protocol_or_peer_evidence(self):
        assignment = "Review the saved document against its criterion"
        envelope = assignment + "\nProtocol examples: build an APK; install it; return the file."
        task = {**self.payload, "status": "completed", "result": "Document reviewed.",
                "client_conversation_id": self.payload["conversation_id"], "client_turn_id": self.payload["turn_id"]}
        with patch("agent_execution_harness.finalize_task_artifacts",
                   return_value=ArtifactFinalization((), {"status": "passed"})) as finalize, \
                patch.object(mqtt_bridge, "_publish_or_queue_task_result", return_value=True), \
                patch("agent_latency.record_task"):
            self.callback(policy_prompt=assignment, request=envelope)(task)
        finalize.assert_called_once_with(task["task_id"], assignment, "codex", allow_device_install=False,
                                        reply_content=task["result"], execution_policy=execution_policy_for(assignment))

    def test_finalization_preserves_admitted_workspace_handoff_contract(self):
        assignment = "Review interval-build-native-test and publish exact workspace evidence"
        policy = execution_policy_for(assignment, requested_result_contract=COLLABORATION_WORKSPACE_RESULT)
        task = {**self.payload, "status": "completed", "result": "Reviewed saved workspace evidence.",
                "client_conversation_id": self.payload["conversation_id"], "client_turn_id": self.payload["turn_id"]}
        with patch("agent_execution_harness.finalize_task_artifacts",
                   return_value=ArtifactFinalization((), {"status": "passed"})) as finalize, \
                patch.object(mqtt_bridge, "_publish_or_queue_task_result", return_value=True), \
                patch("agent_latency.record_task"):
            self.callback(policy_prompt=assignment, request=assignment, policy=policy)(task)
        self.assertIs(policy, finalize.call_args.kwargs["execution_policy"])
        self.assertFalse(finalize.call_args.kwargs["execution_policy"].requires_artifact)


if __name__ == "__main__":
    unittest.main()

from __future__ import annotations

import base64
import hashlib
import os
import re
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

import desktop_native_tools
import mqtt_bridge
from pairing_access import grant_for_executor


class DocumentRecipientTests(unittest.TestCase):
    def test_repair_during_execution_does_not_receive_result_or_progress(self):
        peer = dict(client_route_id="route", access=grant_for_executor(True), binding="original")
        self.enterContext(patch.object(mqtt_bridge, "_topics_for_client"))
        self.enterContext(patch.object(mqtt_bridge, "_receipt_binding_for_client", side_effect=lambda p: p["binding"]))
        self.enterContext(patch("agent_worker_routing.recipient_allowed", return_value=True))
        publish = self.enterContext(patch.object(mqtt_bridge, "_publish_to_registered_client"))
        for kind in (mqtt_bridge.DESKTOP_TOOL_CALL_RESULT_TYPE, mqtt_bridge.DESKTOP_TOOL_PROGRESS_TYPE,
                     mqtt_bridge.DESKTOP_TOOL_CANCEL_ACK_TYPE):
            with self.subTest(kind=kind), patch.object(
                    mqtt_bridge, "_wire_client", side_effect=[peer, dict(peer, binding="replacement")]):
                accepted = mqtt_bridge._publish_phone_payload(None, {"_client_route_id": "route"},
                    {"type": kind, "task_id": "task"}, tool_recipient=peer)
                self.assertFalse(accepted)
                publish.assert_not_called()

    def test_pair_change_before_encryption_does_not_forward_a_chunk(self):
        peer = dict(client_route_id="route", access=grant_for_executor(True))
        self.enterContext(patch.object(mqtt_bridge, "_topics_for_client"))
        self.enterContext(patch.object(mqtt_bridge, "_receipt_binding_for_client", return_value="new"))
        self.enterContext(patch("agent_worker_routing.recipient_allowed", return_value=True))
        publish = self.enterContext(patch.object(mqtt_bridge, "_publish_to_registered_client"))
        for replacement in (None, dict(peer, revoked=True), dict(peer, access=grant_for_executor(False)), peer):
            with self.subTest(replacement=replacement), patch.object(
                    mqtt_bridge, "_wire_client", side_effect=[peer, replacement]):
                accepted = mqtt_bridge._publish_phone_payload(None, {"_client_route_id": "route"},
                    {"type": "artifact_chunk", "task_id": "task"}, document_recipient="original")
                self.assertFalse(accepted)
                publish.assert_not_called()


class FakeRegistry:
    def __init__(self) -> None:
        self.calls: list[tuple[str, dict, dict]] = []

    def invoke(self, tool_id: str, arguments: dict, context: dict) -> dict:
        self.calls.append((tool_id, arguments, context))
        return {
            "status": "succeeded",
            "output": {"path": arguments.get("path", "")},
            "message": "done",
            "metadata": {},
            "error": None,
            "verification": {"status": "passed", "message": "verified", "evidence": {}},
            "receipt": {"invocation_id": context["invocation_id"]},
            "provenance": {"tool_id": tool_id, "location": "desktop"},
            "artifacts": [],
        }


class MqttDesktopToolRoutingTests(unittest.TestCase):
    def setUp(self) -> None:
        self.registry = FakeRegistry()
        self.published: list[dict] = []
        self.patches = [
            patch.object(desktop_native_tools, "desktop_native_tool_registry", return_value=self.registry),
            patch.object(mqtt_bridge, "desktop_id", return_value="desktop-test"),
            patch.object(mqtt_bridge, "desktop_name", return_value="Test Desktop"),
            patch.object(
                mqtt_bridge,
                "_publish_phone_payload",
                side_effect=lambda _mqttc, _wire, payload, **_options: self.published.append(payload) or True,
            ),
        ]
        for item in self.patches:
            item.start()

    def tearDown(self) -> None:
        for item in reversed(self.patches):
            item.stop()

    @staticmethod
    def request(workspace_id: str = "workspace-one") -> dict:
        return {
            "type": mqtt_bridge.DESKTOP_TOOL_CALL_REQUEST_TYPE,
            "message_id": "message-1",
            "call_id": "call-1",
            "invocation_id": "invocation-1",
            "task_id": "task-1",
            "conversation_id": "conversation-1",
            "workspace_id": workspace_id,
            "tool_id": desktop_native_tools.FILE_READ_TEXT,
            "tool_version": desktop_native_tools.TOOL_VERSION,
            "arguments": {"workspace_id": workspace_id, "path": "notes.txt"},
        }

    @staticmethod
    def envelope(conversation_id: str = "conversation-1") -> dict:
        return {
            "source_id": "galaxyssi:phone-a",
            "target_id": "desktop-test",
            "conversation_id": conversation_id,
            "message_id": "envelope-1",
        }

    def execute(self, signal_name: str, workspace_id: str = "workspace-one") -> tuple[dict, dict]:
        paired = {"signal_name": signal_name, "client_route_id": f"route-{signal_name[-1]}"}
        response = mqtt_bridge._execute_desktop_tool_request(
            object(),
            {"_client_route_id": paired["client_route_id"]},
            self.envelope(),
            self.request(workspace_id),
            paired,
        )
        return response, self.registry.calls[-1][1]

    def test_only_report_this_dispatch_and_do_not_count_a_replay_as_new_execution(self):
        paired = {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"}
        original = self.registry.invoke
        def invoke(tool, arguments, context):
            context["on_desktop_started"]()
            return original(tool, arguments, context)
        with patch.object(mqtt_bridge.threading, "Timer"), patch.object(
                mqtt_bridge, "timing_now_ns", side_effect=[5_000_000, 13_000_000, 16_000_000]):
            request = dict(self.request(), progress_v1=True, timing_v1=True)
            self.registry.invoke = invoke
            result = mqtt_bridge._execute_desktop_tool_request(
                object(), {}, self.envelope(), request, paired, routed_ns=3_000_000, received_ns=1_000_000)
            self.assertEqual({"service_ms": 10, "admission_ms": 2, "ingress_ms": 2}, result["timing_v1"])
            self.registry.invoke = original
            replay = mqtt_bridge._execute_desktop_tool_request(
                object(), {}, self.envelope(), request, paired, routed_ns=15_000_000)
            self.assertEqual({"service_ms": 1}, replay["timing_v1"])
        self.assertNotIn("timing_v1", self.execute("galaxyssi:phone-a")[0])

    def test_progress_is_tied_to_handler_start_and_suppressed_after_receipt(self):
        paired = {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"}
        original = self.registry.invoke
        with patch.object(mqtt_bridge.threading, "Timer") as timer, patch.object(
                mqtt_bridge.threading, "Thread") as worker, patch.object(
                mqtt_bridge, "_publish_phone_payload") as publish:
            def invoke(tool, arguments, context):
                tick = timer.call_args.args[1]
                tick()
                context["on_desktop_started"]()
                worker.assert_called_once()
                worker.call_args.kwargs["target"]()
                tick()  # A racing progress callback must not repeat execution status.
                return original(tool, arguments, context)

            self.registry.invoke = invoke
            mqtt_bridge._execute_desktop_tool_request(
                object(), {}, self.envelope(), dict(self.request(), progress_v1=True), paired)
            timer.return_value.cancel.assert_called_once()
            timer.call_args.args[1]()
            calls = publish.call_args_list
            self.assertEqual([c.args[2].get("stage") for c in calls], ["received", "executing", None])
            original_digest = desktop_native_tools.canonical_input_sha256(self.request()["arguments"])
            self.assertEqual([original_digest] * 3, [c.args[2]["request_sha256"] for c in calls])
            for c in calls[:2]:
                self.assertFalse(c.kwargs["durable"])
                self.assertNotIn("project_pulse_v1", c.args[2])
                self.assertEqual(c.kwargs["tool_recipient"], paired)
                self.assertEqual(c.args[2]["type"], mqtt_bridge.DESKTOP_TOOL_PROGRESS_TYPE)
                self.assertEqual(c.args[2]["task_id"], "task-1")
            self.assertEqual(calls[-1].args[2]["type"], mqtt_bridge.DESKTOP_TOOL_CALL_RESULT_TYPE)
            self.assertEqual(calls[-1].kwargs["tool_recipient"], paired)
            self.assertEqual(len(self.registry.calls), 1)

    def test_project_progress_pulses_are_unique_even_while_queue_reason_stays_the_same(self):
        paired = {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"}
        request = dict(self.request(), tool_id=desktop_native_tools.VOICE_PROJECT, progress_v1=True)
        original = self.registry.invoke
        with patch.object(mqtt_bridge.threading, "Timer") as timer, patch.object(
                mqtt_bridge.threading, "Thread") as worker:
            def invoke(tool, arguments, context):
                tick = timer.call_args.args[1]
                tick()
                context["project_waiting"]("ahead")
                worker.call_args.kwargs["target"]()
                tick(heartbeat=True)
                context["project_waiting"]("active")
                worker.call_args.kwargs["target"]()
                context["on_desktop_started"]()
                worker.call_args.kwargs["target"]()
                tick(heartbeat=True)
                return original(tool, arguments, context)

            self.registry.invoke = invoke
            mqtt_bridge._execute_desktop_tool_request(object(), {}, self.envelope(), request, paired)
            timer.call_args.args[1](heartbeat=True)
        self.assertEqual([p.get("project_pulse_v1") for p in self.published], [1, 2, 3, 4, 5, 6, None])
        self.assertEqual([p.get("wait_revision") for p in self.published], [None, 1, 1, 2, None, None, None])
        self.assertEqual([p.get("stage") for p in self.published[-3:]], ["executing", "executing", None])
        self.assertEqual(len(self.registry.calls), 1)

    def test_first_progress_after_start_reports_only_execution(self):
        paired = {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"}
        original = self.registry.invoke
        with patch.object(mqtt_bridge.threading, "Timer") as timer, patch.object(
                mqtt_bridge, "_publish_phone_payload") as publish:
            def invoke(tool, arguments, context):
                context["on_desktop_started"]()
                timer.call_args.args[1]()
                timer.call_args.args[1]()
                return original(tool, arguments, context)
            self.registry.invoke = invoke
            mqtt_bridge._execute_desktop_tool_request(
                object(), {}, self.envelope(), dict(self.request(), progress_v1=True), paired)
            self.assertEqual(["executing", None], [c.args[2].get("stage") for c in publish.call_args_list])

    def test_unavailable_progress_timer_does_not_block_execution(self):
        paired = {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"}
        with patch.object(mqtt_bridge.threading, "Timer") as timer:
            timer.return_value.start.side_effect = RuntimeError("timer unavailable")
            mqtt_bridge._execute_desktop_tool_request(
                object(), {}, self.envelope(), dict(self.request(), progress_v1=True), paired)
        self.assertEqual(len(self.registry.calls), 1)
        self.assertEqual([p["type"] for p in self.published], [mqtt_bridge.DESKTOP_TOOL_CALL_RESULT_TYPE])

    def test_remote_workspace_is_namespaced_by_paired_phone_identity(self) -> None:
        first_response, first_arguments = self.execute("galaxyssi:phone-a")
        second_response, second_arguments = self.execute("galaxyssi:phone-b")

        self.assertRegex(first_arguments["workspace_id"], re.compile(r"link-[0-9a-f]{64}\Z"))
        self.assertNotEqual(first_arguments["workspace_id"], second_arguments["workspace_id"])
        self.assertNotEqual("workspace-one", first_arguments["workspace_id"])
        self.assertEqual("desktop_tool_call_result", first_response["type"])
        self.assertEqual("desktop-test", second_response["desktop_id"])
        self.assertEqual(2, len(self.published))

    def test_workspace_identity_mismatch_is_rejected_before_execution(self) -> None:
        payload = self.request("workspace-one")
        payload["arguments"]["workspace_id"] = "workspace-two"

        with self.assertRaises(mqtt_bridge.PhoneToolSessionRoutingError):
            mqtt_bridge._execute_desktop_tool_request(
                object(),
                {"_client_route_id": "route-a"},
                self.envelope(),
                payload,
                {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"},
            )

        self.assertEqual([], self.registry.calls)
        self.assertEqual([], self.published)

    def test_phone_confirmation_is_verified_then_rebound_to_isolated_workspace(self) -> None:
        payload = self.request()
        original_digest = desktop_native_tools.canonical_input_sha256(payload["arguments"])
        payload["confirmation"] = {
            "decision": "approved",
            "tool_id": desktop_native_tools.FILE_READ_TEXT,
            "tool_version": desktop_native_tools.TOOL_VERSION,
            "arguments_sha256": original_digest,
            "expires_at": 9_999_999_999_999,
        }

        mqtt_bridge._execute_desktop_tool_request(
            object(),
            {"_client_route_id": "route-a"},
            self.envelope(),
            payload,
            {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"},
        )

        _, isolated_arguments, context = self.registry.calls[-1]
        self.assertNotEqual(original_digest, desktop_native_tools.canonical_input_sha256(isolated_arguments))
        self.assertEqual(
            desktop_native_tools.canonical_input_sha256(isolated_arguments),
            context["confirmation"]["arguments_sha256"],
        )

    def test_tampered_phone_confirmation_is_rejected_before_execution(self) -> None:
        payload = self.request()
        payload["confirmation"] = {
            "decision": "approved",
            "tool_id": desktop_native_tools.FILE_READ_TEXT,
            "tool_version": desktop_native_tools.TOOL_VERSION,
            "arguments_sha256": "0" * 64,
            "expires_at": 9_999_999_999_999,
        }

        with self.assertRaises(mqtt_bridge.PhoneToolSessionRoutingError):
            mqtt_bridge._execute_desktop_tool_request(
                object(),
                {"_client_route_id": "route-a"},
                self.envelope(),
                payload,
                {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"},
            )

        self.assertEqual([], self.registry.calls)

    def test_conversation_must_match_encrypted_link_envelope(self) -> None:
        with self.assertRaises(mqtt_bridge.PhoneToolSessionRoutingError):
            mqtt_bridge._execute_desktop_tool_request(
                object(),
                {"_client_route_id": "route-a"},
                self.envelope("other-conversation"),
                self.request(),
                {"signal_name": "galaxyssi:phone-a", "client_route_id": "route-a"},
            )

        self.assertEqual([], self.registry.calls)

    def test_restricted_pairing_cannot_invoke_desktop_native_tools(self) -> None:
        paired = {
            "signal_name": "galaxyssi:phone-a",
            "client_route_id": "route-a",
            "access": grant_for_executor(False),
        }

        handled = mqtt_bridge._route_desktop_tool_payload(
            object(),
            paired,
            self.envelope(),
            self.request(),
            "control",
        )

        self.assertTrue(handled)
        self.assertEqual([], self.registry.calls)
        self.assertEqual(
            "desktop_executor_scope_required",
            self.published[0]["result"]["error"]["code"],
        )

    def test_link_dispatch_scopes_execution_replay_and_late_cancellation(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))

        def restart():
            return desktop_native_tools.DesktopNativeToolRegistry(
                state_root=root / "state", workspace_root=root / "work")

        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))
        other = dict(paired, signal_name="galaxyssi:phone-b", client_route_id="route-b")
        write = self.request()
        write.update(tool_id=desktop_native_tools.FILE_WRITE_TEXT, idempotency_key="save",
                     arguments=dict(workspace_id="workspace-one", path="notes.txt", content="draft", mode="create"))

        def dispatch(owner, request):
            return mqtt_bridge._execute_desktop_tool_request(
                None, {}, self.envelope(), request, owner)["result"]

        with patch.object(desktop_native_tools, "desktop_native_tool_registry", return_value=restart()) as factory:
            cancel = dict(write, type=mqtt_bridge.DESKTOP_TOOL_CALL_CANCEL_TYPE)
            mqtt_bridge._route_desktop_tool_payload(None, paired, self.envelope(), cancel, "control")
            self.assertFalse(self.published[-1]["cancelled"])
            self.assertEqual("cancel_received", self.published[-1]["stage"])
            factory.return_value = restart()
            cancelled = dispatch(paired, write)
            self.assertEqual("cancelled", cancelled["status"])
            self.assertIs(cancelled["metadata"]["execution_started"], False)
            self.assertFalse(list((root / "work").rglob("notes.txt")))
            result = dispatch(other, write)
            self.assertEqual("succeeded", result["status"])
            self.assertFalse(result["receipt"]["replayed"])
            fresh = dict(write, task_id="new-task")
            self.assertEqual("succeeded", dispatch(paired, fresh)["status"])
            self.assertEqual(2, len(list((root / "work").rglob("notes.txt"))))
            factory.return_value = restart()
            replay = dispatch(paired, dict(fresh, invocation_id="another-rpc"))
            self.assertTrue(replay["receipt"]["replayed"])
            self.assertEqual("invocation-1", replay["receipt"]["original_invocation_id"])
            read = dispatch(paired, dict(self.request(), task_id="new-task", invocation_id="read-back"))
            self.assertEqual("draft", read["output"]["text"])
            self.assertEqual(replay["output"]["sha256"], read["verification"]["evidence"]["sha256"])

    def test_lookup_recovers_lost_response_after_restart_without_invoking_or_crossing_owners(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        def restart():
            return desktop_native_tools.DesktopNativeToolRegistry(
                state_root=root / "state", workspace_root=root / "work")

        paired = dict(signal_name="phone", client_route_id="route", access=grant_for_executor(True),
                      link_secret="pair-one", identity_fingerprint="phone-key", local_identity_fingerprint="pc-key")
        request = dict(self.request(), tool_id=desktop_native_tools.FILE_WRITE_TEXT,
                       receipt_lookup_v1=True, invocation_id="call-1", idempotency_key="write-once",
                       arguments=dict(workspace_id="workspace-one", path="out.txt", content="original", mode="create"))
        digest = desktop_native_tools.canonical_input_sha256
        original_input = digest(request["arguments"])
        binding = digest(["call-1", request["tool_id"], request["tool_version"], original_input, "write-once"])
        self.assertEqual("dc53446ad664aecdb24748569ecd3add81dc9cbfc3042cb30e490574955532d0",
                         digest(["call", desktop_native_tools.HOST_FILE_SEARCH, desktop_native_tools.TOOL_VERSION,
                                 "a"*64, "private-claim"]))
        query = dict(type="desktop_tool_receipt_request", desktop_id="desktop-test", binding=binding,
                     call_id="call-1", task_id="task-1", conversation_id="conversation-1")
        def probe(peer=paired, body=query, channel="control"):
            self.assertTrue(mqtt_bridge._route_desktop_tool_payload(None, peer, self.envelope(), body, channel))

        original = restart()
        factory = self.enterContext(patch.object(desktop_native_tools, "desktop_native_tool_registry",
                                                 return_value=original))
        probe()
        self.assertFalse(self.published)
        with patch.object(mqtt_bridge, "_publish_phone_payload", side_effect=OSError("offline")):
            sent = mqtt_bridge._execute_desktop_tool_request(None, {}, self.envelope(), request, paired)
        self.assertEqual("succeeded", sent["result"]["status"])
        file, = (root / "work").rglob("out.txt")
        self.assertEqual("original", file.read_text("utf-8"))
        file.write_text("edited since", encoding="utf-8")
        factory.return_value = recovered = restart()
        with patch.object(recovered, "invoke", side_effect=AssertionError("query executed a tool")) as invoke:
            for changes in ({"binding": "0"*64}, {"call_id": "else"}, {"task_id": "else"},
                            {"conversation_id": "else"}, {"arguments": {}}, {"desktop_id": "other"}):
                probe(body=dict(query, **changes))
            for changes in ({"link_secret": "pair-two"}, {"identity_fingerprint": "other"},
                            {"access": grant_for_executor(False)}, {"revoked": True}, {"client_route_id": "other"}):
                probe(peer=dict(paired, **changes))
            probe(channel="up")
            with patch("desktop_native_tools.time.time", return_value=9_999_999_999):
                probe()
            self.assertFalse(self.published)
            probe()
            reply, = self.published
            self.assertEqual("desktop_tool_call_result", reply["type"])
            self.assertEqual(original_input, reply["request_sha256"])
            self.assertEqual("call-1", reply["invocation_id"])
            self.assertTrue(reply["result"]["receipt"]["replayed"])
            self.assertEqual(sent["result"]["output"], reply["result"]["output"])
            self.assertEqual("edited since", file.read_text("utf-8"))
            self.assertFalse(sent["result"]["receipt"]["replayed"])
            recovered.cancel_link(mqtt_bridge._desktop_task_scope(paired, self.envelope(), query), "call-1")
            probe()
            self.assertEqual(1, len(self.published))
            invoke.assert_not_called()
        changed = mqtt_bridge._execute_desktop_tool_request(
            None, {}, self.envelope(), request, dict(paired, link_secret="pair-two"))
        self.assertEqual("ambiguous_previous_execution", changed["result"]["error"]["code"])
        self.assertFalse(changed["result"]["output"])

    def test_duplicate_does_not_publish_a_failure_while_original_is_running(self):
        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))
        pending = []
        with patch.object(mqtt_bridge.threading, "Thread") as thread:
            thread.side_effect = lambda **kwargs: pending.append(kwargs["target"]) or unittest.mock.Mock()
            for message in ("first", "retry"):
                request = dict(self.request(), message_id=message)
                mqtt_bridge._route_desktop_tool_payload(None, paired, self.envelope(), request, "control")
            self.assertEqual(1, len(pending))
            self.assertFalse(self.published)
            pending.pop()()
            self.assertEqual(1, len(self.registry.calls))
            self.assertEqual(["succeeded"], [p["result"]["status"] for p in self.published])

    def test_reviewed_file_lookup_returns_candidates_not_contents_or_absolute_paths(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        documents = root / "documents"
        for relative in ("v1/quote.pdf", "v2/quote.pdf", "v2/quote-draft.pdf", "other.pdf"):
            source = documents / relative
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_bytes(b"private fixture: not a real PDF")
        registry = desktop_native_tools.DesktopNativeToolRegistry(
            state_root=root / "state", workspace_root=root / "work", known_roots={"documents": documents})
        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))

        def lookup(folder="documents", query="Quote", expiry=9_999_999_999_999, **filters):
            args = dict(root=folder, query=query, **filters)
            payload = dict(self.request(), workspace_id="", arguments=args, tool_id=desktop_native_tools.HOST_FILE_SEARCH,
                           idempotency_key=desktop_native_tools.canonical_input_sha256(args))
            payload["confirmation"] = dict(decision="approved", tool_id=payload["tool_id"],
                tool_version=payload["tool_version"], expires_at=expiry,
                arguments_sha256=desktop_native_tools.canonical_input_sha256(args))
            return mqtt_bridge._execute_desktop_tool_request(
                None, {}, self.envelope(), payload, paired)["result"]

        with patch.object(desktop_native_tools, "desktop_native_tool_registry", return_value=registry):
            result = lookup()
            self.assertEqual("succeeded", result["status"])
            files = result["output"]["files"]
            self.assertEqual({"v1/quote.pdf", "v2/quote.pdf", "v2/quote-draft.pdf"},
                             {item["relative_path"] for item in files})
            for item in files:
                self.assertEqual({"relative_path", "name", "size_bytes", "modified_at", "candidate_id"}, set(item))
                self.assertRegex(item["candidate_id"], r"^[a-f0-9]{32}$")
                self.assertGreater(item["modified_at"], 0)
            self.assertNotIn("private fixture", str(result))
            for relative, day in (("v1/quote.pdf", 1), ("v2/quote.pdf", 2),
                                  ("v2/quote-draft.pdf", 2), ("v2/quote.md", 2)):
                path = documents / relative
                path.touch()
                timestamp = datetime(2026, 1, day, 12).timestamp()
                os.utime(path, (timestamp, timestamp))
            filters = dict(modified_from="2026-01-02", modified_through="2026-01-02",
                           max_entries=1, extensions=["PDF"])
            self.assertTrue(lookup(**filters)["output"]["truncated"])
            exact = lookup(**filters, exclude_fragments=["DRAFT"])["output"]
            self.assertFalse(exact["truncated"])
            self.assertEqual(["v2/quote.pdf"], [item["relative_path"] for item in exact["files"]])
            self.assertEqual(0, lookup(**filters, exclude_fragments=["v2/"])["output"]["count"])
            self.assertEqual("invalid_search_date", lookup(modified_from="2026-02-29")["error"]["code"])
            self.assertEqual("invalid_search_date", lookup(
                modified_from="2026-03-01", modified_through="2026-02-28")["error"]["code"])
            self.assertEqual("search_scope_required", lookup("home")["error"]["code"])
            self.assertEqual("search_scope_required", lookup(query="  ")["error"]["code"])
            self.assertEqual("search_approval_required", lookup(expiry=1)["error"]["code"])
            self.assertEqual("search_root_unavailable", lookup("downloads")["error"]["code"])
            def denied(path, *, followlinks, onerror):
                onerror(PermissionError())
                return iter(())
            with patch("desktop_native_tools.os.walk", side_effect=denied):
                partial = lookup(query="missing")
                self.assertEqual("skipped", partial["verification"]["status"])
                self.assertEqual(1, partial["output"]["unreadable"])

    def test_only_selected_version_goes_to_originating_phone_once(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        documents = root / "documents"
        first = documents / "v1" / "quote.pdf"
        final = documents / "v2" / "quote.pdf"
        for path in (first, final):
            path.parent.mkdir(parents=True)
        first.write_bytes(b"first private draft")
        expected = b"%PDF-1.7\n" + b"synthetic" * 40000
        final.write_bytes(expected)
        registry = desktop_native_tools.DesktopNativeToolRegistry(
            state_root=root / "state", workspace_root=root / "work", known_roots={"documents": documents})
        self.enterContext(patch.object(desktop_native_tools, "desktop_native_tool_registry", return_value=registry))
        self.enterContext(patch.object(mqtt_bridge, "_receipt_binding_for_client", return_value="owner"))
        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))
        chunks = []

        disconnect = False
        def publish(_client, wire, payload, **kwargs):
            if payload["type"] == "artifact_chunk":
                self.assertEqual("owner", kwargs["document_recipient"])
                self.assertEqual("route-a", wire["_client_route_id"])
                if disconnect and payload["chunk_index"] == 1:
                    raise OSError("connection lost")
                chunks.append(payload)
            return True

        self.enterContext(patch.object(mqtt_bridge, "_publish_phone_payload", side_effect=publish))

        def invoke(tool, args, key, *, task="task-1", policy="foreground_document_once", client=paired):
            payload = dict(self.request(""), tool_id=tool, arguments=args, task_id=task,
                           invocation_id=key, idempotency_key=key)
            payload["confirmation"] = dict(decision="approved", tool_id=tool, policy=policy,
                tool_version=payload["tool_version"], expires_at=9_999_999_999_999,
                arguments_sha256=desktop_native_tools.canonical_input_sha256(args))
            return mqtt_bridge._execute_desktop_tool_request(None, {"_client_route_id": client["client_route_id"]},
                self.envelope(), payload, client)["result"]

        search = invoke(desktop_native_tools.HOST_FILE_SEARCH, dict(root="documents", query="quote"), "lookup")
        results = {row["relative_path"]: row for row in search["output"]["files"]}
        def selection(path):
            return dict(root="documents", relative_path=path, size_bytes=results[path]["size_bytes"],
                        candidate_id=results[path]["candidate_id"])
        selected = selection("v2/quote.pdf")
        tool = desktop_native_tools.HOST_FILE_RETURN
        denied = invoke(tool, selected, "generic", policy="galaxyssi_full_access")
        self.assertEqual("document_review_required", denied["error"]["code"])
        self.assertEqual("document_unavailable", invoke(tool, selected, "cross", task="other")["error"]["code"])
        self.assertEqual("document_unavailable", invoke(tool, selected, "peer",
            client=dict(paired, client_route_id="route-b"))["error"]["code"])
        self.assertEqual("document_unavailable", invoke(tool, dict(selected, relative_path="v1/quote.pdf"),
            "tamper")["error"]["code"])
        first.write_bytes(b"swapped")
        self.assertEqual("document_unavailable", invoke(tool, selection("v1/quote.pdf"), "changed")["error"]["code"])
        self.assertFalse(chunks)
        result = invoke(tool, selected, "receive")
        self.assertEqual("succeeded", result["status"], result.get("error"))
        self.assertEqual("skipped", result["verification"]["status"])
        self.assertEqual("queued", result["output"]["transfer"])
        self.assertTrue(invoke(tool, selected, "receive")["receipt"]["replayed"])
        self.assertEqual("document_unavailable", invoke(tool, selected, "other-key")["error"]["code"])
        self.assertEqual(2, len(chunks))
        self.assertEqual(expected, b"".join(base64.b64decode(c["data_b64"]) for c in chunks))
        self.assertEqual(hashlib.sha256(expected).hexdigest(), result["output"]["sha256"])
        self.assertNotIn(str(documents), str(chunks))
        self.assertNotIn("data_b64", str(result))
        chunks.clear()
        disconnect = True
        fresh = invoke(desktop_native_tools.HOST_FILE_SEARCH, dict(root="documents", query="quote"), "fresh")
        results = {row["relative_path"]: row for row in fresh["output"]["files"]}
        retry = selection("v2/quote.pdf")
        partial = invoke(tool, retry, "interrupted")
        self.assertEqual("unconfirmed", partial["output"]["transfer"])
        self.assertEqual("skipped", partial["verification"]["status"])
        self.assertTrue(invoke(tool, retry, "interrupted")["receipt"]["replayed"])
        self.assertEqual(1, len(chunks))
        self.assertEqual("document_unavailable", invoke(tool, retry, "again")["error"]["code"])
        with patch.object(registry.file_selections, "now", return_value=9_999_999_999):
            self.assertEqual("document_unavailable", invoke(tool, selection("v1/quote.pdf"), "expired")["error"]["code"])
        ledger = registry.receipts.path.read_text(encoding="utf-8")
        for secret in ("quote.pdf", selected["candidate_id"], "first private draft", "synthetic"):
            self.assertNotIn(secret, ledger)
        restored = desktop_native_tools.DesktopNativeToolRegistry(
            state_root=root / "state", workspace_root=root / "work", known_roots={"documents": documents})
        with patch.object(desktop_native_tools, "desktop_native_tool_registry", return_value=restored), \
             patch.object(restored.file_selections, "prepare") as prepare, patch("desktop_native_tools.os.walk") as walk:
            for check in (invoke(tool, selected, "receive"), invoke(tool, retry, "interrupted"),
                          invoke(desktop_native_tools.HOST_FILE_SEARCH, dict(root="documents", query="quote"), "lookup")):
                self.assertEqual("ambiguous_previous_execution", check["error"]["code"])
                self.assertFalse(check["error"]["retryable"])
            prepare.assert_not_called()
            walk.assert_not_called()
        self.assertEqual(1, len(chunks))

    def test_kill_signal_ack_is_not_a_stop_receipt(self):
        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))
        cancel = dict(self.request(), type=mqtt_bridge.DESKTOP_TOOL_CALL_CANCEL_TYPE)
        with patch.object(self.registry, "cancel_link", create=True, return_value=True):
            mqtt_bridge._route_desktop_tool_payload(None, paired, self.envelope(), cancel, "control")
        ack = self.published[-1]
        self.assertTrue(ack["stop_signal_sent"])
        self.assertFalse(ack["cancelled"])
        self.assertEqual("cancel_received", ack["stage"])

    def test_cancel_must_match_encrypted_conversation(self):
        paired = dict(signal_name="galaxyssi:phone-a", client_route_id="route-a", access=grant_for_executor(True))
        cancel = dict(self.request(), type=mqtt_bridge.DESKTOP_TOOL_CALL_CANCEL_TYPE)
        self.assertTrue(mqtt_bridge._route_desktop_tool_payload(
            None, paired, self.envelope("another-chat"), cancel, "control"))
        self.assertEqual([], self.published)


if __name__ == "__main__":
    unittest.main()

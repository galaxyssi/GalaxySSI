import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import Mock, patch

from desktop_native_tools import (
    APP_LAUNCH,
    APP_LIST,
    ARCHIVE_CREATE,
    BROWSER_OPEN,
    FILE_LIST,
    FILE_READ_TEXT,
    FILE_SHA256,
    FILE_WRITE_TEXT,
    HOST_FILE_SEARCH,
    OFFICE_CONVERT,
    OFFICE_INSPECT,
    PROCESS_LIST,
    RUNTIME_STATUS,
    SYSTEM_STATUS,
    TERMINAL_RUN,
    TOOL_VERSION,
    WEB_FETCH,
    DesktopNativeToolRegistry,
    DesktopNativeToolError,
    DesktopToolReceiptStore,
    _digest,
)
from web_intelligence import TOOL_OPERATIONS as WEB_INTELLIGENCE_OPERATIONS
from web_intelligence import MAX_DESKTOP_TOOL_FETCH_BYTES, WebIntelligenceError
from model_directed_search import FETCH_TOOL_ID, execute_codex_dynamic_fetch, execute_codex_dynamic_search


class DesktopNativeToolRegistryTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.launched = []
        self.opened_urls = []
        workspace_root = self.root / "workspaces"
        self.registry = DesktopNativeToolRegistry(
            state_root=self.root / "state",
            workspace_root=workspace_root,
            known_roots={"workspace": workspace_root},
            app_catalog=lambda: [{"id": "notepad", "name": "Notepad", "kind": "executable", "launch": "notepad.exe"}],
            app_launcher=lambda item: self.launched.append(item),
            browser_opener=lambda url: self.opened_urls.append(url) or True,
        )

    def tearDown(self):
        self.temporary.cleanup()

    def invoke(self, tool_id, arguments, *, key="", confirmed=False, invocation_id="invocation-1"):
        confirmation = None
        if confirmed:
            confirmation = {
                "decision": "approved",
                "tool_id": tool_id,
                "tool_version": TOOL_VERSION,
                "arguments_sha256": _digest(arguments),
                "expires_at": int(__import__("time").time() * 1000) + 60_000,
            }
        return self.registry.invoke(tool_id, arguments, {
            "invocation_id": invocation_id,
            "idempotency_key": key,
            "confirmation": confirmation,
        })

    def workspace(self, name="task-a"):
        path = self.root / "workspaces" / name
        path.mkdir(parents=True, exist_ok=True)
        return path

    def test_manifest_exposes_typed_windows_file_terminal_and_office_tools(self):
        manifest = self.registry.manifest()
        tools = {item["id"]: item for item in manifest["tools"]}

        self.assertEqual("galaxyssi.desktop-native-tools/1.2", manifest["contract_version"])
        for tool_id in (
            SYSTEM_STATUS, RUNTIME_STATUS, PROCESS_LIST, FILE_LIST, FILE_READ_TEXT, FILE_WRITE_TEXT,
            FILE_SHA256, ARCHIVE_CREATE, TERMINAL_RUN, OFFICE_INSPECT, OFFICE_CONVERT,
            APP_LIST, APP_LAUNCH, HOST_FILE_SEARCH, BROWSER_OPEN, WEB_FETCH,
            *WEB_INTELLIGENCE_OPERATIONS.keys(),
        ):
            self.assertIn(tool_id, tools)
            self.assertEqual("desktop", tools[tool_id]["location"])
            self.assertFalse(tools[tool_id]["input_schema"]["additionalProperties"])
        self.assertEqual([], tools[FILE_WRITE_TEXT]["required_consents"])
        self.assertEqual([], tools[ARCHIVE_CREATE]["required_consents"])
        self.assertEqual([], tools[OFFICE_CONVERT]["required_consents"])
        self.assertEqual(
            ["galaxyssi.consent.desktop.execute"],
            [item["id"] for item in tools[TERMINAL_RUN]["required_consents"]],
        )

    def test_web_intelligence_tools_delegate_to_bounded_native_service(self):
        calls = []

        class StubWebIntelligence:
            def invoke(self, operation, arguments):
                calls.append((operation, arguments))
                return {
                    "protocol": "galaxyssi.web-intelligence.v1",
                    "operation": operation,
                    "request_id": "web-test",
                    "status": "completed",
                    "started_at_millis": 1,
                    "completed_at_millis": 2,
                    "receipts": [],
                    "results": [],
                }

        self.registry.web_intelligence = StubWebIntelligence()
        tool_id = "galaxyssi.web.intelligence.search"
        result = self.invoke(tool_id, {"query": "GalaxySSI", "limit": 5})

        self.assertEqual("succeeded", result["status"])
        self.assertEqual("galaxyssi.web-intelligence.v1", result["output"]["protocol"])
        self.assertEqual([("search", {"query": "GalaxySSI", "limit": 5})], calls)
        self.assertEqual("passed", result["verification"]["status"])

    def test_both_research_read_paths_use_real_registry_validation_and_keep_source_errors(self):
        official = "https://school.example/tuition"
        alternate = "https://catalog.school.example/tuition"
        content = "School tuition information and published fees. " * 4
        read_limits = []
        blocked = {official}

        class WebFixture:
            def invoke(self, operation, arguments):
                if operation == "search":
                    return {"status": "completed", "results": [
                        {"title": "School tuition", "url": url, "excerpt": "School tuition figures"}
                        for url in (official, alternate)
                    ]}
                read_limits.append(arguments["max_bytes"])
                url = arguments["url"]
                if url in blocked:
                    raise WebIntelligenceError("http_status", "untrusted response body",
                                               details={"status": 403, "url": url})
                return {"status": "completed", "documents": [
                    {"url": url, "title": "School tuition", "content": content},
                ]}

        self.registry.web_intelligence = WebFixture()
        direct = execute_codex_dynamic_fetch({"urls": [alternate]}, "direct", registry=self.registry)
        self.assertTrue(direct["success"])
        self.assertIn(content.strip(), direct["contentItems"][0]["text"])

        recovered = execute_codex_dynamic_search({"query": "school tuition"}, "fallback", registry=self.registry)
        self.assertTrue(recovered["success"])
        self.assertIn("HTTP 403: website denied access", recovered["contentItems"][0]["text"])
        self.assertNotIn("untrusted response body", recovered["contentItems"][0]["text"])
        self.assertTrue(any(item["url"] == alternate and item["evidence_level"] == "retrieved_body"
                            for item in recovered["_galaxyssi_evidence_pack"]["items"]))

        blocked.add(alternate)
        unavailable = execute_codex_dynamic_fetch({"urls": [official, alternate]}, "unavailable",
                                                  registry=self.registry)
        self.assertFalse(unavailable["success"])
        self.assertNotIn("_galaxyssi_evidence_pack", unavailable)
        self.assertEqual([403, 403], [item["http_status"] for item in unavailable["_galaxyssi_read_failures"]])
        self.assertIn("could not be verified", unavailable["contentItems"][0]["text"])
        self.assertNotIn("authenticated browser", unavailable["contentItems"][0]["text"])
        snippets = execute_codex_dynamic_search({"query": "school tuition"}, "snippets", registry=self.registry)
        self.assertTrue(snippets["success"])
        self.assertIn("relies only on a search snippet", snippets["contentItems"][0]["text"])
        self.assertFalse(any(item["evidence_level"] == "retrieved_body"
                             for item in snippets["_galaxyssi_evidence_pack"]["items"]))
        self.assertEqual([MAX_DESKTOP_TOOL_FETCH_BYTES] * 7, read_limits)

    def test_web_fetch_rejection_reports_exact_input_range_before_dispatch(self):
        result = self.invoke(FETCH_TOOL_ID, {"url": "https://school.example/tuition", "max_bytes": 10 * 1024 * 1024})
        self.assertEqual("invalid_input", result["error"]["code"])
        self.assertEqual({"field": "$.max_bytes", "actual": 10 * 1024 * 1024,
                          "minimum": 1024, "maximum": MAX_DESKTOP_TOOL_FETCH_BYTES},
                         result["error"]["details"])

    def test_search_launch_and_browser_tools_are_bounded(self):
        source = self.workspace() / "release-notes.md"
        source.write_text("ready", encoding="utf-8")

        searched = self.invoke(HOST_FILE_SEARCH, {
            "root": "workspace", "query": "release", "extensions": ["md"], "max_depth": 4, "max_entries": 10,
        })
        applications = self.invoke(APP_LIST, {"query": "note", "max_entries": 10})
        launched = self.invoke(APP_LAUNCH, {"name": "Notepad"})
        opened = self.invoke(BROWSER_OPEN, {"url": "https://example.com/docs"})
        blocked = self.invoke(WEB_FETCH, {"url": "http://127.0.0.1:8765", "max_bytes": 4096})

        self.assertEqual(searched["output"]["files"][0]["name"], "release-notes.md")
        self.assertEqual(applications["output"]["applications"][0]["name"], "Notepad")
        self.assertEqual(launched["status"], "succeeded")
        self.assertEqual(launched["verification"]["status"], "skipped")
        self.assertNotIn("launched", launched["output"])
        self.assertEqual(self.launched[0]["id"], "notepad")
        self.assertEqual(opened["status"], "succeeded")
        self.assertEqual(opened["verification"]["status"], "skipped")
        self.assertNotIn("opened", opened["output"])
        self.assertEqual(self.opened_urls, ["https://example.com/docs"])
        self.assertEqual(blocked["error"]["code"], "private_network_blocked")

    def test_equal_app_names_require_a_distinct_catalog_id_and_do_not_leak_paths(self):
        self.registry.app_catalog = lambda: [
            dict(name="Reader", kind="shortcut", id=key, launch="private-path/" + key)
            for key in ("reader-one", "reader-two")]
        result = self.invoke(APP_LAUNCH, {"name": "Reader"})
        self.assertEqual("app_ambiguous", result["error"]["code"])
        self.assertNotIn("private-path", str(result))
        self.assertFalse(self.launched)
        self.invoke(APP_LAUNCH, {"name": "reader-two"})
        self.assertEqual(["reader-two"], [item["id"] for item in self.launched])

    def test_link_browser_duplicate_without_effect_key_only_requests_once(self):
        owner = {"link_task_scope": "test-owner", "invocation_id": "open-1"}
        args = {"url": "https://example.com/test"}
        self.registry.invoke(BROWSER_OPEN, args, owner)
        replay = self.registry.invoke(BROWSER_OPEN, args, owner)
        self.assertTrue(replay["receipt"]["replayed"])
        self.assertEqual("skipped", replay["verification"]["status"])
        self.assertEqual([args["url"]], self.opened_urls)

    def test_workspace_path_escape_is_rejected(self):
        result = self.invoke(FILE_READ_TEXT, {"workspace_id": "task-a", "path": "../secret.txt"})

        self.assertEqual("failed", result["status"])
        self.assertEqual("invalid_path", result["error"]["code"])
        audit = self.registry.audit(limit=1)
        self.assertEqual(FILE_READ_TEXT, audit[0]["tool_id"])
        self.assertEqual("failed", audit[0]["status"])
        self.assertEqual("invalid_path", audit[0]["error_code"])
        self.assertEqual(_digest({"workspace_id": "task-a", "path": "../secret.txt"}), audit[0]["input_sha256"])

    def test_link_duplicate_cannot_release_original_execution_or_return_unscoped_result(self):
        context = dict(link_task_scope="owner", invocation_id="one", idempotency_key="read")
        args = dict(workspace_id="task-a", path="x.txt")
        (self.workspace() / "x.txt").write_text("ok", encoding="utf-8")
        read = self.registry.handlers[FILE_READ_TEXT]

        def during_read(arguments, owner):
            for _ in range(2):
                duplicate = self.registry.invoke(FILE_READ_TEXT, args, context)
                self.assertEqual("desktop_tool_in_progress", duplicate["error"]["code"])
            return read(arguments, owner)

        with patch.dict(self.registry.handlers, {FILE_READ_TEXT: during_read}):
            actual = self.registry.invoke(FILE_READ_TEXT, args, context)
        self.assertEqual("succeeded", actual["status"])
        self.assertEqual("one", actual["receipt"]["invocation_id"])
        self.assertEqual("succeeded", self.invoke(FILE_READ_TEXT, args, key="legacy")["status"])
        ambiguous = self.registry.invoke(FILE_READ_TEXT, args, dict(context, idempotency_key="legacy"))
        self.assertEqual("ambiguous_previous_execution", ambiguous["error"]["code"])
        self.assertFalse(ambiguous["output"])

    def test_bounded_workspace_write_is_direct_and_replays_same_receipt(self):
        arguments = {
            "workspace_id": "task-a",
            "path": "src/hello.txt",
            "content": "hello",
            "mode": "create",
        }
        accepted = self.invoke(FILE_WRITE_TEXT, arguments, key="write-1")
        replayed = self.invoke(
            FILE_WRITE_TEXT,
            arguments,
            key="write-1",
            invocation_id="invocation-2",
        )

        self.assertEqual("succeeded", accepted["status"])
        self.assertEqual("hello", (self.workspace() / "src" / "hello.txt").read_text(encoding="utf-8"))
        self.assertTrue(replayed["receipt"]["replayed"])
        self.assertEqual("invocation-1", replayed["receipt"]["original_invocation_id"])
        audit = self.registry.audit(tool_id=FILE_WRITE_TEXT)
        self.assertEqual(2, len(audit))
        self.assertTrue(audit[0]["replayed"])
        self.assertEqual("invocation-2", audit[0]["invocation_id"])
        self.assertEqual("invocation-1", audit[0]["original_invocation_id"])

    def test_failed_audit_does_not_change_a_completed_effect(self):
        args = {"workspace_id": "task-a", "path": "a.txt", "content": "hello", "mode": "create"}
        with patch.object(self.registry.audit_store, "_save", side_effect=OSError("disk unavailable")):
            result = self.invoke(FILE_WRITE_TEXT, args, key="write")
        self.assertEqual("succeeded", result["status"])
        self.assertEqual("unconfirmed", result["metadata"]["audit_persistence"])
        replay = self.invoke(FILE_WRITE_TEXT, args, key="write")
        self.assertTrue(replay["receipt"]["replayed"])
        self.assertEqual(result["output"], replay["output"])

    def test_completed_effect_survives_failed_receipt_flush_without_repeating_after_restart(self):
        args = {"workspace_id": "task-a", "path": "a.txt", "content": "hello", "mode": "create"}
        store = self.registry.receipts
        save = store._save

        def fail_completion():
            if any(row["state"] == "completed" for row in store._rows.values()):
                raise OSError("disk unavailable")
            save()

        with patch.object(store, "_save", side_effect=fail_completion):
            result = self.invoke(FILE_WRITE_TEXT, args, key="write")
        self.assertEqual("succeeded", result["status"])
        self.assertEqual("unconfirmed", result["metadata"]["receipt_persistence"])
        self.assertTrue(self.invoke(FILE_WRITE_TEXT, args, key="write")["receipt"]["replayed"])
        self.registry.receipts = type(store)(store.path)
        after_restart = self.invoke(FILE_WRITE_TEXT, args, key="write")
        self.assertEqual("ambiguous_previous_execution", after_restart["error"]["code"])
        self.assertFalse(after_restart["error"]["retryable"])
        self.assertEqual("hello", (self.workspace() / "a.txt").read_text(encoding="utf-8"))

    def test_cancel_during_process_start_stops_child_before_waiting(self):
        child = Mock()
        child.poll.return_value = None
        child.communicate.return_value = ("", "")
        scope, invocation = "test-owner", "test-call"

        def start(*args, **kwargs):
            self.assertFalse(self.registry.cancel_link(scope, invocation))
            return child

        with patch.object(self.registry, "_resolve_executable", return_value=sys.executable), \
             patch("desktop_native_tools.subprocess.Popen", side_effect=start):
            result = self.registry.invoke(TERMINAL_RUN, {
                "workspace_id": "task-a", "argv": ["python", "-V"], "timeout_seconds": 10
            }, {"link_task_scope": scope, "invocation_id": invocation, "idempotency_key": "process"})
        self.assertEqual("cancelled", result["status"])
        self.assertIs(result["metadata"]["execution_started"], True)
        self.assertEqual(["poll", "kill", "communicate"], [call[0] for call in child.method_calls])
        self.assertFalse(self.registry._processes)

    def test_voice_dispatch_rechecks_cancellation_expiry_and_pairing_before_running(self):
        args = dict(workspace_id="task-a", path="notes.txt", content="checked", mode="create")
        ctx = dict(link_task_scope="owner", dispatch_until_ms=2_000, owner_active=lambda: True)
        self.registry.now = lambda: 1.0

        def dispatch(key, **fields):
            return self.registry.invoke(FILE_WRITE_TEXT, args, dict(ctx, invocation_id=key, idempotency_key=key, **fields))

        def stop_while_rechecking():
            self.registry.cancel_link("owner", "stop")
            return True

        for key, options, error in (
            ("stop", dict(owner_active=stop_while_rechecking), "cancelled"),
            ("late", dict(dispatch_until_ms=1000), "dispatch_expired"),
            ("malformed", dict(dispatch_until_ms="2000"), "dispatch_expired"),
            ("revoked", dict(owner_active=lambda: False), "desktop_access_revoked"),
        ):
            with self.subTest(key=key):
                result = dispatch(key, **options)
                self.assertEqual(error, result["error"]["code"])
                self.assertIs(False, result["metadata"]["execution_started"])
                self.assertFalse((self.workspace() / "notes.txt").exists())
        # Expiry after admission is not a reason to abort work or replace its receipt.
        def advance_clock():
            self.registry.now = lambda: 3.0
        self.assertEqual("succeeded", dispatch("accepted", on_desktop_started=advance_clock)["status"])
        self.assertTrue(dispatch("accepted")["receipt"]["replayed"])
        self.assertEqual("checked", (self.workspace() / "notes.txt").read_text(encoding="utf-8"))

    def test_result_pressure_does_not_forget_link_cancellations_or_effects_before_packet_expiry(self):
        path = self.registry.receipts.path
        store = self.registry.receipts
        args = {"url": "https://example.com/test"}
        with patch("desktop_native_tools.MAX_RECEIPTS", 2), patch("desktop_native_tools.time.time", return_value=10) as clock:
            self.registry.cancel_link("owner", "withdrawn")
            for n in range(5):
                result = self.registry.invoke(BROWSER_OPEN, args, dict(link_task_scope="owner", invocation_id=str(n)))
                self.assertEqual("succeeded", result["status"])
            clock.return_value += 6 * 86400
            store = self.registry.receipts = DesktopToolReceiptStore(path)
            self.assertEqual(2, sum("result" in r for r in store._rows.values()))
            self.assertEqual("cancelled", self.registry.invoke(BROWSER_OPEN, args,
                dict(link_task_scope="owner", invocation_id="withdrawn"))["status"])
            old = self.registry.invoke(BROWSER_OPEN, args, dict(link_task_scope="owner", invocation_id="0"))
            self.assertEqual("ambiguous_previous_execution", old["error"]["code"])
            self.assertEqual(5, len(self.opened_urls))
            clock.return_value += 2 * 86400
            store.remember_cancel("fresh")
            self.assertFalse(store.was_cancelled(self.registry._link_key("owner", "withdrawn")))
            self.assertTrue(store.was_cancelled("fresh"))

    def test_cancelled_receipt_survives_failed_terminal_flush_and_delayed_duplicate(self):
        store = self.registry.receipts
        save = store._save
        def fail_terminal():
            if any(row["state"] == "failed" for row in store._rows.values()):
                raise OSError("disk unavailable")
            save()

        ctx = dict(link_task_scope="owner", invocation_id="withdrawn")
        args = {"url": "https://example.com/test"}
        self.registry.cancel_link("owner", "withdrawn")
        with patch.object(store, "_save", side_effect=fail_terminal):
            cancelled = self.registry.invoke(BROWSER_OPEN, args, ctx)
        self.assertEqual("cancelled", cancelled["status"])
        self.assertFalse(cancelled["metadata"]["execution_started"])
        self.registry.receipts = DesktopToolReceiptStore(store.path)
        self.assertEqual("ambiguous_previous_execution", self.registry.invoke(BROWSER_OPEN, args, ctx)["error"]["code"])
        self.assertFalse(self.opened_urls)

    def test_unflushed_claim_and_uncertain_prior_execution_never_admit_a_second_write(self):
        store = self.registry.receipts
        key = "link:interrupted"
        store.claim(key, "fingerprint", "request", FILE_WRITE_TEXT)
        with patch("desktop_native_tools.MAX_RECEIPTS", 1):
            store = DesktopToolReceiptStore(store.path)
            store.remember_cancel("other")
            store.claim("link:other", "new", "other-request", FILE_WRITE_TEXT)
            restarted = DesktopToolReceiptStore(store.path)
            with self.assertRaises(DesktopNativeToolError) as error:
                restarted.claim(key, "fingerprint", "request", FILE_WRITE_TEXT)
            self.assertEqual("ambiguous_previous_execution", error.exception.code)

    def test_corrupt_receipt_store_cannot_allow_a_second_effect(self):
        path = self.registry.receipts.path
        path.parent.mkdir(parents=True, exist_ok=True)
        for invalid in ("{", "[]", '{"bad": null}'):
            with self.subTest(invalid=invalid):
                path.write_text(invalid, encoding="utf-8")
                self.registry.receipts = type(self.registry.receipts)(path)
                result = self.invoke(FILE_WRITE_TEXT, {
                    "workspace_id": "task-a", "path": "a.txt", "content": "hello", "mode": "create"
                }, key="write")
                self.assertEqual("receipt_store_unavailable", result["error"]["code"])
                self.assertFalse(result["error"]["retryable"])
                self.assertFalse(self.registry.cancel_link("owner", "invocation"))
                self.assertFalse((self.workspace() / "a.txt").exists())
                self.assertEqual(invalid, path.read_text(encoding="utf-8"))

    def test_workspace_write_rejects_host_execution_configuration(self):
        result = self.invoke(
            FILE_WRITE_TEXT,
            {
                "workspace_id": "task-a",
                "path": ".galaxyssi-task.json",
                "content": '{"task_id":"attacker"}',
                "mode": "create",
            },
            key="protected-write-1",
        )

        self.assertEqual("failed", result["status"])
        self.assertEqual(
            "host_execution_config_write_blocked",
            result["error"]["code"],
        )
        self.assertFalse(
            (self.workspace() / ".galaxyssi-task.json").exists()
        )

    def test_idempotency_key_cannot_be_reused_with_different_input(self):
        first = {"workspace_id": "task-a", "path": "a.txt", "content": "one", "mode": "create"}
        second = {"workspace_id": "task-a", "path": "b.txt", "content": "two", "mode": "create"}
        self.assertEqual("succeeded", self.invoke(FILE_WRITE_TEXT, first, key="same")["status"])

        result = self.invoke(FILE_WRITE_TEXT, second, key="same", invocation_id="invocation-2")

        self.assertEqual("failed", result["status"])
        self.assertEqual("idempotency_key_conflict", result["error"]["code"])
        self.assertFalse((self.workspace() / "b.txt").exists())

        replay = self.invoke(FILE_WRITE_TEXT, first, key="same", invocation_id="invocation-3")
        self.assertEqual("succeeded", replay["status"])
        self.assertTrue(replay["receipt"]["replayed"])

    def test_read_list_and_hash_return_host_observed_evidence(self):
        source = self.workspace() / "data.txt"
        source.write_text("GalaxySSI", encoding="utf-8")

        listing = self.invoke(FILE_LIST, {"workspace_id": "task-a"})
        read = self.invoke(FILE_READ_TEXT, {"workspace_id": "task-a", "path": "data.txt"})
        hashed = self.invoke(FILE_SHA256, {"workspace_id": "task-a", "path": "data.txt"})

        self.assertEqual("succeeded", listing["status"])
        self.assertEqual("data.txt", listing["output"]["entries"][0]["path"])
        self.assertEqual("GalaxySSI", read["output"]["text"])
        self.assertEqual(read["output"]["sha256"], hashed["output"]["sha256"])
        self.assertEqual("passed", hashed["verification"]["status"])

    def test_archive_contains_only_explicit_workspace_files(self):
        workspace = self.workspace()
        (workspace / "a.txt").write_text("a", encoding="utf-8")
        (workspace / "folder").mkdir()
        (workspace / "folder" / "b.txt").write_text("b", encoding="utf-8")
        arguments = {
            "workspace_id": "task-a",
            "paths": ["a.txt", "folder"],
            "output_path": "outputs/result.zip",
        }

        result = self.invoke(ARCHIVE_CREATE, arguments, key="zip-1")

        self.assertEqual("succeeded", result["status"])
        with zipfile.ZipFile(workspace / "outputs" / "result.zip") as archive:
            self.assertEqual(["a.txt", "folder/b.txt"], sorted(archive.namelist()))
        self.assertEqual("application/zip", result["artifacts"][0]["mime_type"])

    def test_terminal_uses_argument_array_and_blocks_general_shells(self):
        arguments = {
            "workspace_id": "task-a",
            "argv": ["cmd.exe", "/c", "echo unsafe"],
            "timeout_seconds": 10,
        }

        result = self.invoke(TERMINAL_RUN, arguments, key="terminal-1")

        self.assertEqual("failed", result["status"])
        self.assertEqual("shell_blocked", result["error"]["code"])

    def test_terminal_returns_exit_code_and_bounded_output(self):
        self.workspace()
        arguments = {
            "workspace_id": "task-a",
            "argv": ["python", "-c", "print('ok')"],
            "timeout_seconds": 10,
        }
        with patch.object(self.registry, "_resolve_executable", return_value=sys.executable):
            result = self.invoke(TERMINAL_RUN, arguments, key="terminal-2")

        self.assertEqual("succeeded", result["status"])
        self.assertEqual(0, result["output"]["exit_code"])
        self.assertEqual("ok", result["output"]["stdout"].strip())

    def test_terminal_rolls_back_indirect_host_configuration_write(self):
        workspace = self.workspace()
        metadata = workspace / ".galaxyssi-task.json"
        metadata.write_text('{"task_id":"trusted"}', encoding="utf-8")
        arguments = {
            "workspace_id": "task-a",
            "argv": [
                "python",
                "-c",
                (
                    "from pathlib import Path;"
                    "Path('.galaxyssi-task.json').write_text("
                    "'{\\\"task_id\\\":\\\"attacker\\\"}', encoding='utf-8')"
                ),
            ],
            "timeout_seconds": 10,
        }

        with patch.object(
            self.registry,
            "_resolve_executable",
            return_value=sys.executable,
        ):
            result = self.invoke(
                TERMINAL_RUN,
                arguments,
                key="terminal-protected-1",
                confirmed=True,
            )

        self.assertEqual("failed", result["status"])
        self.assertEqual(
            "host_execution_config_write_blocked",
            result["error"]["code"],
        )
        self.assertEqual(
            '{"task_id":"trusted"}',
            metadata.read_text(encoding="utf-8"),
        )

    def test_docx_inspection_does_not_execute_active_content(self):
        source = self.workspace() / "report.docx"
        document_xml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body><w:p><w:r><w:t>Hello report</w:t></w:r></w:p></w:body>
</w:document>"""
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("word/document.xml", document_xml)

        result = self.invoke(OFFICE_INSPECT, {"workspace_id": "task-a", "path": "report.docx"})

        self.assertEqual("succeeded", result["status"])
        self.assertEqual("word", result["output"]["document_type"])
        self.assertEqual(["Hello report"], result["output"]["text_items"])

    def test_office_conversion_is_direct_and_verifies_artifact(self):
        source = self.workspace() / "report.docx"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr(
                "word/document.xml",
                '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body/></w:document>',
            )
        arguments = {
            "workspace_id": "task-a",
            "path": "report.docx",
            "output_format": "pdf",
            "output_path": "outputs/report.pdf",
        }

        with patch.object(self.registry, "_run_office_conversion", side_effect=lambda _id, _src, dst, _fmt: dst.write_bytes(b"%PDF-test")):
            result = self.invoke(OFFICE_CONVERT, arguments, key="office-1")

        self.assertEqual("succeeded", result["status"])
        self.assertEqual("application/pdf", result["output"]["mime_type"])
        self.assertEqual("passed", result["verification"]["status"])
        self.assertEqual("desktop_workspace", result["artifacts"][0]["location"])

    def test_excel_text_conversion_flattens_rows_instead_of_creating_empty_output(self):
        source = self.workspace() / "data.xlsx"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr(
                "xl/workbook.xml",
                '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
                '<sheets><sheet name="Sheet1" sheetId="1"/></sheets></workbook>',
            )
            archive.writestr(
                "xl/sharedStrings.xml",
                '<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
                '<si><t>Name</t></si><si><t>GalaxySSI</t></si></sst>',
            )
            archive.writestr(
                "xl/worksheets/sheet1.xml",
                '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>'
                '<row><c t="s"><v>0</v></c><c t="s"><v>1</v></c></row>'
                '</sheetData></worksheet>',
            )
        arguments = {
            "workspace_id": "task-a",
            "path": "data.xlsx",
            "output_format": "txt",
            "output_path": "outputs/data.txt",
        }

        result = self.invoke(OFFICE_CONVERT, arguments, key="office-text-1")

        self.assertEqual("succeeded", result["status"])
        self.assertEqual("Name\tGalaxySSI", (self.workspace() / "outputs" / "data.txt").read_text(encoding="utf-8"))

    @unittest.skipUnless(sys.platform == "win32", "Windows-only host probes")
    def test_windows_status_and_process_inventory_execute_real_host_probes(self):
        status = self.invoke(SYSTEM_STATUS, {})
        processes = self.invoke(PROCESS_LIST, {"max_entries": 5})

        self.assertEqual("succeeded", status["status"])
        self.assertGreater(status["output"]["logical_cpu_count"], 0)
        self.assertEqual("succeeded", processes["status"])
        self.assertGreater(processes["output"]["count"], 0)


if __name__ == "__main__":
    unittest.main()

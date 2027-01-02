"""Only synthetic conversations. No installed Codex, network or phone required."""
from contextlib import closing, nullcontext
import base64
import json
import os
import sqlite3
import subprocess
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import uuid

from codex_voice_project import ProjectServer, ProjectStop
from remote_codex import RemoteCodex, ReplyStream
from remote_codex_composer import DraftPlan, NativeComposer, _read_hint, _THREAD_EDITOR, _write_editor
from remote_codex_listener import submit_loaded
from remote_codex_hint_vision import PaintedSuggestions
from remote_codex_content import thread_state
from remote_codex_index import state_delta
from remote_codex_native import display_title, native_turns
from voice_project_catalog import Conversation
from voice_project_roots import Checkout, directory
from test_voice_projects import ProjectFixture
from voice_project_bindings import VoiceProjects


def simulate_editor(visible, submit):
    """Run the real private-pipe protocol without a native app or a model."""
    def window(op, target, title, *, goal, validate, checkpoint, draft):
        payload = None

        def exchange(line):
            nonlocal payload
            if payload is None:
                payload = json.loads(line)
                return "filled"
            if line == "go":
                submit(op, payload["goal"])
                visible[0] = ""
                return "restore" if payload["restore"] else "invoked"
            if line == "cancel":
                return "restore"
            visible[0] = base64.b64decode(line[1:]).decode()
            return "restored:invoked"

        state = "draft:" + base64.b64encode(visible[0].encode()).decode() if visible[0] else "ready"
        return _write_editor(state, exchange, validate, goal, checkpoint, draft)
    return window


class DraftTests(unittest.TestCase):
    def test_explicit_sends_never_consume_cached_or_empty_drafts(self):
        calls = []
        cache = {"key": ["cHJpb3I="]}
        for draft, reason in (("", "native_draft_empty"), (" ", "native_draft_empty"),
                              ("a" * 15999, "native_draft_long")):
            with self.assertRaisesRegex(ProjectStop, reason):
                simulate_editor([draft], lambda *_: calls.append(1))("send", "t", "", goal="phone",
                    validate=lambda: None, checkpoint=lambda: calls.append(2),
                    draft=(cache, "key", lambda: True, DraftPlan("merge")))
        self.assertEqual(calls, [])
        self.assertEqual(cache, {"key": ["cHJpb3I="]})

    def test_merge_rollback_before_activation_preserves_desktop(self):
        calls = []
        def exchange(line):
            calls.append(line)
            return ["filled", "restore", "restored:native_target"][len(calls)-1]
        def reject():
            raise ProjectStop("project_stale")
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            _write_editor("draft:YWJj", exchange, lambda: None, "phone", reject,
                          ({}, "key", lambda: True, DraftPlan("merge")))
        self.assertEqual(json.loads(calls[0]), dict(goal="abc\n\nphone", restore=False))
        self.assertEqual(calls[1:], ["cancel", ":YWJj"])

    def test_cancel_rolls_back_before_releasing_the_helper(self):
        from remote_codex_composer import _write_editor
        cache, sent = {}, []
        def exchange(line):
            sent.append(line)
            return ["filled", "restore", "restored:native_target"][len(sent) - 1]
        def reject():
            raise ProjectStop("project_stale")
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            _write_editor("draft:YWJj", exchange, lambda: None, "phone", reject, (cache, "one", lambda: True))
        self.assertEqual(sent[1:], ["cancel", ":YWJj"])
        self.assertEqual(json.loads(sent[0]), dict(goal="phone", restore=True))
        self.assertFalse(cache)

    def test_route_change_never_moves_draft_to_another_conversation(self):
        from remote_codex_composer import _write_editor
        cache = {}
        def write(key, live):
            lines = []
            def exchange(line):
                lines.append(line)
                return ["filled", "restore", "restored:invoked" if line else "invoked"][len(lines)-1]
            self.assertEqual(_write_editor("ready" if live else "draft:YWJj", exchange, lambda: None,
                                          "new", lambda: None, (cache, key, lambda: live)), "invoked")
            return lines
        self.assertEqual(write("one", False)[-1], "")
        self.assertEqual(cache, {"one": ["YWJj"]})
        self.assertEqual(write("another", True)[-1], ":")
        self.assertEqual(write("one", True)[-1], ":YWJj")
        self.assertFalse(cache)

    def test_new_draft_neither_blocks_another_send_nor_overwrites_a_displaced_draft(self):
        from remote_codex_composer import _write_editor
        cache = {"chat": ["b2xk"]}
        calls = []
        def exchange(line):
            calls.append(line)
            return ["filled", "restore", "restored:invoked"][len(calls)-1]
        args = (lambda: None, "another", lambda: None, (cache, "chat", lambda: True))
        self.assertEqual(_write_editor("draft:bmV3", exchange, *args), "invoked")
        self.assertEqual(calls[1:], ["go", ":bmV3"])
        self.assertEqual(cache, {"chat": ["b2xk"]})
        self.assertEqual(_write_editor("draft:bmV3", lambda _: "draft_changed", *args), "native_draft")
        self.assertEqual(cache, {"chat": ["b2xk"]})

    @unittest.skipUnless(os.name == "nt", "Windows editor")
    def test_windows_draft_transaction(self):
        # Run the production PowerShell transaction against an in-memory editor.
        # No UI enumeration, real keystrokes, clipboard or model calls.
        from remote_codex_composer import _SUBMIT, _EDITOR_COMMON, _write_editor
        harness = r"""
$ErrorActionPreference = 'Stop'
function readLineJson { [Console]::ReadLine() | ConvertFrom-Json }
$req = readLineJson
$edit = [pscustomobject]@{Current=@{IsReadOnly=$false;Value=$req.text}}
if ($req.notify) { $ownerHandle = 1 }
$edit | Add-Member ScriptMethod SetValue { param($s) $this.Current.Value = $s }
$edit | Add-Member ScriptMethod GetCurrentPattern { param($type) return $this }
$edit | Add-Member ScriptMethod Invoke {
    if ($req.notify -and $this.Current.Value -cne $script:notified) { throw 'stale editor' }
    $script:sent += @($this.Current.Value)
    $this.Current.Value = $req.after
}
$sent=@()
function report {
    $snapshot = @{sent=$script:sent; final=$edit.Current.Value} | ConvertTo-Json -Compress
    [Console]::WriteLine([Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($snapshot)))
}
function finish($result) { [Console]::WriteLine($result); report; exit }
function currentEditor { return $edit }
function valueOf($e) { return $e }
function dotPlaceholder($e,$s) { return $false }
function buttons($e) { if ($req.attachment) { @{Current=@{Name='Remove file'}} } }
function primary($e) {
    if ($e.Current.Value -or $req.stale) {
        $e.Current.IsEnabled=$true
        $e.Current.Name=if ($req.op -eq 'steer') {'Steer'} else {'Send'}
        return $e
    }
}
""" + _EDITOR_COMMON[_EDITOR_COMMON.index("function normalized"): _EDITOR_COMMON.index("function emptyEditor")]
        # Simulate Chromium observing the character edit; never send any Windows input.
        notify = "function notifyEditor($text) {"
        transaction = _SUBMIT.replace(notify, notify + "\n$script:notified = $text\nreturn\n")
        script = harness + transaction.replace("[Windows.Automation.Automation]::Compare", "[object]::ReferenceEquals"
            ).replace("[Windows.Automation.InvokePattern]::Pattern", "'invoke'") + "\nreport"
        shell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        command = base64.b64encode(script.encode("utf-16le")).decode()
        original = "  \u7535\u8111\u8349\u7a3f\r\nline two  "
        phone = "phone\n\u8ffd\u95ee"
        for op, thread, flags, status in (
                ("send", "thread", {}, "invoked"), ("steer", "thread", {}, "invoked"),
                ("send", "@dot", {}, "invoked"), ("send", "thread", dict(after="new typing"), "invoked"),
                ("send", "@dot", dict(mode="merge"), "invoked"),
                ("steer", "thread", dict(mode="merge"), "invoked"),
                ("send", "thread", dict(mode="separate"), "invoked"),
                ("send", "@dot", dict(mode="separate"), "invoked"),
                ("send", "@dot", dict(stale=True, notify=True), "invoked"),
                ("send", "thread", dict(stale=True, notify=True), "invoked"),
                ("send", "thread", dict(attachment=True), "native_draft"),
                ("send", "thread", dict(stale=True), "native_draft")):
            with self.subTest(op=op, thread=thread, flags=flags), subprocess.Popen(
                    [str(shell), "-NoProfile", "-NonInteractive", "-EncodedCommand", command],
                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    creationflags=subprocess.CREATE_NO_WINDOW) as process:
                timer = threading.Timer(20, process.kill)
                timer.start()
                try:
                    def exchange(line):
                        process.stdin.write(line.encode("ascii") + b"\n")
                        process.stdin.flush()
                        return process.stdout.readline().decode("ascii").strip()
                    cache = {}
                    state = exchange(json.dumps(dict(op=op, thread=thread, text=original, **flags)))
                    mode = flags.get("mode")
                    result = _write_editor(state, exchange, lambda: None, phone, lambda: None,
                                           (cache, thread, lambda: True, DraftPlan(mode) if mode else None))
                    snapshot = process.stdout.readline()
                    process.wait(timeout=5)
                    self.assertEqual(process.returncode, 0, process.stderr.read())
                    self.assertEqual(result, status)
                    observation = json.loads(base64.b64decode(snapshot))
                    actual = {"merge": original + "\n\n" + phone, "separate": original}.get(mode, phone)
                    self.assertEqual(observation["sent"], [actual] if status == "invoked" else [])
                    self.assertEqual(observation["final"], flags.get("after", None if mode else original))
                    if flags.get("after"):
                        self.assertEqual(base64.b64decode(cache[thread][-1]).decode(), original)
                    else:
                        self.assertFalse(cache)
                finally:
                    timer.cancel()
                    if process.poll() is None:
                        process.kill()


class RemoteTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        folder = Path(tmp.name).resolve()
        self.fake = ProjectFixture(folder)
        self.fake.env = {"USERPROFILE": str(folder), "CODEX_HOME": str(folder / ".codex")}
        self.thread = self.fake.thread
        self.fake.local_access = True
        self.archive = dict(self.thread, id=str(uuid.uuid4()), archived=True)
        self.other = dict(self.thread, id=str(uuid.uuid4()))
        self.client = RemoteCodex()
        self.client.reader.open = lambda: nullcontext(self.fake)
        self.events = []
        self.sid = uuid.uuid4().hex
        self.request = self.fake._request
        self.fake._request = self.rpc
        registry = VoiceProjects(folder / "synthetic.sqlite", server=lambda **kw: nullcontext(self.fake))
        mock = patch("remote_codex.projects", return_value=registry)
        mock.start()
        self.addCleanup(mock.stop)
        self.catalog = self.call("list", catalog="")

    def rpc(self, method, args, timeout):
        if method in ("project/list", "threadSection/list"):
            return {"data": []}
        if method == "thread/list":
            self.assertEqual(args.get("modelProviders"), [])
            if args["archived"]:
                return {"data": [self.archive]}
            if not args.get("cursor"):
                return {"data": [self.thread, dict(self.other, ephemeral=True)], "nextCursor": "next"}
            return {"data": [self.other]}
        if method == "thread/read" and args["threadId"] == self.archive["id"]:
            return {"thread": self.archive}
        if method == "thread/turns/list":
            self.assertIn(args["itemsView"], ("full", "notLoaded"))
            return {"data": self.thread["turns"][::-1][:args["limit"]], "nextCursor": "earlier"}
        return self.request(method, args, timeout)

    def emit(self, op, **fields):
        self.events.append((op, fields))

    def call(self, op, *, owner="grant", active=lambda: True, **kw):
        request = dict(op=op, session_id=self.sid, request_id=uuid.uuid4().hex,
                       thread=self.thread["id"], catalog=getattr(self, "catalog", ""))
        request.update(kw)
        self.client.handle("phone", owner, request, self.emit, active)
        return request["request_id"]

    def test_quota_uses_matching_reader_and_never_submits_a_prompt(self):
        before = list(self.fake.log)
        with patch("remote_codex.read_snapshot", return_value={"state": "empty"}) as read:
            for op, thread, reader in (("send", self.thread["id"], self.client.reader),
                                       ("dot_send", "@dot", self.client.reader),
                                       ("create", "", self.client.private_reader)):
                self.call(op, thread=thread, quota_v1=True, text="/usage")
                read.assert_called_with(reader)
                self.assertEqual(("limits", {"snapshot": {"state": "empty"}}), self.events[-1])
            for thread in ("unknown", self.archive["id"]):
                with self.assertRaises(ProjectStop):
                    self.call("send", thread=thread, quota_v1=True, text="/usage")
            self.assertEqual(read.call_count, 3)
        self.assertEqual(before, self.fake.log)

    def test_notification_can_locate_off_page_thread_but_not_archives(self):
        rows = [dict(self.thread, id=str(uuid.uuid4()), updatedAt=1000+i) for i in range(100)]
        def rpc(method, args, timeout):
            if method == "thread/list":
                return {"data": [self.archive] if args["archived"] else rows}
            return self.rpc(method, args, timeout)
        self.fake._request = rpc
        self.client.index.reader.open = lambda: nullcontext(self.fake)
        self.client.index.refresh(lambda: True)
        self.wait_index()
        target = rows[0]["id"]
        self.call("list", catalog="", sidebar_version=3, view="active", focus_thread=target)
        page = self.events[-1][1]
        self.assertNotIn(target, [r["thread"] for r in page["entries"]])
        self.assertEqual(target, page["focus_entry"]["thread"])
        self.call("list", catalog="", sidebar_version=3, view="active", focus_thread=self.archive["id"])
        self.assertNotIn("focus_entry", self.events[-1][1])
        self.assertNotIn("thread/resume", self.fake.log)

    def test_list_does_not_resume_or_expose_previews(self):
        rows = self.events[-1][1]["entries"]
        self.assertEqual(len(rows), 3)
        self.assertEqual(sum(r["archived"] for r in rows), 1)
        self.assertEqual(len({r["thread"] for r in rows}), 3)
        self.assertNotIn("preview", str(rows))
        self.assertNotIn("old private content", str(rows))
        self.assertNotIn("thread/resume", self.fake.log)

    def wait_index(self):
        index = self.client.index
        with index.condition:
            self.assertTrue(index.condition.wait_for(lambda: not index.building, timeout=12))
        self.assertTrue(index.ready())

    def test_preview_does_not_wait_for_index_or_share_capabilities(self):
        entered = threading.Event()
        release = threading.Event()
        scans = []

        def fetch(method, args, timeout):
            if method == "thread/list" and args.get("sortKey") == "recency_at":
                return dict(data=[self.thread])
            if method == "thread/list" and not args.get("archived") and not args.get("cursor"):
                scans.append(1)
                entered.set()
                release.wait(10)
            return self.rpc(method, args, timeout)

        self.fake._request = fetch
        self.client.index.reader.open = lambda: nullcontext(self.fake)
        try:
            self.catalog = self.call("list", catalog="", sidebar_version=3, view="active")
            event = self.events[-1][1]
            self.assertTrue(event["indexing"])
            self.assertEqual([self.thread["id"]], [e["thread"] for e in event["entries"]])
            self.assertTrue(entered.wait(2))
            self.call("history")
            self.assertEqual(self.events[-1][0], "history")
            self.call("list", catalog="", sidebar_version=3, view="active", owner="another")
            first = self.client.catalogs[("phone", "grant", self.sid)][3]
            second = self.client.catalogs[("phone", "another", self.sid)][3]
            self.assertIsNot(first.images, second.images)
            self.assertIsNot(first.labels, second.labels)
            self.assertEqual(len(scans), 1)
            with self.assertRaises(ProjectStop):
                self.call("list", sidebar_version=3, owner="another", view="active")
            with self.assertRaises(ProjectStop):
                self.call("list", sidebar_version=3, catalog="", active=lambda: False)
        finally:
            release.set()
            self.wait_index()
        self.call("states", threads=[], known={})
        self.assertTrue(self.events[-1][1]["index_ready"])
        self.call("list", sidebar_version=3, view="active")
        self.assertFalse(self.events[-1][1]["indexing"])
        self.assertEqual(self.events[-1][1]["total"], 2)
        self.call("list", sidebar_version=3, view="archived")
        self.assertEqual(self.events[-1][1]["total"], 1)
        self.assertEqual(len(scans), 1)

    def test_incremental_index_stops_at_watermark_and_keeps_pages_stable(self):
        rows = [dict(self.thread, name=f"Chat {i}", id=str(uuid.uuid4()), updatedAt=20000-i)
                for i in range(10258)]
        sizes = []

        def fetch(method, args, timeout):
            if method != "thread/list":
                return self.rpc(method, args, timeout)
            if args["archived"]:
                return dict(data=[])
            start = int(args.get("cursor", 0))
            end = start + args["limit"]
            sizes.append(args["limit"])
            return dict(data=rows[start:end], nextCursor=str(end) if end < len(rows) else None)

        self.fake._request = fetch
        index = self.client.index
        index.reader.open = lambda: nullcontext(self.fake)
        index.refresh(lambda: True)
        self.wait_index()
        self.catalog = self.call("list", catalog="", sidebar_version=3, view="active")
        first = self.events[-1][1]
        self.assertEqual(first["total"], len(rows))
        self.assertEqual(first["prefetch"], 30)
        self.assertGreaterEqual(len(first["entries"]), 30)
        self.assertNotIn("DO NOT RETURN", str(first))
        sizes.clear()
        rows[0] = dict(rows[0], name="Changed", updatedAt=20001)
        rows.insert(0, dict(self.thread, id=str(uuid.uuid4()), name="New", updatedAt=20001))
        index.next_refresh = 0
        index.refresh(lambda: True)
        self.wait_index()
        self.assertEqual(sizes, [32])
        offset = len(first["entries"])
        self.call("list", sidebar_version=3, view="active", offset=offset)
        self.assertEqual(self.events[-1][1]["entries"][0]["title"], f"Chat {offset}")
        self.call("list", sidebar_version=3, view="active")
        self.assertEqual(self.events[-1][1]["total"], len(rows))
        self.assertEqual({e["title"] for e in self.events[-1][1]["entries"][:2]}, {"New", "Changed"})
        self.call("list", sidebar_version=3, view="active", query="Chat 10257")
        self.assertEqual(self.events[-1][1]["total"], 1)
        self.assertEqual(sizes, [32])

    def test_only_echoed_revisions_suppress_updates_and_missing_packets_recover(self):
        sidebar = self.client.catalogs[("phone", "grant", self.sid)][3]
        request = dict(known={}, details=True, recent=True)
        head = [dict(thread="one", title="First"), dict(thread="two", title="Second")]
        state = dict(thread="one", title="First", state="running")
        first = state_delta(sidebar, request, [state.copy()], head)
        self.assertEqual(len(first["recent"]), 2)
        request.update(recent_rev=first["recent_rev"], known={"one": first["states"][0]["state_rev"]})
        same = state_delta(sidebar, request, [state.copy()], head)
        self.assertFalse(same["states"] or same["recent"])
        head[0]["title"] = "Rename"
        state.update(state="input", title="Rename")
        change = state_delta(sidebar, request, [state.copy()], head)
        self.assertEqual(change["recent"], [head[0]])
        self.assertEqual(change["states"][0]["state"], "input")
        retry = state_delta(sidebar, request, [state.copy()], head)
        self.assertIn(head[0], retry["recent"])
        self.assertEqual(change["states"], retry["states"])
        quick = state_delta(sidebar, dict(known={"one": "input"}), [dict(thread="one", state="input")], [])
        self.assertEqual(quick, dict(states=[]))

    def test_unnamed_recent_uses_native_short_title_and_recency_not_ids(self):
        self.thread.update(name=None, preview="## Review:\n- tests " + "a" * 130 + "private tail",
                           recencyAt=800, updatedAt=900)
        self.other.update(name="Explicit", preview="secret", recencyAt=700, updatedAt=1000)
        self.call("list", catalog="", view="active")
        entries = self.events[-1][1]["entries"]
        self.assertEqual([e["title"] for e in entries], ["Review: tests " + "a" * 65 + "\u2026", "Explicit"])
        self.assertNotIn("private tail", str(entries))
        self.assertEqual(display_title(dict(name=None, preview="")), "")
        self.assertEqual(entries[0]["updated_at"], 800)
        self.call("list", catalog=self.events[-1][1]["catalog"], query="review: tests")
        self.assertEqual(self.events[-1][1]["total"], 1)

    def test_native_open_turn_overrides_synthetic_interrupt_for_both_views(self):
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir()
        tid = self.thread["id"]
        turn = dict(id="current", status="interrupted", completedAt=None, items=[])
        self.thread.update(status={"type": "notLoaded"}, turns=[turn])
        with sqlite3.connect(home / "thread_history_1.sqlite") as con:
            con.execute("CREATE TABLE thread_turns(thread_id,turn_id,status,started_at,completed_at,rollout_ordinal)")
            con.execute("INSERT INTO thread_turns VALUES(?, 'old', 'completed', 1, 2, 0)", (tid,))
            con.execute("INSERT INTO thread_turns VALUES(?, 'current', 'inProgress', 3, NULL, 1)", (tid,))
        con.close()
        def fetch(method, args, timeout):
            if method == "thread/turns/list":
                return dict(data=[turn])
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        for writer, expected in [(True, "running"), (False, "unknown")]:
            with patch("remote_codex_native._has_writer", return_value=writer):
                self.call("states", threads=[tid], details=True)
                self.assertEqual(self.events[-1][1]["states"][0]["state"], expected)
                self.call("history")
                self.assertEqual(self.events[-1][1]["state"], expected)
                self.assertEqual(self.events[-1][1]["busy"], writer)
        self.assertNotIn("thread/resume", self.fake.log)
        self.assertEqual(thread_state(self.thread, turn, {"id": "old", "status": "inProgress"}), "unknown")
        self.assertEqual(thread_state(self.thread, dict(turn, completedAt=5)), "interrupted")
        self.assertEqual(thread_state(self.thread, turn, dict(turn, status="completed", completedAt=5)), "completed")

    def question_fixture(self):
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir()
        tid = self.thread["id"]
        current = dict(id="current", status="interrupted", completedAt=None, items=[])
        self.thread.update(status={"type": "notLoaded"}, turns=[current])
        con = sqlite3.connect(home / "thread_history_1.sqlite")
        self.addCleanup(con.close)
        con.execute("CREATE TABLE thread_turns(thread_id,turn_id,status,started_at,completed_at,rollout_ordinal)")
        con.execute("INSERT INTO thread_turns VALUES(?, 'current', 'inProgress', 3, NULL, 1)", (tid,))
        con.execute("CREATE TABLE thread_items(thread_id,turn_id,item_id,item_type,item_json,rollout_ordinal INTEGER PRIMARY KEY)")

        def add(item, kind, data, turn="current", thread=tid):
            con.execute("INSERT INTO thread_items VALUES(?,?,?,?,?,NULL)",
                        (thread, turn, item, kind, json.dumps(data)))
            con.commit()

        def answer(index, call="call_A"):
            data = [{"questionItemId": json.dumps(["request_user_input_async", call, index]), "answer": "private"}]
            text = "<send_user_message_question_reply>\n" + json.dumps(data) + "\n</send_user_message_question_reply>"
            add("reply", "userMessage", {"content": [{"text": text}]})

        def check(expected):
            self.call("states", threads=[tid], details=True)
            self.assertEqual(self.events[-1][1]["states"][0]["state"], expected)
            self.call("history")
            self.assertEqual(self.events[-1][1]["state"], expected)
            self.assertTrue(self.events[-1][1]["busy"])

        return add, answer, check

    @patch("remote_codex_native._has_writer", return_value=True)
    def test_plain_reply_then_new_codex_work_updates_list_and_history(self, _writer):
        add, _, check = self.question_fixture()
        question = {"delivery": "async", "questions": [{"title": "Which document?"}]}
        add("call_A", "agentMessage", question)
        add("earlier", "webSearch", {})
        check("input")
        add("reply", "userMessage", {"content": [{"type": "text", "text": "https://example.org/document"}]})
        add("unrelated", "commandExecution", {}, thread=self.other["id"])
        add("other-turn", "agentMessage", {"text": "Reading"}, turn="other")
        check("input")
        add("search", "webSearch", {})
        check("running")
        self.assertNotIn("example.org", str(self.events))
        self.thread["status"] = dict(type="active", activeFlags=["waitingOnUserInput"])
        check("input")
        self.thread["status"]["activeFlags"] = ["waitingOnApproval"]
        check("approval")
        self.thread["status"]["activeFlags"] = []
        check("running")
        add("call_B", "agentMessage", question)
        check("input")
        add("note", "userMessage", {"content": [{"type": "image"}, {"type": "text", "text": "Second copy"}]})
        add("response", "agentMessage", {"text": "Checking it now"})
        check("running")
        self.assertNotIn("thread/resume", self.fake.log)

    @patch("remote_codex_native._has_writer", return_value=True)
    def test_ambiguous_or_invalid_replies_do_not_dismiss_pending_questions(self, _writer):
        add, answer, check = self.question_fixture()
        add("call_A", "agentMessage", {"delivery": "async", "questions": [{"title": "A"}, {"title": "B"}]})
        add("reply", "userMessage", {"content": [{"type": "text", "text": "A"}]})
        add("tool", "mcpToolCall", {})
        check("input")
        answer(0)
        for text in (" \n\t ", "<send_user_message_question_reply>bad</send_user_message_question_reply>"):
            add("invalid", "userMessage", {"content": [{"type": "text", "text": text}]})
            add("tool", "commandExecution", {})
            check("input")
        answer(1)
        check("running")

    @patch("remote_codex_native._has_writer", return_value=True)
    def test_async_questions_are_scoped_to_current_turn_until_all_answered(self, _writer):
        add, answer, check = self.question_fixture()
        tid = self.thread["id"]
        current = self.thread["turns"][0]
        question = {"delivery": "async", "questions": [{"title": "one"}, {"title": "two"}]}
        add("old", "agentMessage", question, turn="old")
        add("other", "agentMessage", question, thread=self.other["id"])
        add("note", "agentMessage", {"text": "Ready?", "delivery": "async"})
        check("running")
        add("call_A", "agentMessage", question)
        check("input")
        answer(0)
        answer(0)
        answer(1, "wrong")
        add("invalid", "userMessage", {"content": [{"text": "<send_user_message_question_reply>?</send_user_message_question_reply>"}]})
        check("input")
        native = native_turns(self.fake, [tid])[tid]
        self.assertNotIn("private", str(native))
        self.assertEqual(thread_state(self.thread, dict(current, id="unrelated"), native), "unknown")
        current.update(status="inProgress")
        self.thread.update(status={"type": "active", "activeFlags": []})
        check("input")
        self.thread["status"]["activeFlags"] = ["waitingOnApproval"]
        check("approval")
        self.thread["status"]["activeFlags"] = []
        answer(1)
        check("running")
        self.assertNotIn("thread/resume", self.fake.log)

    def test_missing_native_projection_does_not_create_a_database(self):
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir()
        self.assertEqual(native_turns(self.fake, [self.thread["id"]]), {})
        self.assertFalse(list(home.iterdir()))
        self.assertEqual(thread_state({"status": {"type": "notLoaded"}}, {"status": "interrupted"}), "unknown")

    def test_dot_badge_is_scoped_and_never_activates_dot(self):
        with patch("remote_codex_dot._read_messages") as messages, patch("remote_codex_dot._read_badge", return_value=3) as badge:
            for invalid in [dict(owner="other"), dict(catalog="old"), dict(active=lambda: False)]:
                with self.assertRaises(ProjectStop):
                    self.call("dot_status", thread="", **invalid)
            badge.assert_not_called()
            self.call("dot_status", thread="")
            self.assertEqual(self.events[-1], ("dot_status", {"unread": 3}))
            self.call("dot_status", thread="")
            badge.assert_called_once()
            messages.assert_not_called()

    def test_poll_adds_native_new_chat_to_same_catalog_once(self):
        new = dict(self.other, id=str(uuid.uuid4()), name=None, preview="New discussion", recencyAt=123)
        def fetch(method, args, timeout):
            if method == "thread/list" and args.get("sortKey") == "recency_at":
                return dict(data=[new, dict(self.other, ephemeral=True)],
                            readStates={new["id"]: dict(firstUnread=dict(turnId="one"))})
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        for _ in range(2):
            self.call("states", threads=[], recent=True)
            entries = self.events[-1][1]["recent"]
            self.assertEqual([e["thread"] for e in entries], [new["id"]])
            self.assertTrue(entries[0]["unread"])
            self.assertEqual(entries[0]["title"], "New discussion")
        self.call("list", view="active")
        self.assertEqual(self.events[-1][1]["total"], 3)
        self.assertNotIn("thread/start", self.fake.log)

    def test_sections_manual_pins_and_project_order(self):
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir()
        (home / ".codex-global-state.json").write_text(json.dumps({
            "thread-project-assignments": {self.thread["id"]: dict(projectKind="local", projectId="old")},
            "app-server-project-id-by-legacy-project-id-by-host": {"local:" + str(home): {"old": "second"}},
            "projectless-thread-ids": [self.other["id"]],
        }), encoding="utf-8")
        def fetch(method, args, timeout):
            if method == "project/list":
                self.assertEqual(args["sortKey"], "position")
                return dict(data=[dict(id="first", name="Z", roots=[dict(path=self.thread["cwd"])]),
                                  dict(id="second", name="A", roots=[])])
            if method == "threadSection/list":
                return dict(data=[dict(id="pins", name="Pinned")])
            if args.get("sectionId") == "pins":
                self.assertEqual((args["sortKey"], args["sortDirection"]), ("section_position", "asc"))
                return dict(data=[self.other, self.thread])
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        self.call("list", catalog="", view="active")
        data = self.events[-1][1]
        self.assertEqual([p["name"] for p in data["projects"]], ["Z", "A"])
        self.assertEqual([(c["pin"], c["folder"]) for c in data["entries"]], [(0, ""), (1, "A")])
        self.assertNotIn(self.thread["cwd"], str(data))

    def test_unknown_directories_are_recent_and_archive_is_separate(self):
        self.call("list", view="active")
        rows = self.events[-1][1]["entries"]
        self.assertEqual(len(rows), 2)
        self.assertTrue(all(not c["project_ref"] and not c["folder"] for c in rows))
        self.call("list", view="archived")
        self.assertEqual([r["thread"] for r in self.events[-1][1]["entries"]], [self.archive["id"]])

    def test_query_reaches_beyond_first_page_without_pushing_the_whole_catalog(self):
        rows = self.client.catalogs[("phone", "grant", self.sid)][1]
        for index in range(10100):
            rows.append(Conversation.from_row(dict(self.thread, id=str(uuid.uuid4()), name=f"Chat {index}"), False))
        self.call("list", view="active")
        data = self.events[-1][1]
        self.assertLessEqual(len(data["entries"]), 64)
        self.assertEqual(data["total"], 10102)
        self.call("list", view="active", query="chat 10099")
        self.assertEqual([i["title"] for i in self.events[-1][1]["entries"]], ["Chat 10099"])

    def dot_editor(self, window, messages):
        self.client.composer = NativeComposer(window)
        location = patch("remote_codex_dot.dot_location", return_value="/dots/owner~thread")
        history = patch("remote_codex_dot._read_messages", side_effect=lambda *args: list(messages))
        self.addCleanup(location.stop)
        self.addCleanup(history.stop)
        route = location.start()
        history.start()
        self.call("dot_history", thread="@dot")
        return route, self.events[-1][1]["dot_target"]

    def test_dot_modes_verify_each_row_and_deduplicate_the_whole_request(self):
        messages, visible = [], ["pc"]
        window = simulate_editor(visible, lambda op, text: messages.append(("user", text)))
        _, target = self.dot_editor(window, messages)
        def submit(mode):
            req = dict(thread="@dot", text="phone", dot_target=target, draft_mode=mode)
            request_id = self.call("dot_send", **req)
            self.assertEqual(self.events[-1][0], "dot_sent")
            with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
                self.call("dot_send", request_id=request_id, **req)
        submit("phone")
        self.assertEqual(visible, ["pc"])
        submit("merge")
        self.assertEqual(visible, [""])
        visible[0] = "phone"
        submit("separate")
        self.assertEqual([t for _, t in messages], ["phone", "pc\n\nphone", "phone", "phone"])
        self.assertFalse(self.client.composer.drafts)

    def test_dot_missing_first_receipt_is_not_permission_to_send_phone(self):
        sent = []
        _, target = self.dot_editor(simulate_editor(["pc"], lambda op, text: sent.append(text)), [])
        with patch("remote_codex_dot.time.sleep"), self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("dot_send", thread="@dot", text="phone", dot_target=target, draft_mode="separate")
        self.assertEqual(sent, ["pc"])

    def test_dot_second_refusal_reports_only_phone_unsent(self):
        messages = []
        editor = simulate_editor(["pc"], lambda op, text: messages.append(("user", text)))
        def window(*args, **kwargs):
            return "native_button" if messages else editor(*args, **kwargs)
        _, target = self.dot_editor(window, messages)
        with self.assertRaisesRegex(ProjectStop, "native_draft_partial"):
            self.call("dot_send", thread="@dot", text="phone", dot_target=target, draft_mode="separate")
        self.assertEqual(messages, [("user", "pc")])

    def test_dot_ambiguous_second_click_does_not_restore_or_replay(self):
        sent, messages = [], []
        def submit(op, text):
            sent.append(text)
            if len(sent) == 1:
                messages.append(("user", text))
        _, target = self.dot_editor(simulate_editor(["pc"], submit), messages)
        request = dict(thread="@dot", text="phone", dot_target=target, draft_mode="separate",
                       request_id=uuid.uuid4().hex)
        with patch("remote_codex_dot.time.sleep"), self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("dot_send", **request)
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            self.call("dot_send", **request)
        self.assertEqual(sent, ["pc", "phone"])

    def test_dot_send_only_acknowledges_a_new_native_user_row_and_never_replays(self):
        messages = [("user", "repeat"), ("assistant", "ok")]
        submits = []
        def window(op, target, title, *, goal, validate, checkpoint, draft):
            validate()
            checkpoint()
            submits.append((op, target, goal))
            messages.append(("user", goal))
            return "invoked"

        _, target = self.dot_editor(window, messages)
        request = dict(thread="@dot", text="repeat", dot_target=target, request_id=uuid.uuid4().hex)
        self.call("dot_send", **request)
        self.assertEqual([e[0] for e in self.events[-2:]], ["received", "dot_sent"])
        saved = self.events[-1][1]
        self.assertEqual(saved["dot_target"], target)
        self.assertEqual([item["text"] for item in saved["items"]], ["repeat", "ok", "repeat"])
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            self.call("dot_send", **request)
        self.assertEqual(submits, [("send", "@dot", "repeat")])
        self.assertNotIn("thread/start", self.fake.log)
        self.assertNotIn("turn/start", self.fake.log)

    def test_dot_can_send_again_before_assistant_answers(self):
        messages = []
        def window(op, target, title, *, goal, validate, checkpoint, draft):
            validate()
            checkpoint()
            messages.append(("user", goal))
            return "invoked"
        _, target = self.dot_editor(window, messages)
        for text in ("first", "also", "also"):
            self.call("dot_send", thread="@dot", text=text, dot_target=target)
            self.assertEqual(self.events[-1][0], "dot_sent")
        self.assertEqual(messages, [("user", "first"), ("user", "also"), ("user", "also")])

    def test_dot_rechecks_destination_grant_and_draft_before_invoke(self):
        calls = []
        def window(op, *args, **kw):
            calls.append(op)
            return "native_draft"
        route, target = self.dot_editor(window, [])
        request = dict(thread="@dot", text="check", dot_target=target)
        for field in (dict(thread=self.thread["id"]), dict(dot_target=""), dict(activate=True),
                      dict(text=" "), dict(branch_ref="x"), dict(text="x" * 16001)):
            with self.assertRaisesRegex(ProjectStop, "project_invalid"):
                self.call("dot_send", **{**request, **field})
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            self.call("dot_send", owner="another", **request)
        with self.assertRaisesRegex(ProjectStop, "project_access_revoked"):
            self.call("dot_send", active=lambda: False, **request)
        route.return_value = "/dots/owner~other"
        with self.assertRaisesRegex(ProjectStop, "dot_closed"):
            self.call("dot_send", **request)
        self.assertFalse(calls)
        route.return_value = "/dots/owner~thread"
        with self.assertRaisesRegex(ProjectStop, "native_draft"):
            self.call("dot_send", **request)
        self.assertEqual(calls, ["send"])

    def test_dot_manual_refresh_can_reopen_only_the_original_target(self):
        route, target = self.dot_editor(lambda *a: self.fail("no send"), [])
        with patch("remote_codex_dot._read_messages", return_value=[]) as read:
            route.return_value = None
            with self.assertRaisesRegex(ProjectStop, "dot_closed"):
                self.call("dot_history", thread="@dot", dot_target=target)
            read.assert_not_called()
            route.side_effect = [None, "/dots/owner~thread", None, "/dots/owner~other"]
            self.call("dot_history", thread="@dot", dot_target=target, activate=True)
            self.assertEqual(self.events[-1][1]["dot_target"], target)
            self.assertTrue(read.call_args.args[0])
            with self.assertRaisesRegex(ProjectStop, "dot_closed"):
                self.call("dot_history", thread="@dot", dot_target=target, activate=True)

    def test_dot_manual_pull_reads_thirty_rows_and_keeps_duplicate_text_in_order(self):
        _, target = self.dot_editor(lambda *a: self.fail("read only"), [])
        def row(i):
            return dict(id=f"{i:032x}", parts=[dict(role="assistant", text="same" * 460)])
        recent = dict(rows=[row(30), row(31)], more=True)
        earlier = dict(rows=[row(i) for i in range(30)], more=False)
        args = dict(thread="@dot", dot_target=target, page_size=30)
        with patch("remote_codex_dot._read_view", side_effect=[recent, earlier, recent]) as read:
            self.call("dot_history", **args)
            head = self.events[-1][1]
            self.assertEqual(head["before"], "row:" + row(30)["id"])
            offset = len(self.events)
            self.call("dot_history", **args, pull=True, before=head["before"], revision=head["revision"])
            packets = [e for op, e in self.events[offset:] if op == "dot_history"]
            self.assertGreater(len(packets), 1)
            self.assertEqual([e["part"] for e in packets], list(range(len(packets))))
            self.assertTrue(all(not e["before"] and len(json.dumps(e)) < 19000 for e in packets))
            self.assertEqual([x["key"] for e in packets for x in e["items"]],
                             [row(i)["id"] + ":0" for i in range(30)])
            self.call("dot_history", **args, revision=head["revision"])
            self.assertTrue(self.events[-1][1]["unchanged"])
            self.assertTrue(all(not c.args[1] for c in read.call_args_list))

    def test_dot_virtual_scroll_requires_a_valid_explicit_pull(self):
        _, target = self.dot_editor(lambda *a: self.fail("read only"), [])
        args = dict(thread="@dot", dot_target=target, pull=True, page_size=30,
                    before="row:" + "d" * 32, revision="0" * 64)
        with patch("remote_codex_dot._run") as run:
            for override in [dict(pull=False), dict(before="row:invalid"), dict(activate=True),
                             dict(revision="bad"), dict(dot_target=""), dict(page_size=999),
                             dict(dot_target="e" * 64)]:
                with self.assertRaises(ProjectStop):
                    self.call("dot_history", **{**args, **override})
            run.assert_not_called()

    def test_dot_reopen_rechecks_original_before_sending(self):
        route, target = self.dot_editor(lambda *a, **kw: self.fail("wrong view"), [])
        route.side_effect = [None, "/dots/owner~other"]
        with patch("remote_codex_dot._run", return_value=b"opened") as launch, \
                patch("remote_codex_dot.time.sleep"), self.assertRaisesRegex(ProjectStop, "dot_closed"):
            self.call("dot_send", thread="@dot", text="stay here", dot_target=target, reopen=True)
        launch.assert_called_once()

    @patch("remote_codex_dot.time.sleep")
    @patch("remote_codex_dot._run")
    def test_dot_send_waits_for_restored_panel_without_activating_or_sending_twice(self, run, sleep):
        from remote_codex_dot import _OPEN_DOT, _target
        calls = []
        def window(op, *args, checkpoint, **kw):
            checkpoint()
            calls.append(op)
            return "invoked"
        self.client.composer = NativeComposer(window)
        location = "/dots/owner~thread"
        run.side_effect = [b"opened", b"closed", b"loading", b"[]", b'[{"role":"user","text":"once"}]']
        with patch("remote_codex_dot.dot_location", side_effect=[None] + [location] * 12):
            self.call("dot_send", thread="@dot", dot_target=_target(location, ("phone", "grant")),
                      text="once", reopen=True)
        self.assertEqual(calls, ["send"])
        self.assertEqual(self.events[-1][0], "dot_sent")
        self.assertEqual(sum(c.args[0] == _OPEN_DOT for c in run.call_args_list), 1)

    def test_dot_missing_receipt_is_uncertain_and_cannot_reclick(self):
        actions = []
        def window(op, *args, **kw):
            kw["checkpoint"]()
            actions.append(op)
            return "invoked"
        _, target = self.dot_editor(window, [("user", "same")])
        data = dict(thread="@dot", text="same", dot_target=target, request_id=uuid.uuid4().hex)
        with patch("remote_codex_dot.time.sleep"), self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("dot_send", **data)
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            self.call("dot_send", **data)
        self.assertEqual(actions, ["send"])
        self.assertNotIn("dot_sent", [e[0] for e in self.events])

    def test_dot_can_refresh_hint_on_unchanged_history_without_using_a_project_editor(self):
        value = "Continue the notes"
        def window(op, target, title, **kw):
            self.assertEqual((op, target), ("hint", "@dot"))
            return "hint:" + base64.b64encode(value.encode()).decode()
        route, target = self.dot_editor(window, [("assistant", "ok")])
        rev = self.events[-1][1]["revision"]
        composer = self.client.composer
        owner = ("phone", "grant")
        key = owner, route.return_value
        def query(want):
            self.call("dot_history", thread="@dot", revision=rev, dot_target=target, prompt_hint=want)
            return self.events[-1][1]
        with patch("remote_codex_composer._route", return_value=route.return_value):
            composer.visible[owner] = (key[1], rev)
            composer._probe(key, "Dot", rev, {}, lambda: True)
            self.assertTrue(query(True)["unchanged"])
            self.assertEqual(query(True)["prompt_hint"], value)
            value = "Send a message..."
            composer._probe(key, "Dot", rev, {}, lambda: True)
            self.assertEqual(query(True)["prompt_hint"], "")
            self.assertEqual(query(False)["prompt_hint"], "")
            self.assertIsNone(composer.visible[owner])

    def test_dot_requires_its_own_paired_catalog_and_never_opens_a_browser(self):
        self.assertTrue(self.events[-1][1]["dot_history"])
        with patch("webbrowser.open") as opened, patch("remote_codex_dot._read_messages") as read:
            with self.assertRaises(ProjectStop):
                self.call("dot", thread="")
            for invalid in [dict(owner="other"), dict(catalog="old"), dict(active=lambda: False),
                            dict(branch_ref="branch"), dict(before="invalid")]:
                with self.assertRaises(ProjectStop):
                    self.call("dot_history", thread="@dot", **invalid)
            with self.assertRaises(ProjectStop):
                self.call("dot_history")
            read.assert_not_called()
            opened.assert_not_called()

    def test_dot_page_fits_windows_command_line(self):
        from remote_codex_dot import _VIEW, _PAGE
        command = _VIEW + "\n$anchor='" + "f" * 32 + "'\n" + _PAGE
        self.assertLess(len(base64.b64encode(command.encode("utf-16le"))), 32000)

    def read_controls(self, fixture):
        from remote_codex_dot import _CONTENT, _run
        # Exercise the same traversal as both Dot readers without opening a desktop window.
        data = _run(r"""
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$type = [Windows.Automation.ControlType]
$lists = $type::List
$all = 0
function control($kind) { $kind }
function node($kind, $label, $children=@(), $url='', $class='') {
    $n = [pscustomobject]@{Current=[pscustomobject]@{Name=$label; ClassName=$class; ControlType=$kind};
        Children=$children; Url=$url}
    $n | Add-Member ScriptMethod FindAll {
        param($scope, $filter)
        return ,@($this.Children | Where-Object { !$filter -or $_.Current.ControlType -eq $filter })
    }
    $n | Add-Member ScriptMethod GetCurrentPropertyValue { $this.Url }
    return $n
}
""" + _CONTENT + r"""
$lines = [Collections.ArrayList]::new()
$out = [Collections.ArrayList]::new()
$role = 'assistant'
""" + fixture)
        self.assertIsNotNone(data)
        return json.loads(data)

    @unittest.skipUnless(os.name == "nt", "Windows accessibility adapter")
    def test_dot_tables_wrapped_text_images_and_controls(self):
        result = self.read_controls(r"""
$link = node $type::Hyperlink 'Site' @() 'https://example.org/'
$header = node $type::Header '' @((node $type::HeaderItem 'Column'))
$row = node $type::DataItem '' @((node $type::DataItem 'More: Site' @($link)))
$table = node $type::Table '' @($header, $row)
$code = node $type::Custom '' @((node $type::Text 'x = 1'))
readContent (node $type::Group '' @($code, $table, (node $type::Text 'After')))
$complete = !$coverage.partial
readContent (node $type::Group '' @((node $type::Image 'Chart'), (node $type::Edit 'draft')))
addText
ConvertTo-Json -InputObject @{complete=$complete; partial=$coverage.partial; parts=@($out)} -Depth 8 -Compress
""")
        self.assertTrue(result["complete"])
        self.assertTrue(result["partial"])
        self.assertEqual(result["parts"], [
            dict(role="assistant", text="x = 1"),
            dict(role="dotTable", cells=[["Column"], ["More: [Site](https://example.org/)"]]),
            dict(role="assistant", text="After\nChart"),
        ])

    @unittest.skipUnless(os.name == "nt", "Windows accessibility adapter")
    def test_dot_list_item_names_keep_bullets_and_inline_links_once(self):
        lines = self.read_controls(r"""
$first = node $type::Hyperlink 'Site' @() 'https://example.org/one'
$second = node $type::Hyperlink 'Site' @() 'https://example.org/two(v2)'
$sub = node $type::List '' @((node $type::ListItem 'Nested'))
$list = node $type::List '' @(
    (node $type::ListItem 'First detail'),
    (node $type::ListItem 'First detail' @((node $type::Text 'First detail'))),
    (node $type::ListItem 'See Site and Site.' @($first, $second, $sub)),
    (node $type::ListItem '' @((node $type::Text 'Fallback'))),
    (node $type::ListItem 'Secret' @() '' 'sr-only')
)
readContent (node $type::Group '' @((node $type::Text 'Heading'), $list, (node $type::Text 'After')))
ConvertTo-Json -InputObject @($lines) -Compress
""")
        self.assertEqual(lines, [
            "Heading", "\u2022 First detail", "\u2022 First detail",
            "\u2022 See [Site](https://example.org/one) and [Site](<https://example.org/two(v2)>).",
            "\u2022 Nested", "Fallback", "After",
        ])

    @patch("remote_codex_dot._read_view")
    def test_dot_missing_rows_are_not_reported_as_a_complete_head(self, read):
        from remote_codex_dot import _window_page
        row = dict(id="a" * 32, parts=[dict(role="assistant", text="text")])
        for raw in (dict(rows=[dict(row, parts=[])]), dict(rows=[], more=True),
                    dict(rows=[row], tailMissing=True), dict(rows=[row, row])):
            read.return_value = raw
            with self.assertRaisesRegex(ProjectStop, "dot_unavailable"):
                _window_page("", "old", False, lambda: True)
        read.return_value = dict(rows=[row], partial=True)
        partial = _window_page("", "", False, lambda: True)
        self.assertTrue(partial["dot_partial"])
        self.assertEqual(1, partial["dot_count"])
        read.return_value = dict(rows=[row])
        full = _window_page("", partial["revision"], False, lambda: True)
        self.assertFalse(full["dot_partial"])
        self.assertNotEqual(partial["revision"], full["revision"])
        self.assertEqual(full["items"], partial["items"])

    @patch("remote_codex_dot.time.sleep")
    @patch("remote_codex_dot._read_view")
    def test_dot_confirms_empty_refresh_but_never_reopens_or_replays(self, read, sleep):
        from remote_codex_dot import _window_page
        full = dict(rows=[dict(id="a" * 32, parts=[dict(role="assistant", text="text")])])
        empty = dict(rows=[])
        read.side_effect = [empty, full, empty, empty, empty, empty]
        page = _window_page("", "previous", True, lambda: True)
        self.assertEqual(page["items"][0]["text"], "text")
        self.assertFalse(read.call_args_list[1].args[1])
        cleared = _window_page("", page["revision"], False, lambda: True)
        self.assertEqual(cleared["items"], [])
        self.assertTrue(_window_page("", cleared["revision"], False, lambda: True)["unchanged"])
        self.assertEqual(read.call_count, 5)
        with self.assertRaisesRegex(ProjectStop, "project_access_revoked"):
            _window_page("", "previous", True, lambda: False)
        self.assertEqual(read.call_count, 6)

    def test_dot_long_list_keeps_references_with_their_rows_across_packets(self):
        from remote_codex_dot import _blocks, dot_packets
        line = "\u2022 Details [Site](https://example.org/details)"
        body = ("x" * 2380 + "\n" + line + "\n") * 10
        items = [dict(key=str(i), role=role, text=text)
                 for i, (role, text) in enumerate(_blocks("assistant", body))]
        packets = dot_packets(dict(dot_window=True, items=items))
        self.assertGreater(len(packets), 1)
        blocks = [item["text"] for packet in packets for item in packet["items"]]
        self.assertEqual("".join(blocks), body)
        self.assertEqual(sum(block.count(line) for block in blocks), 10)
        self.assertTrue(all(len(block) <= 2400 for block in blocks))

    @patch("remote_codex_dot._run")
    def test_dot_only_returns_messages_and_preserves_order_and_repeats(self, run):
        run.return_value = json.dumps([
            {"role": "user", "text": "Hi", "extra": "private"},
            {"role": "assistant", "text": "Hello\nworld"},
            {"role": "user", "text": "Hi"},
        ]).encode()
        self.call("dot_history", thread="@dot")
        op, page = self.events[-1]
        self.assertEqual(op, "dot_history")
        self.assertNotIn("private", str(page))
        self.assertEqual([row["text"] for row in page["items"]], ["Hi", "Hello\nworld", "Hi"])
        self.assertEqual(len({r["key"] for r in page["items"]}), 3)
        self.call("dot_history", thread="@dot", revision=page["revision"])
        self.assertEqual(self.events[-1], ("dot_history", {"unchanged": True}))
        run.return_value = b"[]"
        self.call("dot_history", thread="@dot", revision=page["revision"])
        self.assertEqual(self.events[-1][1]["items"], [])
        self.assertNotIn("thread/resume", self.fake.log)

    @patch("remote_codex_dot._run")
    def test_only_explicit_dot_entry_can_activate_once(self, run):
        from remote_codex_dot import _OPEN_DOT, _MESSAGES
        run.return_value = b"closed"
        with self.assertRaisesRegex(ProjectStop, "dot_closed"):
            self.call("dot_history", thread="@dot")
        run.assert_called_once_with(_MESSAGES)
        run.reset_mock()
        run.side_effect = [b"closed", b"opened", b"[]"]
        request = dict(op="dot_history", thread="@dot", catalog=self.catalog, activate=True,
                       request_id=uuid.uuid4().hex, session_id=self.sid, url="https://invalid.invalid")
        with patch("remote_codex_dot.time.sleep"):
            self.client.handle("phone", "grant", request, self.emit, lambda: True)
            with self.assertRaises(ProjectStop):
                self.client.handle("phone", "grant", request, self.emit, lambda: True)
        self.assertEqual([c.args[0] for c in run.call_args_list], [_MESSAGES, _OPEN_DOT, _MESSAGES])
        self.assertNotIn("invalid.invalid", _OPEN_DOT)
        self.assertNotIn("Start-Process", _MESSAGES)
        run.reset_mock()
        run.side_effect = [b"[]"]
        self.call("dot_history", thread="@dot", activate=True)
        run.assert_called_once_with(_MESSAGES)

    @patch("remote_codex_dot.time.sleep")
    @patch("remote_codex_dot._run")
    def test_dot_cold_start_waits_for_rows_after_one_native_open(self, run, sleep):
        from remote_codex_dot import _OPEN_DOT
        self.client.composer = NativeComposer(lambda *args: self.fail("no send"))
        run.side_effect = [b"closed", b"opened", b"closed", b"loading", b'{"rows":[]}']
        with patch("remote_codex_dot.dot_location", side_effect=[None, "/dots/owner~thread"]):
            self.call("dot_history", thread="@dot", activate=True, page_size=30)
        self.assertEqual(sum(c.args[0] == _OPEN_DOT for c in run.call_args_list), 1)
        self.assertEqual(sleep.call_count, 3)
        self.assertTrue(self.events[-1][1]["dot_target"])
        self.assertTrue(self.events[-1][1]["revision"])

    @patch("remote_codex_dot.time.sleep")
    @patch("remote_codex_dot._run")
    def test_dot_loading_never_reactivates_or_retries_forever(self, run, sleep):
        from remote_codex_dot import _OPEN_DOT
        run.return_value = b"loading"
        with self.assertRaisesRegex(ProjectStop, "dot_unavailable"):
            self.call("dot_history", thread="@dot", activate=True)
        self.assertNotIn(_OPEN_DOT, [c.args[0] for c in run.call_args_list])
        self.assertLessEqual(run.call_count, 6)
        run.reset_mock()
        with self.assertRaisesRegex(ProjectStop, "dot_unavailable"):
            self.call("dot_history", thread="@dot")
        self.assertEqual(run.call_count, 1)

    @patch("remote_codex_dot.time.sleep")
    def test_late_dot_route_reads_again_before_binding_and_rejects_a_switch(self, sleep):
        self.client.composer = NativeComposer(lambda *args: self.fail("no send"))
        location = "/dots/owner~thread"
        for end in (location, "/dots/owner~other", None):
            offset = len(self.events)
            with patch("remote_codex_dot.dot_location", side_effect=[None, None, None, location, end]), \
                    patch("remote_codex_dot._read_messages", side_effect=[
                        [("assistant", "unbound")], [("assistant", "bound")]]):
                if end == location:
                    self.call("dot_history", thread="@dot", activate=True)
                    self.assertTrue(self.events[-1][1]["dot_target"])
                    self.assertEqual([row["text"] for row in self.events[-1][1]["items"]], ["bound"])
                else:
                    with self.assertRaisesRegex(ProjectStop, "dot_closed"):
                        self.call("dot_history", thread="@dot", activate=True)
                    self.assertEqual(len(self.events), offset)

    @patch("remote_codex_dot._run")
    def test_dot_activation_requires_current_grant_after_check(self, run):
        run.return_value = b"closed"
        valid = iter([True, False])
        with self.assertRaisesRegex(ProjectStop, "project_access_revoked"):
            self.call("dot_history", thread="@dot", activate=True, active=lambda: next(valid))
        self.assertEqual(run.call_count, 1)

    @patch("remote_codex_dot._run")
    def test_native_tables_page_with_complete_rows_and_repeat_the_header(self, run):
        header = ["Title", "Details"]
        rows = [[str(n), '"\\' * 130] for n in range(40)]
        run.return_value = json.dumps([dict(role="dotTable", cells=[header, *rows])]).encode()
        before, received = "", []
        for _ in range(10):
            self.call("dot_history", thread="@dot", before=before)
            page = self.events[-1][1]
            self.assertLess(len(json.dumps(page).encode()), 18500)
            for entry in reversed(page["items"]):
                self.assertEqual(entry["role"], "dotTable")
                values = json.loads(entry["text"])
                self.assertEqual(values[0], header)
                received = values[1:] + received
            before = page["before"]
            if not before:
                break
        self.assertGreater(run.call_count, 1)
        self.assertEqual(received, rows)

    @patch("remote_codex_dot._run")
    def test_dot_closed_invalid_and_revoked_do_not_publish(self, run):
        initial = len(self.events)
        for data in (None, b"closed", b"invalid", b'{"role":"user"}', b'[{"role":"draft","text":"private"}]'):
            run.return_value = data
            with self.assertRaises(ProjectStop):
                self.call("dot_history", thread="@dot")
        allowed = [True]
        def revoke(_script):
            allowed[0] = False
            return b'[{"role":"assistant","text":"private"}]'
        run.side_effect = revoke
        with self.assertRaises(ProjectStop):
            self.call("dot_history", thread="@dot", active=lambda: allowed[0])
        self.assertEqual(initial, len(self.events))

    @patch("remote_codex_dot._read_messages")
    def test_dot_long_history_is_paged_without_clipping_or_mixing_snapshots(self, read):
        source = "\u5b57\U0001F680" * 11000
        read.return_value = [("assistant", source)]
        self.call("dot_history", thread="@dot")
        first = self.events[-1][1]
        page, result = first, ""
        self.assertTrue(first["before"])
        while True:
            self.assertLess(len(json.dumps(page, ensure_ascii=False).encode()), 18500)
            result = "".join(row["text"] for row in page["items"]) + result
            if not page["before"]:
                break
            self.call("dot_history", thread="@dot", before=page["before"])
            page = self.events[-1][1]
        self.assertEqual(result, source)
        read.return_value = [("user", "changed")]
        with self.assertRaises(ProjectStop):
            self.call("dot_history", thread="@dot", before=first["before"])

    def test_new_chat_is_explicit_and_never_uses_existing_directory(self):
        new = ProjectFixture(Path(self.thread["cwd"]))
        new.local_access = True
        new.env = self.fake.env
        rpc = new._request
        def create(method, args, timeout):
            if method == "thread/start":
                self.assertNotEqual(args["cwd"], self.thread["cwd"])
                new.thread.update(cwd=args["cwd"], turns=[], originator="galaxyssi-remote-chat")
                return dict(thread=new.thread)
            if method == "thread/name/set":
                new.thread["name"] = args["name"]
                return {}
            if method == "thread/turns/list":
                return dict(data=new.thread["turns"][::-1][:args["limit"]])
            return rpc(method, args, timeout)
        new._request = create
        with patch("remote_codex.project_server", return_value=nullcontext(new)) as spawn:
            with self.assertRaises(ProjectStop):
                self.call("create", text="wrong target")
            spawn.assert_not_called()
            self.call("create", text="new topic", thread="")
            spawn.assert_called_once_with(local_access=True, new_chat=True)
        self.assertEqual(self.events[-1][0], "done")
        self.assertEqual(self.events[-1][1]["created"]["thread"], new.thread["id"])
        self.assertEqual(new.log.count("turn/start"), 1)
        self.assertNotIn("thread/resume", new.log)
        self.assertNotIn("turn/start", self.fake.log)

    def test_reopened_mobile_chat_keeps_its_private_writer_even_with_native_composer(self):
        from remote_codex import projects
        folder = Path(self.thread["cwd"])
        private = ProjectFixture(folder)
        private.local_access = True
        private.env = self.fake.env
        private.thread.update(originator="galaxyssi-remote-chat", name="Mobile only")
        key = private.thread["id"]
        rpc = private._request

        def read(method, args, timeout):
            if method == "thread/list":
                return dict(data=[private.thread, dict(self.thread, originator="galaxyssi-desktop")])
            if method == "thread/turns/list":
                return dict(data=private.thread["turns"][::-1][:args["limit"]])
            return rpc(method, args, timeout)

        private._request = read
        self.client.private_reader.open = lambda: nullcontext(private)
        with patch("remote_codex.mobile_chat_ids", return_value=[key]):
            self.catalog = self.call("list", catalog="")
        listed = self.events[-1][1]["entries"]
        self.assertEqual([c["thread"] for c in listed].count(key), 1)
        self.assertEqual([c["thread"] for c in listed].count(self.thread["id"]), 1)
        self.assertTrue(next(c for c in listed if c["thread"] == key)["private_chat"])
        with patch("remote_codex.read_snapshot", return_value={"state": "empty"}) as read_quota:
            self.call("send", thread=key, text="/usage", quota_v1=True)
            read_quota.assert_called_once_with(self.client.private_reader)
        self.assertNotIn("turn/start", private.log)
        self.call("history", thread=key, rich=True)
        self.assertEqual(self.events[-1][1]["items"][0]["text"], "old private content")
        self.call("states", threads=[key], details=True)
        self.assertEqual(self.events[-1][1]["states"][0]["thread"], key)
        from unittest.mock import Mock
        self.client.composer = Mock()
        with patch.object(projects(), "server", return_value=nullcontext(private)) as writer:
            self.call("send", thread=key, text="continue mobile")
            writer.assert_called_once_with(local_access=True, new_chat=True)
        self.client.composer.send.assert_not_called()
        self.assertEqual(private.log.count("thread/resume"), 1)
        self.assertEqual(private.log.count("turn/start"), 1)
        self.assertNotIn("turn/start", self.fake.log)
        self.assertEqual(self.events[-1][0], "done")

    def test_rich_turn_summarizes_work_and_keeps_failures_separate(self):
        self.thread["turns"][0]["items"] = [
            dict(type="commandExecution", status="completed", command="not sent", exitCode=0),
            dict(type="fileChange", status="completed", changes=[{"path": "file1"}, {"path": "file2"}]),
            dict(type="commandExecution", status="completed", exitCode=1),
            dict(type="fileChange", status="completed", changes=[{"path": "file1"}]),
            dict(type="commandExecution", status="declined"),
            dict(type="commandExecution", status="inProgress"),
            dict(type="agentMessage", text="answer"),
        ]
        self.call("history", rich=True)
        items = self.events[-1][1]["items"]
        self.assertEqual([i["role"] for i in items], ["work", "assistant"])
        self.assertEqual(json.loads(items[0]["text"]),
                         dict(commands=1, files=2, failed=1, declined=1, running=1))
        self.assertNotIn("file1", str(items))
        self.assertNotIn("not sent", str(items))

    def test_only_visible_catalog_threads_can_query_read_receipts(self):
        def fetch(method, args, timeout):
            if method == "thread/list" and args.get("includedThreadIds"):
                return dict(data=[dict(self.thread, status=dict(type="active", activeFlags=["waitingOnApproval"]))],
                            readStates={self.thread["id"]: dict(firstUnread=dict(turnId="original"))})
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        self.call("states", threads=[self.thread["id"]])
        self.assertEqual(self.events[-1][1]["states"],
                         [dict(thread=self.thread["id"], state="approval", unread=True)])
        for invalid in [[str(uuid.uuid4())], [self.archive["id"]], [], [self.thread["id"]] * 25]:
            with self.assertRaises(ProjectStop):
                self.call("states", threads=invalid)
        self.assertEqual(thread_state({"status": dict(type="active", activeFlags=["waitingOnUserInput"])}), "input")
        self.assertEqual(thread_state({"status": dict(type="notLoaded")}, {"status": "inProgress"}), "running")
        self.assertEqual(thread_state({}, {"status": "failed"}), "failed")

    def test_previews_are_bound_to_saved_thread_and_not_shared_between_sessions(self):
        import base64
        import io
        from PIL import Image
        content = io.BytesIO()
        Image.new("RGB", (12, 12)).save(content, format="PNG")
        encoded = base64.b64encode(content.getvalue()).decode()
        self.thread["turns"][0]["items"] = [
            dict(type="userMessage", id="u", content=[dict(type="image", url="data:image/png;base64," + encoded),
                 dict(type="text", text="caption")]),
            dict(type="imageGeneration", id="g", result=encoded, status="completed"),
            dict(type="agentMessage", text="answer")]
        self.call("history", rich=True)
        items = self.events[-1][1]["items"]
        self.assertEqual([i["role"] for i in items], ["userImage", "user", "image", "assistant"])
        self.assertNotIn(encoded, str(items))
        for item in (items[0], items[2]):
            self.call("image", image=item["text"])
            preview = base64.b64decode(self.events[-1][1]["data"])
            self.assertEqual(Image.open(io.BytesIO(preview)).size, (12, 12))
            with self.assertRaises(ProjectStop):
                self.call("image", image=item["text"], thread=self.other["id"])
            with self.assertRaises(ProjectStop):
                self.call("image", image=item["text"], session_id=uuid.uuid4().hex)

    def test_conversation_cannot_request_an_unrelated_file_or_remote_url(self):
        self.thread["turns"][0]["items"] = [dict(type="userMessage", id="u", content=[
            dict(type="localImage", path=str(self.client.catalogs[("phone", "grant", self.sid)][1][0].directory)
                 + "/private.png"), dict(type="image", url="https://invalid.invalid")])]
        self.call("history", rich=True)
        items = self.events[-1][1]["items"]
        self.assertNotIn("private.png", str(items))
        self.assertNotIn("https:", str(items))
        for row in items:
            with self.assertRaises((ProjectStop, OSError)):
                self.call("image", image=row["text"])

    def test_history_is_read_only_and_paged_inside_a_long_turn(self):
        text = "a" * 41000
        self.thread["turns"][0]["items"] = [{"type": "agentMessage", "text": text},
                                             {"type": "reasoning", "text": "secret"}]
        joined = ""
        before = ""
        for _ in range(10):
            self.call("history", before=before)
            result = self.events[-1][1]
            joined = "".join(i["text"] for i in result["items"]) + joined
            before = result["before"]
            if not before:
                break
        self.assertEqual(joined, text)
        self.assertEqual(result["cursor"], "earlier")
        self.assertNotIn("thread/resume", self.fake.log)

    def test_phone_history_counts_visible_rows_not_turns_and_polls_only_the_tip(self):
        self.thread["turns"] = [
            dict(id=str(i), status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text=str(2*i))]),
                dict(type="reasoning", text="not public"),
                dict(type="agentMessage", text=str(2*i+1))]) for i in range(49)]
        reads = []

        def fetch(method, args, timeout):
            if method == "thread/read":
                self.assertFalse(args["includeTurns"])
            if method != "thread/turns/list":
                return self.rpc(method, args, timeout)
            start = int(args.get("cursor", 0))
            limit = args["limit"]
            reads.append((start, limit))
            data = self.thread["turns"][::-1]
            return dict(data=data[start:start+limit],
                        nextCursor=str(start+limit) if start+limit < len(data) else None)

        self.fake._request = fetch
        offset = 98
        options = {}
        for size in (30, 30, 30, 8):
            reads.clear()
            self.call("history", page_size=30, rich=True, **options)
            page = self.events[-1][1]
            self.assertLessEqual(sum(n for _, n in reads), 30)
            self.assertEqual([int(row["text"]) for row in page["items"]], list(range(offset-size, offset)))
            if not options:
                reads.clear()
                self.call("history", page_size=30, rich=True, head_rev=page["head_rev"])
                self.assertEqual(reads, [(0, 1)])
                self.assertEqual(self.events[-1], ("history", dict(unchanged=True)))
            options = dict(cursor=page["cursor"], before=page["before"])
            offset -= size
        self.assertEqual(options, dict(cursor="", before=""))

    def test_single_large_turn_has_a_stable_boundary_every_thirty_entries(self):
        self.thread["turns"][0]["items"] = [
            dict(type="agentMessage", id=str(i), text=str(i)) for i in range(75)]
        self.fake._request = lambda method, args, timeout: (
            dict(data=self.thread["turns"]) if method == "thread/turns/list" else self.rpc(method, args, timeout))
        before = ""
        for start, stop in [(45, 75), (15, 45), (0, 15)]:
            self.call("history", page_size=30, before=before)
            page = self.events[-1][1]
            self.assertEqual([int(r["text"]) for r in page["items"]], list(range(start, stop)))
            before = page["before"]
        self.assertFalse(before)

    def native_setup(self, window):
        self.client.composer = NativeComposer(window)
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir(exist_ok=True)
        self.route_db = sqlite3.connect(home / ".codex-global-state.sqlite")
        self.addCleanup(self.route_db.close)
        self.route_db.execute("CREATE TABLE settings(scope, key, value)")
        self.route_db.execute("INSERT INTO settings VALUES('electron-owner-atoms:local', 'desktop-last-route-v1', ?)",
                              (json.dumps({"route": "/local/" + self.thread["id"]}),))
        self.route_db.commit()

    @unittest.skipUnless(os.name == "nt", "Windows UI Automation selector")
    def test_native_page_ignores_voice_overlay_but_rejects_ambiguous_documents(self):
        # Run the production predicate on fake UIA documents. No window enumeration.
        script = r"""
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$t = [Windows.Automation.ControlType]
function ct($type) { $type }
function finish($reason) { throw $reason }
function window($id,$url,$name) {
    $doc = [pscustomobject]@{Current=@{AutomationId='RootWebArea';Name=$name;IsOffscreen=$false;Value=$url}}
    $doc | Add-Member ScriptMethod TryGetCurrentPattern {param($pattern,$ref) $ref.Value=$this; return $true}
    $win = [pscustomobject]@{Current=@{ClassName='Chrome_WidgetWin_1';NativeWindowHandle=$id};Doc=$doc}
    $win | Add-Member ScriptMethod FindAll { $this.Doc }
    return $win
}
""" + _THREAD_EDITOR + r"""
$voice = window 11 'app://-/voice.html' 'Project'
$chat = window 22 'app://-/index.html' 'ChatGPT'
$other = window 33 'app://-/index.html' 'Project'
if ((threadPage @($voice,$chat)).handle.ToInt64() -ne 22) { throw 'wrong window' }
foreach ($case in @(@($voice),@($chat,$other))) {
    try { threadPage $case; throw 'ambiguous target' }
    catch { if ($_.Exception.Message -ne 'native_target') { throw } }
}
[Console]::WriteLine('checked')
"""
        shell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        result = subprocess.run([str(shell), "-NoProfile", "-NonInteractive", "-Command", script],
                                capture_output=True, timeout=20, creationflags=subprocess.CREATE_NO_WINDOW)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), b"checked")

    @unittest.skipUnless(os.name == "nt", "Windows native composer")
    def test_live_input_selector_only_accepts_explicit_steering_not_queue_or_stop(self):
        from remote_codex_composer import _SCRIPT, _DOT_SCRIPT, _SUBMIT
        for base in (_SCRIPT, _DOT_SCRIPT):
            self.assertLess(len(base64.b64encode((base + _SUBMIT).encode("utf-16le"))), 32000)
        selector = _SUBMIT[_SUBMIT.index("function submitAction"): _SUBMIT.index("idle $edit")]
        script = selector + r"""
$ErrorActionPreference = 'Stop'
function primary($labels) {
    foreach ($label in $labels) {
        [pscustomobject]@{Current=@{IsEnabled=($label -ne 'Steer now');Name=$label}}
    }
}
$steering = $true
$req = @{thread='chat'}
if (submitAction @('Queue','Stop','Send','Steer now')) { throw 'unsafe action' }
if (submitAction @('Steer','Send now')) { throw 'ambiguous' }
if ((submitAction @('Stop','Steer (Enter)')).Current.Name -ne 'Steer (Enter)') { throw 'missing steer' }
$now = -join ([char[]](0x7acb,0x5373,0x53d1,0x9001))
if ((submitAction @('Queue',$now)).Current.Name -ne $now) { throw 'missing localized steer' }
$steering = $false
if ((submitAction @('Send','Queue')).Current.Name -ne 'Send') { throw 'ordinary send' }
$req.thread = '@dot'
if ((submitAction @('Stop','Send now')).Current.Name -ne 'Send now') { throw 'Dot send' }
[Console]::WriteLine('checked')
"""
        shell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        result = subprocess.run([str(shell), "-NoProfile", "-NonInteractive", "-Command", script],
                                capture_output=True, timeout=20, creationflags=subprocess.CREATE_NO_WINDOW)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), b"checked")

    def test_native_untitled_thread_requires_new_turn_not_previous_matching_text(self):
        calls = []
        self.thread.update(name="", preview="")
        self.thread["turns"][-1]["items"] = [
            dict(type="userMessage", content=[dict(type="text", text="same text")]),
            dict(type="agentMessage", text="old reply")]

        def window(op, thread, title, **kw):
            calls.append((op, thread, title))
            kw["validate"]()
            kw["checkpoint"]()
            return "invoked"

        self.native_setup(window)
        with patch("remote_codex_composer.time.sleep", side_effect=TimeoutError), self.assertRaisesRegex(
                ProjectStop, "native_verify"):
            self.call("send", text="same text", receipt=True)
        self.assertEqual(calls, [("send", self.thread["id"], "")])
        self.assertFalse({"running", "done"} & {op for op, _ in self.events})

    def attach_listener(self, *, loaded=True, lost=False, wrong_client=False):
        from types import SimpleNamespace

        def request(method, params, timeout=3):
            answer = self.rpc(method, params, timeout)
            if method == "turn/start" and lost:
                if wrong_client:
                    answer["turn"]["items"][0]["clientId"] = "different"
                raise TimeoutError()
            return answer

        rpc = SimpleNamespace(request=request, loaded=lambda thread: loaded and thread == self.thread["id"])
        self.client.composer.listener = lambda env, *args: submit_loaded(rpc, *args)

    def test_live_followups_reach_same_writer_before_first_answer_and_do_not_replay(self):
        from concurrent.futures import ThreadPoolExecutor

        started = threading.Event()
        original = uuid.uuid4().hex
        calls = []
        def rpc(method, params, timeout):
            if method == "turn/start":
                self.fake.log.append(method)
                self.thread["turns"].append(dict(id="working", status="inProgress", items=[
                    dict(type="userMessage", clientId=params["clientUserMessageId"], content=params["input"]),
                    dict(type="agentMessage", text="before steer")]))
                return dict(turn=self.thread["turns"][-1])
            if method == "turn/steer":
                calls.append(params)
                self.thread["turns"][-1]["items"].append(dict(type="userMessage", content=params["input"]))
                return dict(turnId="working")
            return self.rpc(method, params, timeout)

        original_emit = self.emit
        def receive(op, **fields):
            original_emit(op, **fields)
            if op == "running":
                started.set()

        self.fake.is_ready = lambda: True
        self.fake._request = rpc
        self.emit = receive
        # Keep the original worker occupied throughout both follow-ups.
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(self.call, "send", request_id=original, text="first", interactive=True)
            try:
                self.assertTrue(started.wait(5))
                repeated = uuid.uuid4().hex
                self.call("steer", request_id=repeated, parent_request=original, text="second\nline")
                self.call("steer", parent_request=original, expected_turn="working", text="third")
                with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
                    self.call("steer", request_id=repeated, parent_request=original, text="second\nline")
                with self.assertRaisesRegex(ProjectStop, "steer_stale"):
                    self.call("steer", parent_request=original, expected_turn="wrong", text="not sent")
                with self.assertRaisesRegex(ProjectStop, "steer_stale"):
                    self.call("steer", parent_request=original, thread=self.other["id"], text="other thread")
                self.assertFalse(result.done())
                self.assertEqual(calls, [dict(threadId=self.thread["id"], expectedTurnId="working",
                                               input=[dict(type="text", text=t)]) for t in ("second\nline", "third")])
                self.assertEqual([row for op, row in self.events if op == "steered"], [dict(turn_id="working")] * 2)
                self.assertFalse({"queued", "done"} & {op for op, _ in self.events})
            finally:
                self.thread["turns"][-1]["status"] = "completed"
                self.thread["turns"][-1]["items"].append(dict(type="agentMessage", text="after both"))
                self.fake.finished.set()
            result.result(timeout=5)
        self.assertEqual(self.events[-1], ("done", dict(turn_id="working", text="after both")))
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertFalse(self.client.streams)
        with self.assertRaisesRegex(ProjectStop, "steer_stale"):
            self.call("steer", parent_request=original, text="no longer active")

    def test_create_can_accept_a_followup_before_mobile_knows_the_thread(self):
        new = ProjectFixture(Path(self.thread["cwd"]))
        new.local_access = True
        new.env = self.fake.env
        parent = uuid.uuid4().hex
        calls = []
        def create(method, args, timeout):
            if method == "thread/start":
                new.thread.update(cwd=args["cwd"], turns=[], originator="galaxyssi-remote-chat")
                return dict(thread=new.thread)
            if method == "thread/name/set":
                return {}
            if method == "thread/turns/list":
                return dict(data=new.thread["turns"][::-1][:args["limit"]])
            if method == "turn/start":
                new.thread["turns"].append(dict(id="new-turn", status="inProgress", items=[
                    dict(type="userMessage", clientId=args["clientUserMessageId"], content=args["input"])]))
                return dict(turn=new.thread["turns"][0])
            if method == "turn/steer":
                calls.append(args)
                turn = new.thread["turns"][0]
                turn["items"].extend([dict(type="userMessage", content=args["input"]),
                                      dict(type="agentMessage", text="both")])
                turn["status"] = "completed"
                new.finished.set()
                return dict(turnId="new-turn")
            return ProjectFixture._request(new, method, args, timeout)
        def emit(op, **fields):
            self.events.append((op, fields))
            if op == "running":
                self.call("steer", thread="", parent_request=parent, text="more")
        new._request = create
        self.emit = emit
        with patch("remote_codex.project_server", return_value=nullcontext(new)) as spawn:
            self.call("create", request_id=parent, thread="", text="initial")
        spawn.assert_called_once()
        self.assertEqual(calls, [dict(threadId=new.thread["id"], expectedTurnId="new-turn",
                                      input=[dict(type="text", text="more")])])
        self.assertEqual(self.events[-1][1]["text"], "both")

    def test_busy_history_exposes_only_current_turn_for_steering(self):
        self.thread["turns"][0].update(status="inProgress")
        def read(method, args, timeout):
            if method == "thread/turns/list":
                return dict(data=self.thread["turns"])
            return self.rpc(method, args, timeout)
        self.fake._request = read
        self.call("history", page_size=30)
        self.assertEqual(self.events[-1][1]["active_turn"], "original")
        self.thread["turns"][0].update(status="completed")
        self.call("history", page_size=30)
        self.assertNotIn("active_turn", self.events[-1][1])

    def test_loaded_native_turn_accepts_steer_without_window_or_new_turn(self):
        from types import SimpleNamespace
        self.native_setup(lambda *a, **kw: self.fail("must not use the editor"))
        self.thread["turns"][0].update(status="inProgress")
        self.thread["status"] = dict(type="active")
        calls = []
        def request(method, args, timeout):
            if method == "turn/steer":
                calls.append(args)
                return dict(turnId=args["expectedTurnId"])
            return self.rpc(method, args, timeout)
        rpc = SimpleNamespace(request=request, loaded=lambda tid: tid == self.thread["id"])
        self.client.composer.listener = lambda env, *a, **kw: submit_loaded(rpc, *a, **kw)
        self.call("steer", expected_turn="original", text="adjust")
        self.assertEqual(self.events[-1], ("steered", dict(turn_id="original")))
        self.call("send", text="stale idle snapshot", interactive=True)
        self.assertEqual(self.events[-1], ("steered", dict(turn_id="original")))
        self.assertEqual(len(calls), 2)
        self.assertNotIn("turn/start", self.fake.log)
        self.assertNotIn("thread/resume", self.fake.log)
        self.thread["status"] = dict(type="idle")
        self.thread["turns"][0].update(status="completed")
        with self.assertRaisesRegex(ProjectStop, "steer_stale"):
            self.call("steer", expected_turn="original", text="too late")
        self.assertEqual(len(calls), 2)

    def test_native_draft_modes_verify_real_prompt_and_bound_turn(self):
        visible, sent = ["pc"], []
        def write(op, text):
            sent.append((op, text))
            self.thread["turns"].append(dict(id="turn" + str(len(sent)), status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text=text + "\r\n")]),
                dict(type="agentMessage", text="verified")]))
        self.native_setup(simulate_editor(visible, write))
        self.catalog = self.call("list", catalog="")
        self.assertTrue(self.events[-1][1]["draft_modes_v1"])
        self.call("send", text="mobile")
        self.assertEqual(visible, ["pc"])
        self.call("send", text="mobile", draft_mode="merge")
        self.assertEqual(visible, [""])
        visible[0] = "pc2"
        self.call("send", text="mobile", draft_mode="separate")
        self.assertEqual(sent, [("send", s) for s in ("mobile", "pc\n\nmobile", "pc2", "mobile")])
        self.assertEqual(self.events[-1], ("done", dict(text="verified", turn_id="turn4")))
        with self.assertRaisesRegex(ProjectStop, "native_draft_mode"):
            self.call("send", text="bad mode", draft_mode="other")
        self.assertEqual(len(sent), 4)

    def test_native_separate_targets_running_first_turn_then_steers(self):
        sent = []
        def write(op, text):
            sent.append((op, text))
            user = dict(type="userMessage", content=[dict(type="text", text=text)])
            if op == "send":
                self.thread["status"] = dict(type="active")
                self.thread["turns"].append(dict(id="first", status="inProgress", items=[user]))
            else:
                self.thread["turns"][-1]["items"].extend([user, dict(type="agentMessage", text="answer")])
                self.thread["turns"][-1]["status"] = "completed"
                self.thread["status"] = dict(type="idle")
        self.native_setup(simulate_editor(["pc"], write))
        self.call("send", text="phone", draft_mode="separate", interactive=True)
        self.assertEqual(sent, [("send", "pc"), ("steer", "phone")])
        self.assertEqual(self.events[-1], ("done", dict(text="answer", turn_id="first")))

    def test_native_draft_followups_use_owner_editor_and_check_each_receipt(self):
        visible, sent = ["pc"], []
        def write(op, text):
            sent.append((op, text))
            self.thread["turns"][0]["items"].append(dict(type="userMessage",
                content=[dict(type="text", text=text)]))
        self.native_setup(simulate_editor(visible, write))
        self.thread["turns"][0]["status"] = "inProgress"
        self.thread["status"] = dict(type="active")
        self.call("steer", text="phone", draft_mode="merge", expected_turn="original")
        visible[0] = "second"
        self.call("send", text="more", draft_mode="separate", interactive=True)
        self.assertEqual(sent, [("steer", "pc\n\nphone"), ("steer", "second"), ("steer", "more")])
        self.assertEqual(self.events[-1], ("steered", dict(turn_id="original")))

    def test_native_steer_must_add_a_new_matching_user_row_to_the_same_turn(self):
        calls = []
        def window(op, thread, title, *, goal, validate, checkpoint, draft):
            calls.append(op)
            validate()
            checkpoint()
            if len(calls) == 1:
                self.thread["turns"][0]["items"].append(dict(type="userMessage", id="new",
                    content=[dict(type="text", text=goal + "\r\n")]))
            return "invoked"
        self.native_setup(window)
        self.thread["turns"][0]["status"] = "inProgress"
        self.thread["status"] = dict(type="active")
        self.call("steer", text="same", expected_turn="original")
        self.assertEqual(self.events[-1], ("steered", dict(turn_id="original")))
        with patch("remote_codex_composer.time.sleep"), self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("steer", text="same", expected_turn="original")
        self.assertEqual(calls, ["steer", "steer"])

    def test_steer_lost_ack_or_mismatched_ack_cannot_fall_back_to_another_writer(self):
        from remote_codex_listener import steer_turn
        self.native_setup(lambda *a, **kw: self.fail("ambiguous write must not click"))
        self.thread["turns"][0]["status"] = "inProgress"
        self.thread["status"] = dict(type="active")
        def listener(env, project, expected, goal, authorize, checkpoint, **kw):
            checkpoint({})
            raise TimeoutError()
        self.client.composer.listener = listener
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("steer", text="once", expected_turn="original")
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            steer_turn(lambda *a: dict(turnId="other"), self.thread["id"], "original", "once", lambda: None)
        self.assertFalse({"queued", "steered", "done"} & {op for op, _ in self.events})

    def test_interactive_proof_does_not_reuse_pre_steer_answer(self):
        import hashlib
        from codex_voice_project import saved_reply
        args = self.thread, "original", "c", hashlib.sha256(b"first").hexdigest()
        items = self.thread["turns"][0]["items"] = [
            dict(type="userMessage", clientId="c", content=[dict(type="text", text="first")]),
            dict(type="agentMessage", text="obsolete"),
            dict(type="userMessage", content=[dict(type="text", text="also")])]
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            saved_reply(*args)
        with self.assertRaisesRegex(ProjectStop, "project_incomplete"):
            saved_reply(*args, interactive=True)
        items.append(dict(type="agentMessage", text="updated"))
        self.assertEqual(saved_reply(*args, interactive=True), "updated")

    def test_native_loaded_listener_sends_without_active_window_and_verifies_reply(self):
        self.native_setup(lambda *a, **kw: self.fail("must not use the editor"))
        self.route_db.execute("DELETE FROM settings")
        self.route_db.commit()
        self.attach_listener()
        self.call("send", text="exact mobile text")
        self.assertEqual(self.events[-1][1]["text"], "reviewed result")
        self.assertEqual(self.fake.last_turn["input"], [{"type": "text", "text": "exact mobile text"}])
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertFalse({"thread/start", "thread/resume"} & set(self.fake.log))

    def test_native_listener_busy_queues_without_editing_or_starting_twice(self):
        self.native_setup(lambda *a, **kw: self.fail("no UI fallback while busy"))
        self.attach_listener()
        listener = self.client.composer.listener

        def busy_once(*args):
            self.client.composer.listener = listener
            with patch.dict(self.thread, status={"type": "active"}, canAcceptDirectInput=False):
                return listener(*args)

        self.client.composer.listener = busy_once
        with patch("remote_codex_composer.time.sleep"):
            self.call("send", text="wait for idle")
        self.assertIn(("queued", {}), self.events)
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertEqual(self.events[-1][0], "done")

    def test_native_listener_lost_ack_recovers_only_by_client_id(self):
        self.native_setup(lambda *a, **kw: self.fail("must not retry in editor"))
        self.attach_listener(lost=True)
        self.call("send", text="same text")
        self.assertEqual(self.events[-1][0], "done")
        self.attach_listener(lost=True, wrong_client=True)
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("send", text="same text")
        self.assertEqual(self.fake.log.count("turn/start"), 2)

    def test_native_disconnected_after_checkpoint_never_invokes_window(self):
        self.native_setup(lambda *a, **kw: self.fail("never fall back after submit"))

        def disconnect(env, project, tip, goal, authorize, checkpoint):
            checkpoint({})
            raise OSError()

        self.client.composer.listener = disconnect
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("send", text="do not duplicate")

    def test_native_listener_down_before_submit_uses_editor(self):
        calls = []
        self.native_setup(lambda op, *a, **kw: calls.append(op) or "native_draft")

        def unavailable(*args):
            raise ConnectionRefusedError()

        self.client.composer.listener = unavailable
        with self.assertRaisesRegex(ProjectStop, "native_draft"):
            self.call("send", text="preserve existing draft")
        self.assertEqual(calls, ["send"])

    def test_native_idle_writer_dispatches_phone_text_once_and_recovers_across_restart(self):
        prompt = "exact mobile\ninstruction"
        delivered = []

        def window(op, thread, title, *, validate, goal, checkpoint, draft):
            self.assertEqual((op, thread, title), ("send", self.thread["id"], "Project"))
            validate()
            validate()
            checkpoint()
            delivered.append(goal)
            self.thread["turns"].append(dict(id="native", status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text=goal)]),
                dict(type="agentMessage", text="verified")]))
            return "invoked"

        self.native_setup(window)
        self.attach_listener(loaded=False)
        rid = self.call("send", text=prompt, receipt=True)
        self.assertEqual(self.events[-3:], [("received", {}), ("running", dict(turn_id="native")),
                                              ("done", dict(text="verified", turn_id="native"))])
        self.client.sent.clear()
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            self.call("send", text=prompt, request_id=rid)
        self.assertEqual(delivered, [prompt])
        self.assertFalse(set(self.fake.log) & {"thread/start", "thread/resume", "turn/start"})

    def test_editor_newlines_match_without_rewriting_or_coalescing_repeated_sends(self):
        writes = []

        def window(op, thread, title, *, validate, goal, checkpoint, draft):
            validate()
            checkpoint()
            writes.append(goal)
            stored = goal.replace("\r\n", "\n").replace("\r", "\n").rstrip("\n") + "\n"
            self.thread["turns"].append(dict(id=f"turn-{len(writes)}", status="completed", items=[
                dict(type="userMessage", clientId=uuid.uuid4().hex, content=[dict(type="text", text=stored)]),
                dict(type="agentMessage", text=f"reply-{len(writes)}")]))
            return "invoked"

        self.native_setup(window)
        prompts = ["\u63d0\u4ea4\u65b0\u7684PR"] * 2 + ["  keep\r\n  indent\rnext\r\n\r\n"]
        for number, prompt in enumerate(prompts, 1):
            self.call("send", text=prompt, receipt=True)
            self.assertEqual(self.events[-1], ("done", dict(text=f"reply-{number}", turn_id=f"turn-{number}")))
        self.assertEqual(writes, prompts)

    def test_late_native_history_receipt_checks_request_and_immediate_successor_only(self):
        writes = []

        def window(op, *args, **kw):
            kw["checkpoint"]()
            writes.append(kw["goal"])
            return "invoked"

        self.native_setup(window)
        rid = uuid.uuid4().hex
        with patch("remote_codex_composer.time.sleep", side_effect=TimeoutError), self.assertRaisesRegex(
                ProjectStop, "native_verify"):
            self.call("send", request_id=rid, text="repeat")

        def paged(method, args, timeout):
            if method != "thread/turns/list":
                return self.rpc(method, args, timeout)
            turns = self.thread["turns"][::-1]
            start = int(args.get("cursor", 0))
            stop = start + args["limit"]
            return dict(data=turns[start:stop], nextCursor=str(stop) if stop < len(turns) else "")

        self.fake._request = paged
        self.call("history", page_size=30, verify_request=rid)
        self.assertNotIn("verified_turn", self.events[-1][1])
        for key in ("first", "second"):
            self.thread["turns"].append(dict(id=key, status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text="repeat\r\n")]),
                dict(type="agentMessage", text="answer")]))
        self.call("history", page_size=30, verify_request=uuid.uuid4().hex)
        page = self.events[-1][1]
        self.assertNotIn("verified_turn", page)
        self.call("history", page_size=30, revision=page["revision"], head_rev=page["head_rev"], verify_request=rid)
        self.assertEqual(self.events[-1], ("history", dict(unchanged=True, verified_request=rid, verified_turn="first")))
        self.thread["turns"][1]["items"][0]["content"][0]["text"] = "repeat "
        self.call("history", page_size=30, verify_request=rid)
        self.assertNotIn("verified_turn", self.events[-1][1])
        self.assertEqual(writes, ["repeat"])
        self.assertNotIn("turn/start", self.fake.log)

    def test_editor_lost_click_ack_is_read_only_and_scoped_to_the_sending_session(self):
        writes = []

        def window(op, *args, **kw):
            kw["validate"]()
            kw["checkpoint"]()
            writes.append(kw["goal"])
            self.thread["turns"].append(dict(id="delivered", status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text="check\n")])]))
            raise TimeoutError()

        self.native_setup(window)
        rid = uuid.uuid4().hex
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("send", request_id=rid, text="check")
        with patch.object(self, "sid", uuid.uuid4().hex):
            other_catalog = self.call("list", catalog="")
            self.call("history", catalog=other_catalog, verify_request=rid)
            self.assertNotIn("verified_turn", self.events[-1][1])
        self.call("history", verify_request=rid)
        self.assertEqual(self.events[-1][1]["verified_turn"], "delivered")
        self.assertEqual(writes, ["check"])

    def test_listener_lost_ack_cannot_be_recovered_by_same_text_with_wrong_client(self):
        self.native_setup(lambda *a, **kw: self.fail("never open editor"))
        self.attach_listener(lost=True, wrong_client=True)
        rid = uuid.uuid4().hex
        with self.assertRaisesRegex(ProjectStop, "native_verify"):
            self.call("send", text="same text", request_id=rid)
        self.call("history", verify_request=rid)
        self.assertNotIn("verified_turn", self.events[-1][1])
        self.assertEqual(self.fake.log.count("turn/start"), 1)

    def test_replayed_envelope_does_not_replace_live_progress_with_an_error(self):
        request = dict(op="send", session_id=self.sid, request_id=uuid.uuid4().hex,
                       catalog=self.catalog, thread=self.thread["id"], text="once")
        messages, entered, release, done = [], threading.Event(), threading.Event(), threading.Event()

        def handle(route, pairing, data, emit, active):
            self.client.claim(route, pairing, data["request_id"])
            emit("queued")
            entered.set()
            if release.wait(5):
                emit("done")
            done.set()

        def deliver():
            self.client.receive("phone", "grant", request, messages.append, lambda: True)
        with patch.object(self.client, "handle", side_effect=handle) as call:
            deliver()
            self.assertTrue(entered.wait(5))
            deliver()
            release.set()
            self.assertTrue(done.wait(5))
            deliver()
            self.assertEqual(call.call_count, 1)
        self.assertEqual([m["op"] for m in messages], ["queued", "done"])

    def test_native_busy_waits_then_checks_target_before_any_write(self):
        calls = []

        def window(op, thread, title, **kw):
            calls.append(op)
            if len(calls) == 1:
                return "busy"
            kw["validate"]()
            self.route_db.execute("UPDATE settings SET value=?", (json.dumps({"route": "/local/" + self.other["id"]}),))
            self.route_db.commit()
            kw["validate"]()
            self.fail("must not invoke another thread with the same title")

        self.native_setup(window)
        with patch("remote_codex_composer.time.sleep"), self.assertRaisesRegex(ProjectStop, "native_target"):
            self.call("send", text="phone only", receipt=True)
        self.assertEqual(calls, ["send", "send"])
        self.assertEqual(self.events[-1], ("queued", {}))
        self.assertNotIn("thread/resume", self.fake.log)

    def test_native_lost_click_ack_or_unrelated_user_message_never_replays(self):
        for lost in (True, False):
            calls = []

            def window(op, thread, title, **kw):
                kw["checkpoint"]()
                calls.append(op)
                if lost:
                    raise TimeoutError()
                self.thread["turns"].append(dict(id="other", status="completed", items=[
                    dict(type="userMessage", content=[dict(type="text", text="unrelated")])]))
                return "invoked"

            if lost:
                self.native_setup(window)
            else:
                self.client.composer = NativeComposer(window)
            with self.assertRaisesRegex(ProjectStop, "native_verify"):
                self.call("send", text="from phone")
            self.assertEqual(calls, ["send"])
            self.assertNotIn("running", [op for op, _ in self.events])

    def test_async_replies_are_projected_before_chunking_and_keep_answer_order(self):
        start = "<send_user_message_question_reply>"
        end = "</send_user_message_question_reply>"
        envelope = start + "\n" + json.dumps([
            dict(questionItemId="private-1", question="x" * 5500, answer="choice one"),
            dict(questionItemId="private-2", answer="choice two")
        ]) + "\n" + end
        sample = "Show this example: " + start
        self.thread["turns"][0]["items"] = [
            dict(type="agentMessage", text="internal", delivery="async",
                 questions=[dict(title="First?"), dict(title="Second?")]),
            dict(type="userMessage", content=[dict(type="text", text=envelope)]),
            dict(type="userMessage", content=[dict(type="text", text=start + "damaged" + end)]),
            dict(type="userMessage", content=[dict(type="text", text=sample)]),
            dict(type="userMessage", content=[dict(type="text", text='{"answer": "raw"}')])]
        self.call("history", rich=True)
        rows = self.events[-1][1]["items"]
        self.assertEqual([(r["role"], r["text"]) for r in rows], [
            ("assistant", "First?\n\nSecond?"), ("user", "choice one\n\nchoice two"),
            ("user", sample), ("user", '{"answer": "raw"}')])
        self.assertIn("private-1", self.thread["turns"][0]["items"][1]["content"][0]["text"])

    def test_hint_bound_to_grant_thread_and_revision_never_reuses_a_draft(self):
        value = "Work with Codex"

        def window(op, thread, title, **_):
            self.assertEqual(op, "hint")
            return "hint:" + base64.b64encode(value.encode()).decode()

        self.native_setup(window)
        composer = self.client.composer
        owner = "phone", "grant"
        thread = self.thread["id"]
        key = (owner, thread)
        def hint(grant=owner, rev="one", busy=False):
            return composer.hint(thread, self.thread, self.fake.env, grant,
                                 dict(revision=rev, busy=busy), lambda: True)
        def probe():
            # Drive the synchronous worker as an idle foreground poll would.
            composer.visible[owner] = (thread, "one")
            composer._probe(key, self.thread["name"], "one", self.fake.env, lambda: True)

        probe()
        self.assertEqual(hint(), "")
        value = "\u548c Codex \u4e00\u8d77\u5de5\u4f5c"
        probe()
        self.assertEqual(hint(), "")
        value = "Check the test again"
        probe()
        self.assertEqual(hint(), value)
        with patch("remote_codex_composer._route", return_value="/local/" + self.other["id"]):
            self.assertEqual(hint(), value)
            self.assertEqual(hint(("phone", "different")), "")
            self.assertEqual(hint(rev="two"), "")
        probe()
        self.assertEqual(hint(busy=True), "")
        with patch("remote_codex_composer._route", side_effect=["/local/" + thread, "/local/" + self.other["id"]]):
            probe()
        self.assertNotIn(key, composer.cached)
        probe()
        with patch.object(composer, "window", return_value="native_draft"):
            probe()
        self.assertEqual(hint(), "")

    def test_painted_hint_never_probes_a_draft_background_or_a_readable_suggestion(self):
        def forbidden(_):
            self.fail("unexpected vision fallback")
        label = base64.b64encode(b"Run tests").decode()
        self.assertEqual(_read_hint("native_draft", forbidden, None), "native_draft")
        self.assertEqual(_read_hint("label:42:" + label, forbidden, None), "hint:" + label)
        with patch("remote_codex_composer._foreground", return_value=False):
            self.assertEqual(_read_hint("label:42:", forbidden, lambda: True), "empty")

    def test_painted_hint_checks_route_before_and_after_read(self):
        calls = []
        value = base64.b64encode("\u67e5 \u770b \u7ed3 \u679c".encode()).decode()
        def exchange(command):
            calls.append(command)
            return "ready" if command == "capture" else "frame:" + value
        with patch("remote_codex_composer._foreground", return_value=True):
            for valid, expected in [([False], []), ([True, False], ["capture"]),
                                    ([True, True, False], ["capture", "read"])]:
                calls.clear()
                self.assertEqual(_read_hint("label:42:", exchange, iter(valid).__next__), "empty")
                self.assertEqual(calls, expected)
            result = _read_hint("label:42:", exchange, lambda: True)
            self.assertEqual(result, "frame:42:" + value)

    def test_painted_frames_are_scoped_and_read_once_without_auto_submission(self):
        frames = []
        labels = []
        def window(op, *a, **kw):
            self.assertEqual(op, "hint")
            return labels.pop(0) if labels else "frame:42:iVBORw0KGgoA"

        def vision(frame, valid):
            frames.append(frame)
            return "\u8bf7\u68c0\u67e5 S26U \u624b\u673a"

        self.native_setup(window)
        c = self.client.composer
        c.painted = PaintedSuggestions(vision)
        key = (("phone", "grant"), self.thread["id"])
        def probe(rev="one"):
            c.visible[key[0]] = (key[1], rev)
            c._probe(key, "Project", rev, self.fake.env, lambda: True)

        with patch("remote_codex_composer._foreground", return_value=True):
            probe()
            probe()
            self.assertEqual(len(frames), 1)
            self.assertEqual(c.cached[key][2], "\u8bf7\u68c0\u67e5 S26U \u624b\u673a")
            labels.append("hint:" + base64.b64encode(b"original").decode())
            probe()
            self.assertEqual(c.cached[key][2], "original")
            self.assertEqual(len(frames), 1)
            labels.extend(["frame:42:iVBORw0KGgoB", "native_draft"])
            probe("two")
            self.assertEqual(len(frames), 2)
            self.assertNotIn(key, c.cached)
            self.assertNotIn("iVBOR", repr(c.painted.cache))

    def test_phone_typing_invalidates_inflight_recognition(self):
        self.native_setup(lambda *a, **kw: "frame:42:iVBORw0KGgoA")
        c = self.client.composer
        owner = "phone", "grant"
        key = owner, self.thread["id"]
        c.visible[owner] = (key[1], "one")
        def read(frame, valid):
            c.pause_hint(owner)
            self.assertFalse(valid())
            return "stale"
        c.painted = PaintedSuggestions(read)
        with patch("remote_codex_composer._foreground", return_value=True):
            c._probe(key, "Project", "one", self.fake.env, lambda: True)
        self.assertNotIn(key, c.cached)
        self.assertFalse(c.painted.cache)

    def test_hint_vision_requires_chatgpt_and_an_ephemeral_openai_thread(self):
        from remote_codex_hint_vision import _VisionReader
        for auth, ephemeral, provider in (("apiKey", True, "openai"), ("chatgpt", False, "openai"),
                                           ("chatgpt", True, "other")):
            reader = _VisionReader("unused", {})
            def request(method, params, timeout):
                if method == "account/read":
                    return dict(account=dict(type=auth))
                self.assertEqual(method, "thread/start")
                self.assertEqual(auth, "chatgpt")
                self.assertTrue(params["ephemeral"])
                self.assertEqual(params["sandbox"], "read-only")
                return dict(thread=dict(ephemeral=ephemeral, modelProvider=provider))
            with patch.object(reader, "warm"), patch.object(reader, "_request", request):
                self.assertEqual(reader.transcribe("not sent", "test", lambda: True), "")

    def test_native_fill_failures_do_not_click_again_or_start_a_second_writer(self):
        def window(op, thread, title, **kw):
            calls.append(op)
            kw["validate"]()
            return code
        self.native_setup(window)
        for code in ("native_button", "native_write"):
            calls = []
            with self.assertRaisesRegex(ProjectStop, code):
                self.call("send", text="S26U", receipt=True)
            self.assertEqual(calls, ["send"])
            self.assertFalse(set(self.fake.log) & {"turn/start", "thread/resume", "thread/start"})

    def test_hint_verifies_both_native_location_formats_and_ignores_dot(self):
        calls = []
        def window(op, thread, title, **_):
            calls.append((op, thread))
            return "hint:" + base64.b64encode(b"Continue tests").decode()
        self.native_setup(window)
        composer = self.client.composer
        thread = self.thread["id"]
        key = (("phone", "grant"), thread)
        composer.visible[key[0]] = (thread, "one")
        for location in ("/dot/" + thread, "/local/" + self.other["id"], None,
                         {"route": "/local/" + thread + "/other"}):
            self.route_db.execute("UPDATE settings SET value=?", (json.dumps(location),))
            self.route_db.commit()
            composer._probe(key, "Project", "one", self.fake.env, lambda: True)
            self.assertNotIn(key, composer.cached)
        self.assertEqual(calls, [])
        for location in ("/local/" + thread, {"route": "/local/" + thread}):
            self.route_db.execute("UPDATE settings SET value=?", (json.dumps(location),))
            self.route_db.commit()
            composer._probe(key, "Project", "one", self.fake.env, lambda: True)
            self.assertEqual(composer.cached[key][2], "Continue tests")
        self.assertEqual(calls, [("hint", thread)] * 2)

    def test_hint_changes_without_history_change_and_desktop_input_invalidates_head(self):
        self.native_setup(lambda *a, **k: self.fail("no window activation during history"))
        def pages(method, args, timeout):
            if method != "thread/turns/list":
                return self.rpc(method, args, timeout)
            offset = int(args.get("cursor", 0))
            end = offset + args["limit"]
            turns = self.thread["turns"][::-1]
            return dict(data=turns[offset:end], nextCursor=str(end) if end < len(turns) else "")
        self.fake._request = pages

        def poll(**more):
            self.call("history", page_size=30, prompt_hint=True, **more)
            return self.events[-1][1]

        with patch.object(self.client.composer, "hint", side_effect=["first", "second", ""]):
            head = poll()
            self.assertEqual(head["prompt_hint"], "first")
            self.assertEqual(poll(head_rev=head["head_rev"]), dict(unchanged=True, prompt_hint="second"))
            self.thread["turns"].append(dict(id="local", status="inProgress", items=[
                dict(type="userMessage", content=[dict(type="text", text="desktop typed")])]))
            update = poll(head_rev=head["head_rev"])
            self.assertEqual(update["items"][-1]["text"], "desktop typed")
            self.assertEqual(update["items"][-1]["role"], "user")
            self.assertEqual(update["prompt_hint"], "")
            self.assertTrue(update["busy"])

    def test_send_uses_only_tip_even_with_stale_running_turns_in_old_history(self):
        self.thread["turns"][:0] = [dict(id=str(i), status="inProgress") for i in range(3400)]
        reads = []

        def fetch(method, args, timeout):
            if method == "thread/read":
                self.assertFalse(args["includeTurns"])
                return dict(thread=dict(self.thread, turns=[]))
            if method == "thread/turns/list":
                self.assertNotIn("cursor", args)
                reads.append((args["limit"], args["itemsView"]))
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        self.call("send", text="read the tip", receipt=True)
        self.assertEqual(reads, [(1, "notLoaded"), (1, "notLoaded"), (2, "full")])
        self.assertEqual([op for op, _ in self.events], ["list", "received", "running", "done"])
        self.assertEqual(self.fake.log.count("turn/start"), 1)

    def test_preflight_timeout_is_not_a_lost_submission(self):
        def fetch(method, args, timeout):
            if method == "thread/turns/list":
                raise TimeoutError()
            return self.rpc(method, args, timeout)
        self.fake._request = fetch
        with self.assertRaisesRegex(ProjectStop, "project_preflight"):
            self.call("send", text="do not run", receipt=True)
        self.assertEqual(self.events[-1][0], "received")
        self.assertNotIn("turn/start", self.fake.log)

    def test_native_writer_queues_an_apparently_interrupted_tip_until_it_finishes(self):
        self.thread["turns"][0].update(status="interrupted", completedAt=None)
        self.thread["status"] = {"type": "notLoaded"}
        native = {self.thread["id"]: dict(id="original", status="inProgress")}

        def release(op, **fields):
            self.emit(op, **fields)
            if op == "queued":
                self.assertNotIn("thread/resume", self.fake.log)
                self.thread["turns"][0].update(status="completed", completedAt=10)
                self.thread["status"] = {"type": "idle"}

        with patch("remote_codex_native.native_turns", return_value=native):
            self.client.handle("phone", "grant", dict(op="send", session_id=self.sid, request_id=uuid.uuid4().hex,
                thread=self.thread["id"], catalog=self.catalog, text="follow up", receipt=True), release, lambda: True)
        self.assertEqual([op for op, _ in self.events], ["list", "received", "queued", "running", "done"])
        self.assertEqual(self.fake.log.count("turn/start"), 1)

    def test_remote_start_timeout_matches_client_id_without_another_submission(self):
        calls = []

        def fetch(method, args, timeout):
            if method == "thread/read":
                self.assertFalse(args["includeTurns"])
            if method == "thread/turns/list":
                calls.append(args["limit"])
            result = self.rpc(method, args, timeout)
            if method == "turn/start":
                raise TimeoutError()
            return result

        self.fake._request = fetch
        self.call("send", text="no replay")
        self.assertEqual(self.events[-1][0], "done")
        self.assertEqual(calls, [1, 1, 2, 2])
        self.assertEqual(self.fake.log.count("turn/start"), 1)

    def test_mismatched_predecessor_does_not_authorize_a_retry_or_return_another_reply(self):
        def fetch(method, args, timeout):
            result = self.rpc(method, args, timeout)
            if method == "turn/start":
                self.thread["turns"].insert(-1, dict(id="other", status="completed", items=[]))
            return result
        self.fake._request = fetch
        with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
            self.call("send", text="do once")
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertNotIn("done", [op for op, _ in self.events])

    def test_send_resumes_exact_thread_preserves_multiline_and_never_retries_write(self):
        prompt = "Review only the current project.\nRun tests."
        rid = self.call("send", text=prompt)
        self.assertEqual(self.fake.last_turn["threadId"], self.thread["id"])
        self.assertEqual(self.fake.last_turn["input"][0]["text"], prompt)
        self.assertEqual(self.events[-1], ("done", {"text": "reviewed result",
                                                    "turn_id": self.thread["turns"][-1]["id"]}))
        with self.assertRaises(ProjectStop):
            self.call("send", text=prompt, request_id=rid)
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertNotIn("thread/start", self.fake.log)
        self.call("history")
        self.assertEqual(self.events[-1][1]["items"][-1]["text"], "reviewed result")

    def test_native_editor_accepts_missing_original_folder_and_keeps_id_across_queue_and_move(self):
        base = Path(self.thread["cwd"])
        old, main = base / "retired", base / "GalaxySSI"
        main.mkdir()
        self.thread.update(name="Development #1", cwd=str(old), projectId="legacy")
        rules = [dict(previous=str(old), title="Development", root=str(main))]
        (base / "voice_project_roots.json").write_text(json.dumps(rules), encoding="utf-8")

        def rpc(method, args, timeout):
            if method == "project/list":
                return dict(data=[dict(id="legacy", name="old", roots=[dict(path=str(old))]),
                                  dict(id="new", name="GalaxySSI", roots=[dict(path=str(main))])])
            return self.rpc(method, args, timeout)

        self.fake._request = rpc
        self.catalog = self.call("list", catalog="", view="active")
        data = self.events[-1][1]
        row = next(r for r in data["entries"] if r["thread"] == self.thread["id"])
        self.assertEqual((row["project_ref"], row["folder"]), (data["projects"][1]["ref"], "GalaxySSI"))
        self.assertNotIn("branch_required", row)
        self.assertNotIn(str(old), str(row))
        submitted = []

        def window(op, thread, title, *, validate, goal, checkpoint, draft):
            self.assertEqual((op, thread), ("send", self.thread["id"]))
            validate()
            if self.thread["cwd"] == str(old):
                self.thread.update(cwd=str(main), name="Renamed")
                return "busy"
            checkpoint()
            submitted.append(goal)
            self.thread["turns"].append(dict(id="native", status="completed", items=[
                dict(type="userMessage", content=[dict(type="text", text=goal)]),
                dict(type="agentMessage", text="verified")]))
            return "invoked"

        self.native_setup(window)
        prompt = "  \u63d0\u4ea4\u65b0\u7684PR\n"
        with patch("remote_codex_composer.time.sleep"), patch("codex_voice_project.project_directory",
                side_effect=AssertionError("native submission must not open a checkout")):
            self.call("history")
            self.call("send", text=prompt, receipt=True)
            self.assertEqual([op for op, _ in self.events[-4:]], ["received", "queued", "running", "done"])
            self.call("history")
        self.assertEqual(submitted, [prompt])
        self.assertFalse(old.exists())
        self.assertFalse(set(self.fake.log) & {"thread/start", "thread/resume", "turn/start"})
        with closing(sqlite3.connect(base / "synthetic.sqlite")) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM voice_receipt_targets").fetchone()[0], 0)

    def test_moved_thread_preserves_explicit_native_project_with_no_registered_root(self):
        base = Path(self.thread["cwd"])
        old, main = base / "old", base / "GalaxySSI"
        self.thread.update(cwd=str(old), name="Development #1")
        # The same retired Windows folder may be stored with an extended-length prefix.
        self.other.update(cwd=("\\\\?\\" if os.name == "nt" else "") + str(old), name="Development #5")
        (base / "voice_project_roots.json").write_text(json.dumps([
            dict(previous=str(old), title="Development", root=str(main))]), encoding="utf-8")
        home = Path(self.fake.env["CODEX_HOME"])
        home.mkdir()
        (home / ".codex-global-state.json").write_text(json.dumps({
            "thread-project-assignments": {row["id"]: dict(projectKind="local", projectId="current")
                                           for row in (self.thread, self.other)}
        }), encoding="utf-8")

        def rpc(method, args, timeout):
            if method == "project/list":
                return dict(data=[dict(id="current", name="GalaxySSI", roots=[])])
            return self.rpc(method, args, timeout)

        self.fake._request = rpc
        self.catalog = self.call("list", catalog="", view="active")
        data = self.events[-1][1]
        self.assertEqual({row["thread"] for row in data["entries"]}, {self.thread["id"], self.other["id"]})
        for row in data["entries"]:
            self.assertEqual(row["project_ref"], data["projects"][0]["ref"])
            self.assertEqual(row["folder"], "GalaxySSI")
            self.assertNotIn("branch_required", row)

    def test_native_thread_needs_no_mapping_but_revalidates_the_original_identity(self):
        self.thread["cwd"] = str(Path(self.thread["cwd"]) / "missing")
        self.catalog = self.call("list", catalog="")
        attempts = []

        def window(op, thread, title, **kw):
            attempts.append(thread)
            self.thread["createdAt"] += 1
            kw["validate"]()
            self.fail("thread identity changed before clicking send")

        self.native_setup(window)
        with self.assertRaisesRegex(ProjectStop, "native_target"):
            self.call("send", text="test", receipt=True)
        self.assertEqual(attempts, [self.thread["id"]])
        with self.assertRaisesRegex(ProjectStop, "native_target"):
            self.call("send", text="different")
        self.assertEqual(len(attempts), 1)
        self.assertFalse(set(self.fake.log) & {"thread/start", "thread/resume", "turn/start"})

    def test_relocated_thread_resumes_natively_without_a_branch_prompt_or_cwd_override(self):
        base = Path(self.thread["cwd"])
        old, main, work = base / "old", base / "repo", base / "work"
        old.mkdir()
        self.thread.update(name="Development #1", cwd=str(old), gitInfo={"branch": "master"})
        rules = [{"previous": str(old), "title": "Development", "root": str(main)}]
        (base / "voice_project_roots.json").write_text(json.dumps(rules), encoding="utf-8")
        checkouts = {directory(str(p)): Checkout(str(main), str(p), branch)
                     for p, branch in [(main, "main"), (work, "feature")]}
        with patch("voice_project_roots._worktrees", return_value=checkouts):
            self.catalog = self.call("list", catalog="", view="active")
        row = next(r for r in self.events[-1][1]["entries"] if r["thread"] == self.thread["id"])
        self.assertNotIn("branch_required", row)
        self.assertIsNone(row["branch"])
        self.assertIn("branch", row)  # The relocation rule matched.
        resumes = []
        def rpc(method, params, timeout):
            if method == "thread/resume":
                resumes.append(params)
                return {"thread": self.thread, "cwd": str(old)}
            return self.rpc(method, params, timeout)
        self.fake._request = rpc
        self.fake.resume = ProjectServer.resume.__get__(self.fake)
        self.fake._resume_checked = ProjectServer._resume_checked.__get__(self.fake)
        prompt = "  \u63d0\u4ea4\u65b0\u7684PR\n"
        with patch("voice_project_roots.ProjectRoots.selected", side_effect=AssertionError):
            self.call("send", text=prompt)
        self.assertEqual(resumes, [{"threadId": self.thread["id"], "excludeTurns": True}])
        self.assertEqual(self.fake.last_turn["threadId"], self.thread["id"])
        self.assertEqual(self.fake.last_turn["input"], [{"type": "text", "text": prompt}])
        self.assertNotIn("cwd", self.fake.last_turn)
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertNotIn("thread/start", self.fake.log)
        self.assertEqual(self.events[-1][0], "done")

    def test_obsolete_branch_selection_cannot_redirect_an_existing_thread(self):
        with self.assertRaisesRegex(ProjectStop, "project_invalid"):
            self.call("branches", page=1)
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            self.call("send", text="continue", branch_ref="legacy-ref")
        self.assertNotIn("thread/resume", self.fake.log)
        self.assertNotIn("turn/start", self.fake.log)

    def test_stale_catalog_revoked_grant_and_archive_cannot_submit(self):
        for kw in ({"catalog": "wrong"}, {"owner": "other"}, {"active": lambda: False},
                   {"thread": self.archive["id"]}, {"thread": str(uuid.uuid4())}):
            with self.assertRaises(ProjectStop):
                self.call("send", text="x", **kw)
        self.assertNotIn("turn/start", self.fake.log)

    def test_delta_is_scoped_to_confirmed_thread_and_turn(self):
        chat = self.client.catalogs[("phone", "grant", self.sid)][1][0]
        stream = ReplyStream(chat, self.emit)
        self.addCleanup(stream.close)
        data = dict(threadId=chat.thread, turnId="abc", itemId="item", delta="first")
        stream.delta(data)
        stream.checkpoint({"turn": "abc"})
        stream.delta(dict(data, threadId="other"))
        stream.delta(dict(data, turnId="other"))
        stream.delta(data)
        stream.delta(dict(data, delta=" part"))
        stream.flush()
        self.assertEqual(self.events[-1], ("stream", dict(text="first part", version=1, turn_id="abc")))

    def test_catalog_pages_with_two_equal_titles_use_distinct_ids(self):
        self.call("list", offset=1)
        self.assertEqual(self.events[-1][1]["total"], 3)
        self.assertEqual(len(self.events[-1][1]["entries"]), 2)
        self.call("history")
        revision = self.events[-1][1]["revision"]
        self.call("history", revision=revision)
        self.assertTrue(self.events[-1][1]["unchanged"])

    def test_bridge_pins_full_pairing_on_dispatch_and_on_return(self):
        import mqtt_bridge as bridge
        from pairing_access import grant_for_executor
        from link_protocol import make_envelope, new_link_secret
        peer = dict(client_route_id="phone", identity_fingerprint="a"*64, local_identity_fingerprint="b"*64,
                    signal_name="test-phone", link_secret=new_link_secret(), access=grant_for_executor(False))
        wire = {"_client_route_id": "phone"}
        payload = dict(type="codex_remote", session_id=self.sid, request_id=uuid.uuid4().hex,
                       op="list", client_route_id="phone", desktop_id="desktop")
        envelope = make_envelope(payload, source_id="phone", target_id="desktop")

        def dispatch():
            bridge._dispatch_application_payload(None, peer, wire, envelope, payload, [])

        with (patch.object(bridge, "get_client", return_value=peer),
              patch.object(bridge, "desktop_id", return_value="desktop"),
              patch("remote_codex.remote.receive") as receive,
              patch.object(bridge, "_publish_to_registered_client") as publish,
              patch.object(bridge, "_topics_for_client")):
            dispatch()
            receive.assert_not_called()
            peer["access"] = grant_for_executor(True)
            envelope["sent_at"] -= 200000
            dispatch()
            receive.assert_not_called()
            envelope["sent_at"] += 200000
            dispatch()
            receive.assert_called_once()
            route, _, _, send, active = receive.call_args.args
            self.assertTrue(active())
            self.assertEqual("phone", route)
            event = dict(type="codex_remote_event", client_route_id="phone", op="list")
            send(event)
            publish.assert_called_once()
            self.assertFalse(publish.call_args.kwargs["durable"])
            peer["identity_fingerprint"] = "c"*64
            self.assertFalse(active())
            send(event)
            publish.assert_called_once()

    def test_queue_wait_does_not_create_a_new_thread(self):
        self.thread["status"] = {"type": "active"}
        def release(op, **fields):
            self.emit(op, **fields)
            if op == "queued":
                self.thread["status"] = {"type": "idle"}

        self.client.handle("phone", "grant", dict(op="send", session_id=self.sid, request_id=uuid.uuid4().hex,
            thread=self.thread["id"], catalog=self.catalog, text="follow up"), release, lambda: True)
        self.assertEqual([kind for kind, _ in self.events], ["list", "queued", "running", "done"])
        self.assertEqual(self.fake.log.count("turn/start"), 1)
        self.assertNotIn("thread/start", self.fake.log)

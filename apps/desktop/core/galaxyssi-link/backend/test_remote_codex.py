"""Only synthetic conversations. No installed Codex, network or phone required."""
from contextlib import nullcontext
import json
import sqlite3
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

from codex_voice_project import ProjectServer, ProjectStop
from remote_codex import RemoteCodex, ReplyStream
from remote_codex_content import thread_state
from remote_codex_native import display_title, native_turns
from voice_project_catalog import Conversation
from voice_project_roots import Checkout, directory
from test_voice_projects import ProjectFixture
from voice_project_bindings import VoiceProjects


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
            self.assertEqual(args["itemsView"], "full")
            return {"data": self.thread["turns"][::-1], "nextCursor": "earlier"}
        return self.request(method, args, timeout)

    def emit(self, op, **fields):
        self.events.append((op, fields))

    def call(self, op, *, owner="grant", active=lambda: True, **kw):
        request = dict(op=op, session_id=self.sid, request_id=uuid.uuid4().hex,
                       thread=self.thread["id"], catalog=getattr(self, "catalog", ""))
        request.update(kw)
        self.client.handle("phone", owner, request, self.emit, active)
        return request["request_id"]

    def test_list_does_not_resume_or_expose_previews(self):
        rows = self.events[-1][1]["entries"]
        self.assertEqual(len(rows), 3)
        self.assertEqual(sum(r["archived"] for r in rows), 1)
        self.assertEqual(len({r["thread"] for r in rows}), 3)
        self.assertNotIn("preview", str(rows))
        self.assertNotIn("old private content", str(rows))
        self.assertNotIn("thread/resume", self.fake.log)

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

    @patch("remote_codex_native._has_writer", return_value=True)
    def test_async_questions_are_scoped_to_current_turn_until_all_answered(self, _writer):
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
        self.assertEqual(resumes, [{"threadId": self.thread["id"]}])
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

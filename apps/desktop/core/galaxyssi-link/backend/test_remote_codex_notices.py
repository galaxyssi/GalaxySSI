"""Synthetic native metadata and phone routes only. No Codex process, UI or network."""
from contextlib import nullcontext
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import uuid

from remote_codex_dot import dot_notice_text, dot_signal
from remote_codex_native import notice_text, notice_excerpt, notice_task
from remote_codex_notices import NoticeHub, Observation, Subscription, observations


class NoticeTests(unittest.TestCase):
    def setUp(self):
        self.thread = str(uuid.uuid4())
        self.peer = Subscription("pair", 1000)

    def step(self, state, t, turn="turn", questions=(), finished=0):
        value = Observation(turn, state, "Project", frozenset(questions), finished)
        self.peer.observe({self.thread: value}, t)
        return list(self.peer.due(t))

    def test_startup_is_quiet_and_fast_turn_does_not_need_a_running_poll(self):
        self.assertFalse(self.step("completed", 1000, finished=999))
        self.assertFalse(self.step("completed", 1005, finished=999))
        event, = self.step("completed", 1010, "new", finished=1009)
        self.assertEqual("completed", event["state"])
        self.peer.acknowledge(event["event_id"])
        self.assertFalse(self.step("completed", 1040, "new", finished=1009))
        self.assertFalse(self.step("failed", 1042, "failure", finished=1041))
        self.assertFalse(self.step("interrupted", 1044, "closed", finished=1043))

    def test_repeated_poll_partial_answer_second_question_and_clear(self):
        first, = self.step("input", 1001, questions=["A", "B"])
        self.peer.acknowledge(first["event_id"])
        self.assertFalse(self.step("input", 1002, questions=["B"]))
        second, = self.step("input", 1003, questions=["B", "C"])
        self.assertNotEqual(first["event_id"], second["event_id"])
        cleared, = self.step("running", 1004)
        self.assertEqual("clear", cleared["state"])
        approval, = self.step("approval", 1005)
        self.assertEqual("approval", approval["state"])
        completed, = self.step("completed", 1006, finished=1006)
        self.peer.acknowledge(approval["event_id"])
        self.assertGreater(completed["issued_ms"], approval["issued_ms"])
        self.assertEqual([completed], list(self.peer.due(1021)))
        self.peer.acknowledge(completed["event_id"])
        self.assertEqual([], list(self.peer.due(1055)))

    def test_retry_reuses_event_and_expires_without_an_ack(self):
        event, = self.step("completed", 1001, finished=1001)
        self.assertFalse(list(self.peer.due(1004)))
        self.assertEqual([event], list(self.peer.due(1014)))
        self.assertFalse(list(self.peer.due(2000)))

    def test_dot_distinguishes_unread_from_visible_completion_and_questions(self):
        def tick(sample, t):
            self.peer.observe_dot(sample, t)
            return [event["state"] for event in self.peer.due(t)]
        self.assertEqual([], tick((4, "closed"), 1))
        self.assertEqual([], tick(None, 2))
        self.assertEqual([], tick((4, "closed"), 3))
        self.assertEqual(["message"], tick((5, "closed"), 4))
        self.assertEqual(["clear"], tick((0, "assistant"), 5))
        self.assertEqual([], tick((0, "user"), 6))
        self.assertEqual(["input"], tick((0, "input"), 7))
        self.assertEqual(["clear"], tick((0, "running"), 8))
        self.assertEqual(["completed"], tick((0, "assistant"), 9))
        self.assertEqual([], tick((0, "assistant"), 10))

    def test_current_dot_question_survives_badges_and_switching_windows(self):
        self.peer.observe_dot((0, "input"), 1001)
        event, = self.peer.due(1001)
        self.assertEqual("input", event["state"])
        self.peer.acknowledge(event["event_id"])
        for sample in [(1, "input"), (1, "closed"), (2, "closed"), (0, "input")]:
            self.peer.observe_dot(sample, 1002)
            self.assertFalse(list(self.peer.due(1002)))
        self.peer.observe_dot((0, "running"), 1003)
        self.assertEqual(["clear"], [e["state"] for e in self.peer.due(1003)])

    def test_dot_signal_has_no_activation_or_body_read(self):
        with patch("remote_codex_dot._run", return_value=b'{"unread":2,"state":"closed"}') as probe:
            self.assertEqual((2, "closed"), dot_signal())
            script = probe.call_args.args[0]
            for unsafe in ("InvokePattern", "Start-Process", "message-body", "ValuePattern", "SetScrollPercent"):
                self.assertNotIn(unsafe, script)
            probe.return_value = b"unknown"
            self.assertIsNone(dot_signal())

    def test_retries_bound_to_subscriber_and_stopped_monitor_cannot_send(self):
        hub = NoticeHub()
        stop = threading.Event()
        hub.peers = {"a": self.peer, "b": Subscription("other", 1000)}
        bridge = Mock()
        hub.dispatch(bridge, {self.thread: Observation("1", "input")}, None, 1001, stop)
        send = bridge._publish_phone_payload
        self.assertEqual(2, send.call_count)
        first, second = send.call_args_list
        self.assertEqual("pair", first.kwargs["codex_recipient"])
        self.assertEqual("other", second.kwargs["codex_recipient"])
        self.assertFalse(first.kwargs["durable"])
        event = first.args[2]
        self.assertEqual(("a", "codex_remote_event", "notice"),
                         (event["client_route_id"], event["type"], event["op"]))
        hub.ack("a", "other", event["event_id"])
        hub.ack("b", "other", event["event_id"])
        self.assertTrue(self.peer.outbox)
        hub.ack("a", "pair", event["event_id"])
        hub.dispatch(bridge, {}, None, 1020, stop)
        self.assertEqual(3, send.call_count)
        self.assertEqual("b", send.call_args.args[2]["client_route_id"])
        stop.set()
        hub.dispatch(bridge, {}, None, 1100, stop)
        self.assertEqual(3, send.call_count)

    @patch("remote_codex_native._has_writer", return_value=True)
    def test_metadata_only_and_archived_internal_or_child_sessions_filtered(self, writer):
        with tempfile.TemporaryDirectory() as path:
            home = Path(path)
            db = home / "thread_history_1.sqlite"
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE thread_turns(thread_id,turn_id,status,started_at,completed_at,rollout_ordinal)")
            con.execute("CREATE TABLE thread_items(thread_id,turn_id,item_id,item_type,item_json,rollout_ordinal)")
            con.execute("INSERT INTO thread_turns VALUES(?, 't', 'inProgress', 1001, NULL, 1)", (self.thread,))
            question = json.dumps({"delivery": "async", "questions": [{"title": "private body"}]})
            con.execute("INSERT INTO thread_items VALUES(?, 't','ask','agentMessage',?,1)", (self.thread, question))
            con.commit()
            con.close()
            base = dict(id=self.thread, createdAt=900, status={"type": "notLoaded"}, source="vscode",
                        name="Title", preview="private preview", ephemeral=False)
            server = Mock()
            reader = SimpleNamespace(open=lambda: nullcontext(server))
            def observe(**fields):
                server._request.return_value = {"data": [dict(base, **fields)]}
                return observations(reader, home, 1000)
            live = observe()
            self.assertEqual("input", live[self.thread].state)
            self.assertNotIn("private", str(live))
            self.assertEqual("approval", observe(status={"activeFlags": ["waitingOnApproval"]})[self.thread].state)
            for change in (dict(parentThreadId="parent"), dict(archived=True), dict(ephemeral=True),
                           dict(originator="galaxyssi-worker"), dict(id=str(uuid.uuid4()))):
                self.assertFalse(observe(**change))
            writer.return_value = False
            self.assertFalse(observe())
            self.assertTrue(all(c.args[0] == "thread/list" for c in server._request.call_args_list))

    def test_bridge_requires_full_grant_for_watch_and_ack(self):
        import mqtt_bridge as bridge
        from pairing_access import grant_for_executor
        from link_protocol import make_envelope, new_link_secret
        peer = dict(client_route_id="phone", identity_fingerprint="a"*64, local_identity_fingerprint="b"*64,
                    signal_name="phone", link_secret=new_link_secret(), access=grant_for_executor(False))
        payload = dict(type="codex_remote", op="watch", client_route_id="phone", desktop_id="desktop")
        def dispatch():
            envelope = make_envelope(payload, source_id="phone", target_id="desktop")
            bridge._dispatch_application_payload(None, peer, {"_client_route_id": "phone"}, envelope, payload, [])
        with (patch.object(bridge, "get_client", return_value=peer), patch.object(bridge, "desktop_id", return_value="desktop"),
              patch("remote_codex_notices.notices") as hub, patch("remote_codex.remote.receive") as receive):
            dispatch()
            hub.watch.assert_not_called()
            peer["access"] = grant_for_executor(True)
            payload["notify_preview_v1"] = True
            dispatch()
            hub.watch.assert_called_once()
            self.assertTrue(hub.watch.call_args.kwargs["previews"])
            owner = hub.watch.call_args.args[2]
            payload.update(op="notice_ack", event_id="a"*32)
            dispatch()
            hub.ack.assert_called_once_with("phone", owner, "a"*32)
            receive.assert_not_called()


class PreviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.db = sqlite3.connect(self.home / "thread_history_1.sqlite")
        self.addCleanup(self.db.close)
        self.db.execute("CREATE TABLE thread_items(thread_id,turn_id,item_id,item_type,item_json,rollout_ordinal)")
        self.thread = str(uuid.uuid4())
        self.hub = NoticeHub()
        self.hub.peers["phone"] = Subscription("pair", 1000, previews=True)
        self.bridge = Mock()

    def add(self, kind, *, turn="A", thread=None, item="item", **fields):
        self.db.execute("INSERT INTO thread_items VALUES(?,?,?,?,?,?)",
                        (thread or self.thread, turn, item, kind, json.dumps(fields), self.db.total_changes))
        self.db.commit()

    def deliver(self, row=None, now=1002, dot=None):
        self.hub.dispatch(self.bridge, {self.thread: row} if row else {}, dot, now, self.hub.stop)
        return self.bridge._publish_phone_payload.call_args.args[2]

    def test_notifications_use_only_matching_task_and_public_final_reply(self):
        self.add("userMessage", content=[dict(type="localImage", path="private"),
                                        dict(type="text", text="Run **tests**")])
        self.add("agentMessage", phase="final_answer", text="**12 passed**, [details](file:///private)")
        self.add("agentMessage", phase="commentary", text="private progress")
        self.add("commandExecution", text="private command", output="private output")
        self.add("reasoning", text="private reasoning")
        self.add("agentMessage", phase="final_answer", text="private before", turn="previous")
        self.add("agentMessage", phase="final_answer", text="private other", thread=str(uuid.uuid4()))
        row = Observation("A", "completed", "Project", completed=1001, home=self.home)
        result = self.deliver(row)
        self.assertEqual(("Project", "Run tests", "12 passed, details"),
                         (result["title"], result["task"], result["detail"]))
        self.assertNotIn("private", str(result))
        self.add("agentMessage", phase="final_answer", text="a subsequent edit")
        self.assertEqual(result, self.deliver(row, now=1017))

    def test_question_preview_excludes_answers_and_already_answered_parts(self):
        self.add("agentMessage", delivery="async", item="ask",
                 questions=[dict(title="Already answered"), dict(title="Which branch?")])
        self.add("userMessage", content=[dict(type="text", text="<send_user_message_question_reply>secret")])
        packet = self.deliver(Observation("A", "input", "Build", frozenset({("ask", 1)}), home=self.home))
        self.assertEqual("Which branch?", packet["detail"])
        self.assertNotIn("task", packet)
        self.assertNotIn("Already answered", str(packet))

    def test_approval_is_not_a_raw_command_or_an_invented_summary(self):
        self.add("userMessage", content=[dict(type="text", text="Compile app")])
        self.add("commandExecution", status="pendingApproval", command="sensitive command",
                 justification="Allow access to the build folder?")
        packet = self.deliver(Observation("A", "approval", "Build", home=self.home))
        self.assertEqual("Allow access to the build folder?", packet["detail"])
        self.assertNotIn("sensitive", str(packet))
        self.add("agentMessage", phase="commentary", text="I will compile")
        self.add("agentMessage", phase="final_answer", text="old answer", turn="before")
        self.assertEqual({"task": "Compile app"}, notice_text(self.home, self.thread, "A", "completed", ()))

    @patch("remote_codex_notices.notice_text")
    def test_no_content_lookup_for_legacy_phones_and_startup_history(self, reader):
        self.hub.dispatch(self.bridge, {self.thread: Observation("A", "completed", completed=999,
                         home=self.home)}, None, 1001, self.hub.stop)
        self.hub.peers["phone"] = Subscription("pair", 1000)
        result = self.deliver(Observation("B", "completed", completed=1001, home=self.home))
        self.assertNotIn("detail", result)
        reader.assert_not_called()

    @patch("remote_codex_notices.dot_notice_text", return_value="**Done**")
    def test_dot_only_reads_mounted_reply_not_badge_or_draft(self, read):
        self.hub.dispatch(self.bridge, {}, (1, "closed"), 1001, self.hub.stop)
        badge = self.deliver(dot=(2, "closed"))
        self.assertEqual(2, badge["dot_unread"])
        self.assertNotIn("detail", badge)
        read.assert_not_called()
        self.deliver(dot=(0, "running"), now=1003)
        answer = self.deliver(dot=(0, "assistant"), now=1004)
        self.assertEqual("Done", answer["detail"])
        read.assert_called_once()

    @patch("remote_codex_dot._run")
    def test_dot_reader_cannot_activate_scroll_or_take_the_users_words(self, run):
        run.return_value = b'[{"role":"user","text":"private"},{"role":"assistant","text":"visible"}]'
        self.assertEqual("visible", dot_notice_text())
        script = run.call_args.args[0]
        for action in ("InvokePattern", "SetScrollPercent", "Start-Process", "SetFocus"):
            self.assertNotIn(action, script)
        run.return_value = b"closed"
        self.assertEqual("", dot_notice_text())
        self.assertEqual(2, run.call_count)

    def test_brief_excerpt_and_no_internal_envelopes(self):
        self.assertEqual("", notice_excerpt("<environment_context>test"))
        self.assertEqual("Summary All done", notice_excerpt("## Summary\n~~~\nprivate\n~~~\nAll done"))
        self.assertEqual(480, len(notice_excerpt("a" * 500)))

    def test_unnamed_thread_uses_sidebar_not_generic_followup(self):
        self.add("userMessage", content=[dict(type="text", text="Continue")])
        self.add("agentMessage", text="Build passed.")
        result = self.deliver(Observation("A", "completed", completed=1001, home=self.home,
                                          sidebar_title="GalaxySSI project"))
        self.assertEqual("GalaxySSI project", result["title"])
        self.assertEqual("Continue", result["task"])
        self.assertEqual("Build passed.", result["detail"])

    def test_attachment_and_voice_envelopes_contribute_only_explicit_task(self):
        self.assertEqual("Describe", notice_task("# Files mentioned by the user:\nprivate\n## My request:\nDescribe"))
        self.assertEqual("", notice_task("# Files pasted by the user:\nprivate"))
        self.assertEqual("Check", notice_task("<realtime_delegation>\n<input>Check</input>\n"
                                              "<transcript_delta>private</transcript_delta></realtime_delegation>"))
        self.assertEqual("", notice_task("<realtime_delegation><source>transcript_tail_flush</source>"
                                        "<input>private</input></realtime_delegation>"))

"""Synthetic App Server contract coverage. Never reads the signed-in profile."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
import hashlib
import json
import sqlite3
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import uuid

from codex_voice_project import NativeThread, Project, ProjectServer, ProjectStop, continue_project, verified_reply
from desktop_native_tools import (DesktopNativeToolRegistry, HOST_FILE_SEARCH, HOST_FILE_RETURN,
                                  TOOL_VERSION, VOICE_PROJECT, canonical_input_sha256)
from voice_project_bindings import VoiceOwner, VoiceProjects


class ProjectFixture:
    def __init__(self, root):
        self.thread = {"id": str(uuid.uuid4()), "source": "vscode", "createdAt": 10, "cwd": str(root),
                       "name": "Project", "preview": "DO NOT RETURN", "ephemeral": False,
                       "status": {"type": "idle"}, "turns": [
                           {"id": "original", "status": "completed",
                            "items": [{"type": "agentMessage", "text": "old private content"}]}]}
        self.finished = threading.Event()
        self.denied = threading.Event()
        self.log = []
        self.enter = threading.Event()
        self.release = threading.Event()
        self.release.set()
        self.alias = False
        self.lost = False
        self.steps = []

    def _request(self, method, params, timeout):
        self.log.append(method)
        if method == "thread/list":
            return {"data": [self.thread, dict(self.thread, ephemeral=True), dict(self.thread, source="exec")]}
        if params["threadId"] != self.thread["id"]:
            raise AssertionError("wrong thread")
        if method == "thread/read":
            return {"thread": self.thread}
        if method == "thread/turns/list":
            assert params["limit"] == 1 and params["sortDirection"] == "desc" and params["itemsView"] == "summary"
            return {"data": self.thread["turns"][-1:]}
        if method == "turn/start":
            self.last_turn = params
            self.enter.set()
            if not self.release.wait(3):
                raise AssertionError("not released")
            if self.lost:
                raise TimeoutError()
            if self.alias:
                return {"turn": self.thread["turns"][0]}
            turn = {"id": uuid.uuid4().hex, "status": "completed", "items": [
                {"type": "userMessage", "content": params["input"], "clientId": params["clientUserMessageId"]},
                *self.steps,
                {"type": "agentMessage", "phase": "commentary", "text": "working"},
                {"type": "agentMessage", "phase": "final_answer", "text": "reviewed result"}]}
            self.thread["turns"].append(turn)
            self.finished.set()
            return {"turn": turn}
        if method in ("thread/unsubscribe", "turn/interrupt"):
            return {}
        raise AssertionError(method)

    def resume(self, project):
        self.log.append("thread/resume")


class TestVoiceProjects(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.server = ProjectFixture(self.root)
        self.chat = "synthetic-chat"
        self.owner = VoiceOwner("mobile", "pair:grant", hashlib.sha256(self.chat.encode()).hexdigest())
        self.phones = {self.owner: "Test device"}
        self.db = self.root / "test.db"
        self.registry = VoiceProjects(self.db, phones=lambda: self.phones, server=lambda: nullcontext(self.server))
        self.proposal = "a" * 32
        self.goal = "Continue the fix and run tests"

    def bind(self, documents=False, alias=""):
        menu = self.registry.choices()
        self.assertEqual(len(menu["projects"]), 1)
        self.assertNotIn("DO NOT RETURN", json.dumps(menu))
        self.assertNotIn("old private", json.dumps(menu))
        self.registry.bind(menu["phones"][0]["choice"], menu["projects"][0]["choice"], documents=documents,
                           alias=alias)
        return self.registry.ticket(self.owner, self.proposal, self.goal)

    def run_task(self, ticket, **overrides):
        args = dict(route=self.owner.route, pairing=self.owner.pairing, conversation=self.chat, ticket=ticket,
                    proposal=self.proposal, goal=self.goal, active=lambda: True, started=lambda: None)
        return self.registry.execute(**{**args, **overrides})

    def test_native_ticket_cannot_be_used_to_resume_or_start_a_server_turn(self):
        target = NativeThread(self.server.thread["id"], self.server.thread["createdAt"])
        ticket = self.registry.continuation_ticket(self.owner, self.proposal, self.goal, target)
        with self.assertRaisesRegex(ProjectStop, "project_invalid"):
            self.run_task(ticket)
        self.assertFalse(self.server.log)

    def test_legacy_link_migration_retains_pin_and_document_scope(self):
        p = Project.identify(self.server.thread)
        db = sqlite3.connect(self.db)
        db.executescript("""CREATE TABLE projects(id TEXT PRIMARY KEY,route TEXT,pairing TEXT,chat TEXT,
            phone TEXT,thread TEXT UNIQUE,cwd TEXT,directory_id TEXT,created INTEGER,title TEXT,
            UNIQUE(route,pairing,chat));
            CREATE TABLE document_access(project TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE);
            INSERT INTO document_access VALUES ('old');""")
        db.execute("INSERT INTO projects VALUES(?,?,?,?,?,?,?,?,?,?)", ("old", self.owner.route,
                   self.owner.pairing, self.owner.chat, "Phone", p.thread, p.cwd, p.directory_id, p.created, "Old"))
        db.commit()
        db.close()
        self.assertEqual(p, self.registry.pinned("old", self.owner.pairing))
        self.assertEqual("old", self.registry.document_access(self.owner))
        self.server.thread["id"] = str(uuid.uuid4())
        with self.assertRaisesRegex(ProjectStop, "project_documents_in_use"):
            self.bind(documents=True)
        self.bind(alias="new")
        self.assertEqual(2, len(self.registry.targets(self.owner)))
        self.assertEqual("old", self.registry.document_access(self.owner))

    def test_two_links_in_one_phone_chat_require_exact_target_and_never_start_another_thread(self):
        self.server.thread["name"] = "GalaxySSI项目开发#1"
        self.bind(alias="安卓版")
        first = self.registry.select(self.owner, "第一号")
        self.server.thread.update(id=str(uuid.uuid4()), name="GalaxySSI项目开发#2")
        with self.assertRaisesRegex(ProjectStop, "project_alias"):
            self.bind(alias="安卓版")
        self.assertIsNone(self.bind(alias="电脑版"))
        with self.assertRaisesRegex(ProjectStop, "project_ambiguous"):
            self.registry.select(self.owner, "")
        with self.assertRaisesRegex(ProjectStop, "project_not_linked"):
            self.registry.select(self.owner, "第三号", focus=first["key"])
        self.assertEqual(first, self.registry.select(self.owner, "", focus=first["key"]))
        chosen = self.registry.select(self.owner, "二号")
        self.assertEqual(chosen, self.registry.select(self.owner, "电脑版"))
        self.assertEqual(chosen, self.registry.select(self.owner, "Galaxy SSI 项目开发 2号"))
        self.assertEqual([], self.registry.targets(VoiceOwner("mobile", self.owner.pairing, "other")))
        self.proposal = "b" * 32
        self.server.log.clear()
        self.run_task(self.registry.ticket(self.owner, self.proposal, self.goal, key=chosen["key"]))
        self.assertEqual(1, self.server.log.count("thread/resume"))
        self.assertEqual(1, self.server.log.count("turn/start"))
        self.assertEqual("workspaceWrite", self.server.last_turn["sandboxPolicy"]["type"])
        self.assertNotIn("thread/start", self.server.log)
        self.server.log.clear()
        self.server.thread["status"] = {"type": "notLoaded"}
        snapshot = self.registry.latest(self.owner, chosen["key"])
        self.assertEqual(["thread/read", "thread/turns/list"], self.server.log)
        self.assertEqual("notLoaded", snapshot["server_state"])
        self.assertEqual("last_saved_only", snapshot["activity_evidence"])
        self.assertEqual("reviewed result", snapshot["last_reply"])
        self.assertNotIn(self.goal, json.dumps(snapshot))
        self.registry.revoke(chosen["key"])
        with self.assertRaisesRegex(ProjectStop, "project_not_linked"):
            self.registry.select(self.owner, "", focus=chosen["key"])

    def test_binding_survives_restart_but_tickets_do_not(self):
        ticket = self.bind()
        reopened = VoiceProjects(self.db)
        self.assertEqual(reopened.bindings(), self.registry.bindings())
        self.assertEqual(reopened.tickets, {})
        self.assertNotIn(ticket, self.db.read_bytes().decode("latin-1"))
        self.assertNotIn(self.goal, self.db.read_bytes().decode("latin-1"))
        self.assertIsNone(reopened.ticket(VoiceOwner("mobile", "replaced", self.owner.chat), self.proposal, self.goal))
        self.assertIsNone(reopened.ticket(VoiceOwner("mobile", self.owner.pairing, "other"), self.proposal, self.goal))

    def test_document_grant_is_separate_persistent_and_pins_directory_identity(self):
        folder = self.root / "project"
        folder.mkdir()
        self.server.thread["cwd"] = str(folder)
        self.bind()
        self.assertIsNone(self.registry.document_access(self.owner))
        self.registry.revoke(self.registry.bindings()[0]["id"])
        self.bind(documents=True)
        key = self.registry.document_access(self.owner)
        self.assertTrue(key)
        self.assertEqual(folder, VoiceProjects(self.db).document_access(self.owner, key))
        self.assertIsNone(self.registry.document_access(VoiceOwner("mobile", "new", self.owner.chat), key))
        self.assertIsNone(self.registry.document_access(VoiceOwner("mobile", self.owner.pairing, "other"), key))
        folder.rename(self.root / "other")
        folder.mkdir()
        with self.assertRaisesRegex(ProjectStop, "project_changed"):
            self.registry.document_access(self.owner, key)

    def test_only_exact_project_can_open_an_approved_selection(self):
        folder = self.root / "project"
        folder.mkdir()
        self.server.thread["cwd"] = str(folder)
        (folder / "Quote.pdf").write_bytes(b"fixture only")
        (folder / "Quote.txt").write_text("unrelated", encoding="utf8")
        (self.root / "Quote.pdf").write_bytes(b"not in scope")
        self.bind(documents=True)
        access = self.registry.document_access(self.owner)
        tools = DesktopNativeToolRegistry(state_root=self.root / "state", workspace_root=self.root / "work",
                                          known_roots={"downloads": self.root})
        sent = []

        def invoke(tool, args, grant=access):
            key = uuid.uuid4().hex
            review = dict(decision="approved", policy="foreground_document_once", tool_id=tool,
                          tool_version=TOOL_VERSION, expires_at=9_999_999_999_999, project_documents_v1=grant,
                          arguments_sha256=canonical_input_sha256(args))
            return tools.invoke(tool, args, dict(link_task_scope="owner", task_id="rtvoice-test", invocation_id=key,
                caller_id="phone", confirmation=review, idempotency_key=key, owner_active=lambda: True,
                resolve_documents=lambda: self.registry.document_access(self.owner, grant),
                send_document=lambda doc, stop: not stop() and sent.append(doc.transport_bytes) is None))

        args = dict(root="project", query="Quote", extensions=["pdf"])
        for extensions in ([], ["txt"], ["pdf", "py"]):
            self.assertEqual(invoke(HOST_FILE_SEARCH, dict(args, extensions=extensions))["error"]["code"],
                             "project_format_required")
        results = invoke(HOST_FILE_SEARCH, args)["output"]["files"]
        self.assertEqual(["Quote.pdf"], [row["relative_path"] for row in results])
        self.assertNotIn(str(folder), str(results))
        def chosen(row):
            return dict(root="project", **{key: row[key] for key in ("relative_path", "size_bytes", "candidate_id")})

        self.registry.revoke(access)
        self.bind(documents=True)
        new_key = self.registry.document_access(self.owner)
        self.assertNotEqual(access, new_key)
        self.assertEqual(invoke(HOST_FILE_RETURN, chosen(results[0]))["error"]["code"], "project_documents_unavailable")
        self.assertEqual(invoke(HOST_FILE_RETURN, chosen(results[0]), new_key)["error"]["code"], "document_unavailable")
        self.assertFalse(sent)
        current = invoke(HOST_FILE_SEARCH, args, new_key)["output"]["files"][0]
        self.assertEqual(invoke(HOST_FILE_RETURN, chosen(current), new_key)["output"]["transfer"], "queued")
        self.assertEqual(sent, [b"fixture only"])

    def test_lost_call_and_changed_target_are_not_bound(self):
        menu = self.registry.choices()
        self.phones.clear()
        with self.assertRaisesRegex(ProjectStop, "project_no_phone"):
            self.registry.bind(menu["phones"][0]["choice"], menu["projects"][0]["choice"])
        self.assertFalse(self.registry.bindings())

    def test_grant_does_not_follow_new_chat_task_or_pairing(self):
        ticket = self.bind()
        for change in (dict(route="other"), dict(pairing="new"), dict(conversation="different"),
                       dict(proposal="b"*32), dict(goal="different")):
            with self.assertRaisesRegex(ProjectStop, "project_stale"):
                self.run_task(ticket, **change)
        self.assertEqual("reviewed result", self.run_task(ticket))
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            self.run_task(ticket)
        self.assertEqual(1, self.server.log.count("turn/start"))
        self.assertNotIn("thread/start", self.server.log)
        self.assertEqual("thread/unsubscribe", self.server.log[-1])

    def test_same_thread_never_gets_two_overlapping_turns(self):
        first = self.bind()
        second = self.registry.ticket(self.owner, "b"*32, self.goal)
        self.server.release.clear()
        reasons = []
        heads = []
        resume = self.server.resume

        def capture(project):
            heads.append(self.registry.bindings()[0]["state"])
            resume(project)

        self.server.resume = capture
        with ThreadPoolExecutor(max_workers=2) as pool:
            a = pool.submit(self.run_task, first)
            self.assertTrue(self.server.enter.wait(2))
            b = pool.submit(self.run_task, second, proposal="b"*32, waiting=reasons.append)
            try:
                with self.registry.changed:
                    self.assertTrue(self.registry.changed.wait_for(lambda: bool(reasons), timeout=1))
                    self.assertEqual(2, self.registry.bindings()[0]["pending"])
                self.assertEqual(1, self.server.log.count("turn/start"))
            finally:
                self.server.release.set()
            self.assertEqual("reviewed result", a.result(3))
            self.assertEqual("reviewed result", b.result(3))
        self.assertEqual(["ahead"], reasons)
        self.assertEqual(["queued", "queued"], heads)
        self.assertLess(self.server.log.index("thread/unsubscribe"),
                        len(self.server.log) - 1 - self.server.log[::-1].index("thread/resume"))

    def test_revoke_while_waiting_for_owner(self):
        ticket = self.bind()
        reasons = []
        self.server.thread["status"]["type"] = "active"
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(self.run_task, ticket, waiting=reasons.append)
            with self.registry.changed:
                self.assertTrue(self.registry.changed.wait_for(
                    lambda: self.registry.bindings()[0]["state"] == "waiting", timeout=1))
                self.registry.revoke(self.registry.bindings()[0]["id"])
            with self.assertRaisesRegex(ProjectStop, "project_stopped"):
                result.result(3)
        self.assertEqual(["active"], reasons)
        self.assertNotIn("turn/start", self.server.log)

    def test_unconfirmed_submission_cannot_retry_or_interrupt_someone_elses_turn(self):
        for name in ("lost", "alias"):
            setattr(self.server, name, True)
            with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
                continue_project(self.server, Project.identify(self.server.thread), self.goal, lambda: None, lambda: None)
            self.assertEqual(1, self.server.log.count("turn/start"))
            self.assertNotIn("turn/interrupt", self.server.log)
            self.assertNotIn("thread/start", self.server.log)
            self.server.log.clear()
            setattr(self.server, name, False)

    def test_lost_ack_can_only_be_recovered_by_client_message_id(self):
        for mode in ("exact", "missing-id", "same-words", "read-timeout"):
            with self.subTest(mode=mode):
                server = ProjectFixture(self.root)
                request = server._request
                read_timeouts = []

                def unreliable(method, params, timeout):
                    response = request(method, params, timeout)
                    if method == "turn/start" and mode != "read-timeout":
                        user = response["turn"]["items"][0]
                        if mode == "missing-id":
                            user.pop("clientId")
                        elif mode == "same-words":
                            user["clientId"] = uuid.uuid4().hex
                        raise TimeoutError()
                    if (mode == "read-timeout" and method == "thread/read" and server.enter.is_set()
                            and not read_timeouts):
                        read_timeouts.append(1)
                        server.finished.set()
                        raise TimeoutError()
                    return response

                server._request = unreliable
                invoke = lambda: continue_project(server, Project.identify(server.thread), self.goal,
                                                  lambda: None, lambda: None)
                if mode in ("exact", "read-timeout"):
                    self.assertEqual("reviewed result", invoke())
                else:
                    with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
                        invoke()
                self.assertEqual(1, server.log.count("turn/start"))
                self.assertNotIn("turn/interrupt", server.log)

    def test_stop_requires_both_the_new_message_id_and_interrupted_readback(self):
        for mode in ("own", "alias", "no-proof", "ack-only"):
            with self.subTest(mode=mode):
                server = ProjectFixture(self.root)
                request = server._request

                def controlled(method, params, timeout):
                    response = request(method, params, timeout)
                    if method == "turn/start":
                        turn = response["turn"]
                        turn["status"] = "inProgress"
                        if mode == "alias":
                            turn["items"][0]["clientId"] = uuid.uuid4().hex
                        if mode == "no-proof":
                            turn["items"][0].pop("clientId")
                    if method == "turn/interrupt" and mode != "ack-only":
                        server.thread["turns"][-1]["status"] = "interrupted"
                    return response

                def authorize():
                    if server.enter.is_set():
                        raise ProjectStop("project_stopped")

                server._request = controlled
                expected = "project_interrupted" if mode == "own" else "project_unconfirmed"
                with self.assertRaisesRegex(ProjectStop, expected):
                    continue_project(server, Project.identify(server.thread), self.goal, authorize, lambda: None)
                self.assertEqual(int(mode in ("own", "ack-only")), server.log.count("turn/interrupt"))
                self.assertEqual(1, server.log.count("turn/start"))

    def test_mixed_input_or_different_project_fails_closed(self):
        self.run_task(self.bind())
        turn = self.server.thread["turns"][-1]
        user = turn["items"][0]
        for key in ("other", user["clientId"]):
            if key == user["clientId"]:
                turn["items"].append(user)
            with self.assertRaisesRegex(ProjectStop, "project_unconfirmed"):
                verified_reply(self.server.thread, {"original"}, turn["id"], key, self.goal)
        project = Project.identify(self.server.thread)
        self.server.thread["createdAt"] += 1
        with self.assertRaisesRegex(ProjectStop, "project_changed"):
            project.read(self.server._request)

    def test_policy_must_be_observed_before_any_turn(self):
        server = ProjectServer("not-actually-started", {})
        with patch.object(server, "_request", side_effect=[
            {"config": {}}, {"thread": self.server.thread, "cwd": str(self.root),
                             "approvalPolicy": "never", "sandbox": {"type": "dangerFullAccess"}}]):
            with self.assertRaisesRegex(ProjectStop, "project_policy"):
                server.resume(Project.identify(self.server.thread))

    def test_local_permission_mode_only_by_desktop_grant_and_no_approval_overrides(self):
        menu = self.registry.choices()
        self.registry.bind(menu["phones"][0]["choice"], menu["projects"][0]["choice"], local_access=True)
        row, = self.registry.bindings()
        self.assertTrue(row["local_access"])
        ticket = self.registry.ticket(self.owner, self.proposal, self.goal)
        self.server.local_access = True
        with patch.object(self.registry, "server", return_value=nullcontext(self.server)) as factory:
            self.run_task(ticket)
            factory.assert_called_once_with(local_access=True)
            self.assertEqual({"threadId", "clientUserMessageId", "input"}, set(self.server.last_turn))
            self.assertEqual(self.goal, self.server.last_turn["input"][0]["text"])
        server = ProjectServer("not-actually-started", {}, local_access=True)
        self.assertEqual([], server._startup_config())
        with patch.object(server, "_request", return_value={"thread": self.server.thread,
                          "cwd": str(self.root)}) as rpc:
            server.resume(Project.identify(self.server.thread))
            method, params, _ = rpc.call_args.args
            self.assertEqual("thread/resume", method)
            self.assertEqual({"threadId", "developerInstructions"}, set(params))
            self.assertIn("ask one specific question", params["developerInstructions"])
        self.registry.revoke(row["id"])
        self.bind()
        self.assertFalse(self.registry.bindings()[0]["local_access"])

    def test_work_counts_only_use_the_matched_turn_after_the_spoken_request(self):
        work = {}
        command = dict(id="cmd", type="commandExecution", status="completed", exitCode=0)
        self.server.thread["turns"][0]["items"].append(command)
        self.server.steps = [
            dict(command, id="local", source="userShell"), dict(command, id="poll", source="unifiedExecInteraction"),
            dict(command, id="without", exitCode=None), dict(command, id="bool", exitCode=False),
            dict(command, id="failed", exitCode=5), dict(command, id="declined", status="declined"),
            dict(type="fileChange", id="edit", status="failed"),
            dict(type="fileChange", id="empty", status="completed", changes=[])]
        self.run_task(self.bind(), work=work)
        self.assertEqual(dict(patches=0, commands_zero=0, failed=2, unverified=4), work)
        turn = self.server.thread["turns"][-1]
        key = turn["items"][0]["clientId"]
        turn["items"].insert(0, command)

        def collect():
            counts = {}
            self.assertEqual("reviewed result",
                             verified_reply(self.server.thread, {"original"}, turn["id"], key, self.goal, work=counts))
            return counts

        self.assertEqual(work, collect())
        turn["items"] = turn["items"][:2] + turn["items"][-1:]
        self.assertEqual(dict(patches=0, commands_zero=0, failed=0, unverified=0), collect())
        turn["itemsView"] = "summary"
        self.assertEqual({}, collect())
        turn["itemsView"] = "full"
        turn["items"][2:2] = [command, command]
        self.assertEqual({}, collect())

    def _native_request(self):
        ticket = self.bind()
        registry = DesktopNativeToolRegistry(state_root=self.root, workspace_root=self.root / "jobs")
        task = "rtvoice-project-" + uuid.uuid4().hex
        args = {"ticket": ticket, "goal": self.goal, "proposal": self.proposal}
        context = {"receipt_owner": self.owner.pairing, "client_route_id": self.owner.route,
                   "receipt_lookup": ("proof", canonical_input_sha256(args)),
                   "invocation_id": "call", "task_id": task, "conversation_id": self.chat,
                   "link_task_scope": "scope", "owner_active": lambda: True,
                   "dispatch_until_ms": 9_000_000_000_000, "idempotency_key": task,
                   "confirmation": {"decision": "approved", "tool_id": VOICE_PROJECT, "tool_version": TOOL_VERSION,
                                    "policy": "linked_voice_project_v1", "confirmation_id": self.proposal,
                                    "arguments_sha256": canonical_input_sha256(args)}}
        return registry, args, context

    def _interrupted(self, *, ack):
        class ProcessExit(BaseException):
            pass

        registry, args, context = self._native_request()
        request = self.server._request

        def lose_ack(method, params, timeout):
            reply = request(method, params, timeout)
            if method == "turn/start":
                raise ProcessExit()
            return reply

        projects = patch("voice_project_bindings.projects", return_value=self.registry)
        projects.start()
        self.addCleanup(projects.stop)
        fault = (patch.object(registry.receipts, "complete", side_effect=ProcessExit)
                 if ack else patch.object(self.server, "_request", side_effect=lose_ack))
        with fault, self.assertRaises(ProcessExit):
            registry.invoke(VOICE_PROJECT, args, context)
        self.assertIsNone(registry.lookup_link_receipt("proof", "scope", "call"))
        raw = registry.receipts.path.read_text("utf-8")
        for sensitive in (self.goal, args["ticket"], "old private content", "reviewed result", str(self.root)):
            self.assertNotIn(sensitive, raw)
        fresh = DesktopNativeToolRegistry(state_root=self.root, workspace_root=self.root / "jobs")
        refused = fresh.invoke(VOICE_PROJECT, args, context)
        self.assertEqual("project_receipt_pending", refused["error"]["code"])
        self.assertEqual(1, self.server.log.count("turn/start"))
        return fresh

    def test_lost_transport_after_ack_detaches_without_retrying_project(self):
        native, args, context = self._native_request()
        request = self.server._request

        def offline(method, params, timeout):
            if method == "thread/read" and self.server.enter.is_set():
                raise ConnectionError()
            return request(method, params, timeout)

        with patch("voice_project_bindings.projects", return_value=self.registry):
            with patch.object(self.server, "_request", side_effect=offline):
                result = native.invoke(VOICE_PROJECT, args, context)
                self.assertEqual("project_receipt_pending", result["error"]["code"])
                self.assertFalse(result["error"]["retryable"])
                self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
            recovered = native.lookup_link_receipt("proof", "scope", "call")[1]
            self.assertEqual("reviewed result", recovered["output"]["answer"])
            self.assertEqual(1, self.server.log.count("turn/start"))

    def test_failure_to_persist_initial_checkpoint_prevents_submission(self):
        native, args, context = self._native_request()
        with patch("voice_project_bindings.projects", return_value=self.registry), patch.object(
                native.receipts, "_save", side_effect=[None, OSError(), None]):
            result = native.invoke(VOICE_PROJECT, args, context)
            self.assertEqual("failed", result["status"])
            self.assertEqual("project_checkpoint_unavailable", result["error"]["code"])
            self.assertFalse(result["metadata"]["execution_started"])
            self.assertNotIn("turn/start", self.server.log)
            self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
            self.assertNotIn("pending_project", next(iter(native.receipts._rows.values())))

    def test_failure_to_persist_ack_does_not_abandon_the_already_submitted_turn(self):
        native, args, context = self._native_request()
        with patch("voice_project_bindings.projects", return_value=self.registry), patch.object(
                native.receipts, "_save", side_effect=[None, None, OSError(), None]):
            result = native.invoke(VOICE_PROJECT, args, context)
            self.assertEqual("succeeded", result["status"])
            self.assertEqual("reviewed result", result["output"]["answer"])
            self.assertEqual(1, self.server.log.count("turn/start"))

    def test_arbitrary_task_names_cannot_enter_the_recovery_record(self):
        native, args, context = self._native_request()
        task = "rtvoice-project-private customer title"
        with patch("voice_project_bindings.projects", return_value=self.registry):
            result = native.invoke(VOICE_PROJECT, args, dict(context, task_id=task, idempotency_key=task))
            self.assertEqual("project_stale", result["error"]["code"])
            self.assertNotIn("turn/start", self.server.log)
            self.assertFalse(native.receipts._rows)

    def test_interrupted_before_start_ack_requires_unique_nonce_and_complete_reply(self):
        native = self._interrupted(ack=False)
        before = len(self.server.log)
        for args in [("bad", "scope", "call"), ("proof", "other", "call"), ("proof", "scope", "other")]:
            self.assertIsNone(native.lookup_link_receipt(*args))
        self.assertEqual(len(self.server.log), before)
        turns = self.server.thread["turns"]
        turn = turns[1]
        user = turn["items"][0]
        nonce = user.pop("clientId")

        def lookup():
            return native.lookup_link_receipt("proof", "scope", "call")

        self.assertIsNone(lookup())
        user["clientId"] = nonce
        turns.append(dict(turn, id="other"))
        self.assertIsNone(lookup())
        turns[-1] = dict(id="other", status="completed", items=[dict(type="agentMessage", text="later reply")])
        for field, key, bad in [(turns[0], "id", "replaced"), (turn, "itemsView", "summary"),
                                (turn, "status", "inProgress"), (turn, "status", "unknown"),
                                (user["content"][0], "text", "different request"),
                                (turn["items"][-1], "phase", "commentary")]:
            with self.subTest(key=key, value=bad), patch.dict(field, {key: bad}):
                self.assertIsNone(lookup())
        result = lookup()[1]
        self.assertEqual("reviewed result", result["output"]["answer"])
        self.assertTrue(result["receipt"]["replayed"])
        self.assertTrue(result["verification"]["evidence"]["project_reconciled_v1"])
        self.assertEqual({"thread/read"}, set(self.server.log[before:]))
        self.assertNotIn("pending_project", native.receipts.path.read_text("utf-8"))

    def test_verified_failure_is_not_a_reply_and_does_not_expose_partial_output(self):
        native = self._interrupted(ack=False)
        turn = self.server.thread["turns"][1]
        for status in ("failed", "interrupted"):
            with patch.dict(turn, status=status, error="sensitive reason"):
                with patch.dict(turn["items"][0], clientId="another"):
                    self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
                result = native.lookup_link_receipt("proof", "scope", "call")[1]
                self.assertEqual("failed", result["status"])
                self.assertEqual("project_record_" + status, result["error"]["code"])
                self.assertTrue(result["receipt"]["replayed"])
                self.assertEqual(dict(proposal=self.proposal), result["output"])
                self.assertNotIn("sensitive reason", str(result))
                self.assertNotIn("reviewed result", str(result))
                self.assertFalse(result["error"]["retryable"])
        self.assertEqual(1, self.server.log.count("turn/start"))

    def test_interrupted_with_ack_checks_identity_and_does_not_extend_expiry(self):
        native = self._interrupted(ack=True)
        turn = self.server.thread["turns"][1]
        turn["items"][0].pop("clientId")
        with patch.dict(turn, id="different"):
            self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
        row = next(iter(native.receipts._rows.values()))
        row["updated_at"] -= 20_000
        at = row["updated_at"]
        first = native.lookup_link_receipt("proof", "scope", "call")
        self.assertEqual("reviewed result", first[1]["output"]["answer"])
        self.assertEqual(at, row["updated_at"])
        again = DesktopNativeToolRegistry(state_root=self.root, workspace_root=self.root / "jobs")
        self.assertEqual(first, again.lookup_link_receipt("proof", "scope", "call"))
        self.assertEqual(1, self.server.log.count("turn/start"))
        self.assertNotIn("reviewed result", native.receipts.path.read_text("utf-8"))

    def test_revoke_while_recovering_disallows_publication(self):
        native = self._interrupted(ack=True)
        request = self.server._request

        def revoke(*args):
            self.registry.revoke(self.registry.bindings()[0]["id"])
            return request(*args)

        with patch.object(self.server, "_request", side_effect=revoke):
            self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
        self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
        self.assertFalse(native.receipts._private_results)

    def test_cancel_while_recovering_does_not_block_or_publish_late_result(self):
        native = self._interrupted(ack=True)
        request = self.server._request
        entered, release = threading.Event(), threading.Event()

        def delayed(*args):
            entered.set()
            self.assertTrue(release.wait(5))
            return request(*args)

        with patch.object(self.server, "_request", side_effect=delayed), ThreadPoolExecutor(1) as executor:
            pending = executor.submit(native.lookup_link_receipt, "proof", "scope", "call")
            try:
                self.assertTrue(entered.wait(5))
                self.assertIsNone(native.lookup_link_receipt("proof", "scope", "call"))
                native.receipts.remember_cancel(native._link_key("scope", "call"))
            finally:
                release.set()
            self.assertIsNone(pending.result(5))
        self.assertFalse(native.receipts._private_results)
        self.assertEqual(1, self.server.log.count("turn/start"))

    def test_native_replays_only_the_receipt_and_never_persists_reply(self):
        self.server.steps = [dict(type="commandExecution", id="c", status="completed", exitCode=0,
                                  command="private command", aggregatedOutput="private output"),
                             dict(type="fileChange", id="p", status="completed",
                                  changes=[dict(path="private path", diff="private diff"), dict(path="other")])]
        expected = dict(matched_user_turn=True, project_work_v1=dict(patches=1, commands_zero=1, failed=0,
                                                                    unverified=0))
        registry, args, context = self._native_request()
        ticket = args["ticket"]
        with patch("voice_project_bindings.projects", return_value=self.registry):
            refused = registry.invoke(VOICE_PROJECT, args, {**context, "confirmation": None})
            self.assertEqual("failed", refused["status"])
            live = registry.invoke(VOICE_PROJECT, args, context)
            self.assertEqual("succeeded", live["status"])
            self.assertEqual(expected, live["verification"]["evidence"])
            self.assertTrue(registry.invoke(VOICE_PROJECT, args, context)["receipt"]["replayed"])
            self.server.thread["turns"].append({"id": "later", "status": "completed",
                                                "items": [{"type": "agentMessage", "text": "private follow-up"}]})

            def cold(proof="proof", call="call"):
                fresh = DesktopNativeToolRegistry(state_root=self.root, workspace_root=self.root / "jobs")
                return fresh.lookup_link_receipt(proof, "scope", call)

            before = len(self.server.log)
            self.assertIsNone(cold("wrong"))
            self.assertIsNone(cold(call="other"))
            self.assertEqual(before, len(self.server.log))
            digest, replay = cold()
            self.assertEqual(canonical_input_sha256(args), digest)
            self.assertTrue(replay["receipt"]["replayed"])
            self.assertEqual("reviewed result", replay["output"]["answer"])
            self.assertEqual(expected, replay["verification"]["evidence"])
            self.assertEqual(["thread/read"], self.server.log[before:])
            self.server.thread["turns"][1]["items"][-1]["text"] = "changed"
            self.assertIsNone(cold())
            self.registry.revoke(self.registry.bindings()[0]["id"])
            self.assertIsNone(registry.lookup_link_receipt("proof", "scope", "call"))
        self.assertEqual(1, self.server.log.count("turn/start"))
        for sensitive in (ticket, self.goal, "reviewed result", "private command", "private output", "private path",
                          "private diff"):
            self.assertNotIn(sensitive, (self.root / "desktop-native-tool-receipts.json").read_text("utf-8"))

"""No account, real chat, model request or live device is used in these tests."""
from contextlib import nullcontext
import hashlib
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
import uuid

from codex_voice_project import ProjectServer, ProjectStop
from test_voice_projects import ProjectFixture
from voice_project_bindings import VoiceOwner, VoiceProjects
from voice_project_catalog import inventory, listing, matches
from voice_project_router import ProjectRouter


class VoiceDirectoryTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.root = Path(root.name).resolve()
        self.one = ProjectFixture(self.root)
        self.one.thread["name"] = "GalaxySSI项目开发#1"
        self.two = dict(self.one.thread, id=str(uuid.uuid4()), name="GalaxySSI项目开发#2")
        self.other = dict(self.two, id=str(uuid.uuid4()), name="Another project #1")
        self.archived = dict(self.two, id=str(uuid.uuid4()), name="Old #4")
        self.unavailable = dict(self.two, id=str(uuid.uuid4()), name="Moved", cwd=str(self.root/"gone"))
        self.page = [self.two, self.other, self.unavailable]
        self.catalog = Mock()
        self.catalog._request.side_effect = self.request
        self.store = VoiceProjects(self.root/"receipts.db", server=lambda **kw: nullcontext(
            self.one if kw.get("local_access") else self.catalog))
        self.owner = VoiceOwner("phone", "binding:grant", hashlib.sha256(b"chat").hexdigest())
        self.access = self.enterContext(patch("voice_project_router.eligible_owner", return_value=(self.owner,"test")))
        self.enterContext(patch("voice_project_router.projects", return_value=self.store))
        self.stop = threading.Event()
        self.router = ProjectRouter("phone", "binding", self.owner.chat, self.stop)
        self.voice = Mock()
        self.voice.signals = queue.Queue()

    def request(self, method, args, timeout):
        if method == "thread/list":
            if args["archived"]:
                return {"data": [self.archived]}
            if not args.get("cursor"):
                return {"data": [self.one.thread, dict(self.one.thread, ephemeral=True),
                                 dict(self.two, originator="GalaxySSI"), dict(self.other, agentRole="helper")],
                        "nextCursor": "next"}
            self.assertEqual("next", args["cursor"])
            return {"data": self.page + [self.one.thread]}
        if method == "thread/read":
            self.assertFalse(args["includeTurns"])
            return {"thread": next(row for row in [self.one.thread, *self.page, self.archived]
                                   if row["id"] == args["threadId"])}
        if method == "thread/turns/list":
            return {"data": []}
        self.fail(method)

    def resolve(self, op, **args):
        self.voice.project_receipt.reset_mock()
        self.router.resolve(self.voice, {"request": 1, "args": dict(args, operation=op)}, lambda _: None)
        if not self.voice.project_receipt.called:
            event, params = self.voice.signals.get(timeout=3)
            self.assertEqual(event, "project_resolved")
            write = self.router.finish(self.voice, params)
            if write:
                return write[1]
        return self.voice.project_receipt.call_args.args[1]

    def test_folders_all_pages_no_previews_or_raw_paths(self):
        self.page += [dict(self.two, id=str(uuid.uuid4()), name=None) for _ in range(23)]
        result = self.resolve("projects")
        self.assertEqual(2, result["projects"])
        self.assertEqual(28, result["chats"])
        active = self.resolve("list", scope="active")
        self.assertEqual(27, active["chats"])
        self.assertEqual(20, len(active["entries"]))
        self.assertEqual(7, len(self.resolve("list", page=active["next_page"], scope="active")["entries"]))
        self.assertEqual(3, self.catalog._request.call_count)
        for value in (str(self.root), self.one.thread["id"], "DO NOT RETURN", "old private content"):
            self.assertNotIn(value, str((active, result)))
        self.assertFalse(self.store.path.exists())
        self.assertEqual(1, self.resolve("list", scope="archived")["chats"])

    def test_two_number_ones_need_context_and_not_the_first_page(self):
        self.assertEqual("project_ambiguous", self.resolve("continue", target="一号", goal="继续")["error"])
        self.assertEqual(2, self.resolve("list", target="GalaxySSI")["chats"])
        chat, destination = self.resolve("continue", target="一号", goal="继续")
        self.assertEqual(self.one.thread["id"], destination.thread)
        self.assertEqual(chat.thread, self.resolve("continue", goal="跑一下测试")[1].thread)
        self.assertEqual("project_not_found", self.resolve("continue", target="三号", goal="继续")["error"])
        self.assertFalse(self.one.log)
        self.assertFalse(self.store.tickets)

    def test_spoken_project_name_can_be_a_title_prefix_in_a_shared_checkout(self):
        group = self.resolve("projects", project="Galaxy SSI")
        self.assertEqual(1, group["projects"])
        self.assertEqual(2, group["chats"])
        self.assertCountEqual(["GalaxySSI项目开发#1", "GalaxySSI项目开发#2"], group["entries"][0]["recent_titles"])
        selected, _ = self.resolve("continue", project="GalaxySSI", target="一号", goal="继续修复")
        self.assertEqual(self.one.thread["id"], selected.thread)
        self.assertEqual("project_not_found", self.resolve("continue", project="GalaxySSI",
                         target="五号", goal="继续修复")["error"])

    def test_write_is_single_use_local_policy_and_receipt_is_not_a_permission(self):
        selected = self.resolve("continue", target="Galaxy SSI 一号", goal="接着修")
        sent = {}
        publish = self.router.publisher(selected, "Galaxy SSI 一号", False,
                                        lambda event, **kw: sent.update(kw) or True, self.stop)
        self.assertTrue(publish("task_proposal", proposal_id="a"*32, goal="接着修"))
        self.assertNotIn(selected[0].thread, str(sent))
        invocation = dict(route="phone", pairing=self.owner.pairing, conversation="chat",
                          ticket=sent["project_ticket_v1"], proposal="a"*32, goal="接着修",
                          active=lambda: True, started=lambda: None)
        for changed in (dict(conversation="other"), dict(pairing="changed"), dict(goal="替换内容")):
            with self.assertRaisesRegex(ProjectStop, "project_stale"):
                self.store.execute(**{**invocation, **changed})
        self.one.local_access = True
        locator = {}
        self.assertEqual("reviewed result", self.store.execute(**invocation, locator=locator))
        self.assertEqual(self.one.thread["id"], self.one.last_turn["threadId"])
        self.assertNotIn("sandboxPolicy", self.one.last_turn)
        with self.assertRaisesRegex(ProjectStop, "project_stale"):
            self.store.execute(**invocation)
        self.assertEqual(1, self.one.log.count("turn/start"))
        self.assertNotIn("thread/start", self.one.log)
        self.assertIsNone(self.store.pinned(locator["pin"], "different-pairing"))
        self.assertEqual([], self.store.bindings())
        self.assertIsNone(self.store.ticket(self.owner, "b"*32, "接着修"))

    def test_missing_moved_renamed_and_archived_never_open_a_chat(self):
        self.assertEqual("project_archived", self.resolve("continue", target="Old #4", goal="继续")["error"])
        self.assertEqual("project_changed", self.resolve("continue", target="Moved", goal="继续")["error"])
        self.assertEqual("project_not_found", self.resolve("status", target="does not exist")["error"])
        self.one.thread["name"] = "new title"
        self.assertEqual("project_changed", self.resolve("continue", target="GalaxySSI一号", goal="继续")["error"])
        self.assertFalse(self.one.log)
        self.assertEqual("new title", self.resolve("status", target="new title", refresh=True)["title"])
        self.assertFalse(self.store.tickets)

    def test_revoke_after_read_suppresses_result(self):
        self.router.resolve(self.voice, {"request": 1, "args": {"operation": "list"}}, lambda _: None)
        _, result = self.voice.signals.get(timeout=3)
        self.access.return_value = None
        self.router.finish(self.voice, result)
        self.voice.project_receipt.assert_called_once_with(1, {"error": "project_access_revoked"})
        self.assertIsNone(self.router.directory)
        self.assertEqual("project_access_revoked", self.resolve("status", target="GalaxySSI一号")["error"])

    def test_bad_cursor_never_picks_from_partial_results(self):
        server = Mock()
        server._request.return_value = {"data": [self.one.thread], "nextCursor": "repeated"}
        with self.assertRaisesRegex(ProjectStop, "project_incomplete_index"):
            inventory(server, lambda: True)
        self.assertEqual(2, server._request.call_count)

    def test_exact_numbers_not_prefixes_and_group_reference(self):
        self.page.append(dict(self.two, id=str(uuid.uuid4()), name="GalaxySSI项目开发#10"))
        rows = inventory(self.catalog, lambda: True)
        self.assertEqual(1, len(matches(rows, {"target": "GalaxySSI一号"})))
        self.assertEqual(1, len(matches(rows, {"target": "十号"})))
        project = next(row["project_ref"] for row in listing(rows, 1)["entries"]
                       if row["suffix"] == self.one.thread["id"][-8:])
        self.assertEqual(5, len(matches(rows, {"project": project})))
        self.assertEqual(4, len(matches(rows, {"project": project, "scope": "active"})))
        self.assertEqual(1, len(matches(rows, {"project": project, "scope": "archived"})))

    def relocated(self):
        self.main = self.root / "MainRepo"
        self.work = self.root / "separate tree"
        self.old = self.root / "retired"
        self.old.mkdir()
        self.one.thread.update(cwd=str(self.old))
        self.two.update(cwd=str(self.old))
        self.other.update(cwd=str(self.old))
        self.git("init", "--quiet", "-b", "main", str(self.main))
        self.git("-C", str(self.main), "-c", "user.name=Fixture", "-c", "user.email=test@example.invalid",
                 "-c", "commit.gpgSign=false", "commit", "--allow-empty", "--quiet", "-m", "fixture")
        self.git("-C", str(self.main), "worktree", "add", "--quiet", "-b", "feat/voice", str(self.work))
        self.page.append(dict(self.two, id=str(uuid.uuid4()), name="Active #3", cwd=str(self.work)))
        rules = [{"previous": str(self.old), "title": "GalaxySSI项目开发", "root": str(self.main)}]
        (self.root / "voice_project_roots.json").write_text(json.dumps(rules), encoding="utf-8")

    def git(self, *args):
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith("GIT_")}
        subprocess.run(["git", *args], cwd=self.root, check=True, capture_output=True,
                       env=dict(env, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1"))

    def test_moved_title_group_not_entire_directory_and_never_defaults_to_main(self):
        self.relocated()
        result = self.resolve("projects", project="MainRepo")
        self.assertEqual((1, 3), (result["projects"], result["chats"]))
        self.assertNotIn("retired", str(result))
        self.assertNotIn(str(self.root), str(result))
        self.assertEqual("retired", self.resolve("status", target="Another project #1")["folder"])
        self.assertTrue(self.resolve("status", target="GalaxySSI一号")["branch_required"])
        reply = self.resolve("continue", goal="继续")
        self.assertEqual("project_branch_required", reply["error"])
        self.assertNotIn("retired", str(reply))
        self.assertFalse(self.store.tickets)
        self.assertFalse(self.one.log)
        self.assertEqual("feat/voice", self.resolve("status", target="Active #3")["branch"])
        _, project = self.resolve("continue", goal="继续")
        self.assertEqual(Path(project.cwd), self.work)
        self.assertIsNone(project.previous_cwd)

    def test_spoken_branch_choice_only_for_that_thread_then_recover_original_reply(self):
        self.relocated()
        self.old.rmdir()
        choice = self.resolve("branches", target="GalaxySSI一号", branch="voice")["entries"][0]
        self.assertEqual("feat/voice", choice["branch"])
        self.assertNotIn(str(self.work), str(choice))
        args = dict(branch_ref=choice["branch_ref"], goal="接着修")
        self.assertEqual("project_branch_changed",
                         self.resolve("continue", target="GalaxySSI二号", **args)["error"])
        _, project = self.resolve("continue", target="GalaxySSI一号", **args)
        self.assertEqual(self.one.thread["id"], project.thread)
        self.assertEqual(self.work, Path(project.cwd))
        server = Mock(local_access=True)
        ProjectServer.resume(server, project)
        params = server._resume_checked.call_args.args[1]
        self.assertEqual((project.thread, project.cwd), (params["threadId"], params["cwd"]))
        self.one.local_access = True
        locator = {}
        token = self.store.continuation_ticket(self.owner, "a"*32, "接着修", project)
        answer = self.store.execute(route="phone", pairing=self.owner.pairing, conversation="chat",
                                    ticket=token, proposal="a"*32, goal="接着修", active=lambda: True,
                                    started=lambda: None, locator=locator)
        self.assertEqual((project.thread, project.cwd),
                         (self.one.last_turn["threadId"], self.one.last_turn["cwd"]))
        self.assertEqual("reviewed result", answer)
        self.store.server = lambda: nullcontext(self.one)
        self.assertEqual(answer, self.store.recover(locator, self.owner.pairing))
        self.one.thread.update(cwd=str(self.work))
        self.assertEqual(answer, self.store.recover(locator, self.owner.pairing))
        self.one.thread.update(cwd=str(self.main))
        with self.assertRaisesRegex(ProjectStop, "project_changed"):
            self.store.recover(locator, self.owner.pairing)
        self.assertEqual(1, self.one.log.count("turn/start"))
        self.assertNotIn("thread/start", self.one.log)

    def test_checkout_changed_after_voice_choice_cannot_start_a_turn(self):
        self.relocated()
        self.resolve("continue", target="GalaxySSI一号", goal="继续")
        ref = self.resolve("branches", branch="voice")["entries"][0]["branch_ref"]
        _, project = self.resolve("continue", goal="继续", branch_ref=ref)
        token = self.store.continuation_ticket(self.owner, "a"*32, "继续", project)
        self.git("-C", str(self.work), "switch", "-q", "-c", "different")
        with self.assertRaisesRegex(ProjectStop, "project_branch_changed"):
            self.store.execute(route="phone", pairing=self.owner.pairing, conversation="chat",
                               ticket=token, proposal="a"*32, goal="继续", active=lambda: True, started=lambda: None)
        self.assertNotIn("thread/resume", self.one.log)
        self.assertNotIn("turn/start", self.one.log)

    def test_resume_must_confirm_the_selected_checkout_even_if_thread_metadata_is_stale(self):
        self.relocated()
        ref = self.resolve("branches", target="GalaxySSI一号", branch="voice")["entries"][0]["branch_ref"]
        _, project = self.resolve("continue", goal="继续", branch_ref=ref)
        server = Mock(local_access=True)
        for wrong in (self.old, self.main):
            server._request.return_value = {"thread": self.one.thread, "cwd": str(wrong)}
            with self.assertRaisesRegex(ProjectStop, "project_changed"):
                ProjectServer._resume_checked(server, project, {"threadId": project.thread, "cwd": project.cwd})
        server._request.return_value = {"thread": self.one.thread, "cwd": str(self.work)}
        ProjectServer._resume_checked(server, project, {"threadId": project.thread, "cwd": project.cwd})
        self.assertEqual(["thread/resume"] * 3, [call.args[0] for call in server._request.call_args_list])

    def test_missing_repository_does_not_restore_retired_directory(self):
        self.relocated()
        self.main.rename(self.root/"offline")
        self.assertTrue(self.resolve("status", target="GalaxySSI一号")["branch_required"])
        self.assertEqual("project_checkout_unavailable", self.resolve("continue", goal="继续")["error"])
        self.assertFalse(self.store.tickets)

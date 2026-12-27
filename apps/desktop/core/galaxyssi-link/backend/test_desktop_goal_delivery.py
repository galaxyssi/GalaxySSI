"""Synthetic delegates only; all task and checkpoint writes are temporary."""
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from dataclasses import replace
from unittest.mock import Mock, patch

from agent_execution_harness import execution_policy_for
from agent_task_manager import AgentTaskManager
from desktop_goal_delivery import parse_desktop_goal, resume_desktop_goal
from desktop_super_agent import DesktopSuperAgent


class DesktopGoalTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        env = patch.dict(os.environ, {"APPDATA": str(root / "a"), "GALAXYSSI_STATE_DIR": str(root),
                                     "GALAXYSSI_WORKSPACE_ROOT": str(root / "w"), "CODEX_HOME": str(root / "c")})
        env.start()
        self.addCleanup(env.stop)
        self.manager = AgentTaskManager(state_path=root / "tasks.sqlite")
        self.addCleanup(self.manager._work_pool.close)
        self.addCleanup(self.manager._control_work_pool.close)
        self.manager._schedule = Mock()
        self.calls = []
        self.dispute = False
        self.complex = False
        self.rejected = 0
        self.criteria = []

    def start(self, prompt="/goal Draft a short explanation", route=""):
        self.policy = execution_policy_for(prompt)
        self.task = self.manager.create(
            task_id="g", conversation_id="chat", agent_id="desktop", contact_id="desktop",
            source_message_id="desktop:test", prompt=prompt, client_route_id=route,
            runner=Mock(), on_event=Mock(), execution_policy=self.policy.public(),
        )

    def deliver(self, actor, prompt, **options):
        role = options["run_id"].split(":")[-1]
        self.calls.append((role, prompt, options))
        if role == "execute":
            return {"reply": "The measured sample contains 23 items."}
        if role == "review":
            passed = self.rejected <= 0
            self.rejected -= 1
            data = {"complete": True, "checks": [
                {"id": i + 1, "passed": True, "evidence": "23 items" if passed else "fabricated"}
                for i in range(len(self.criteria))]}
        else:
            criterion = "criterion:" + role
            self.criteria.append(criterion)
            data = {"plan": "proposal:" + role, "criteria": [criterion], "complex": self.complex,
                    "dispute": "conflicting outputs" if role == "feasibility" and self.dispute else ""}
        return {"reply": json.dumps(data)}

    def run_goal(self):
        self.manager.update(self.task.task_id, "running")
        agent = DesktopSuperAgent(
            task_manager=self.manager, diagnostics=lambda **_: {"agents": [{"id": "codex", "status": "ready"}]},
            deliver=self.deliver, memory=Mock(), registry=Mock(), mcp=Mock(), skills=Mock(),
        )
        return agent.run(task_id=self.task.task_id, conversation_id="chat", prompt=self.task.prompt,
                         compiled_prompt=self.task.prompt, attachments=[], execution_policy=self.policy,
                         goal_agent="codex").reply

    def roles(self):
        return [row[0] for row in self.calls]

    def test_prefix_and_non_goals(self):
        for prompt in ("chat", "explain /goal", "/goals", "/goal resume yes", "/goal 状态"):
            self.assertIsNone(parse_desktop_goal(prompt))
        self.assertEqual(parse_desktop_goal("/goal write").mode, "智能托管")
        for mode in ("一起定方案", "智能托管", "全权委托"):
            raw = f"/goal {mode}：first\nsecond"
            self.assertEqual(parse_desktop_goal(raw).objective, "first\nsecond")
            self.assertEqual(parse_desktop_goal(raw).original, raw)
            self.assertEqual(parse_desktop_goal(raw).mode, mode)

    def test_complex_council_overlaps_and_joins_before_execution(self):
        self.start("/goal 设计并且验收一个方案")
        barrier = threading.Barrier(3, timeout=10)
        original = self.deliver
        def verify(actor, prompt, **options):
            if options["run_id"].split(":")[-1] in {"planner", "feasibility", "acceptance"}:
                self.assertEqual(options["connector_task_mode"], "desktop_goal_review_v1")
                barrier.wait()
            return original(actor, prompt, **options)
        self.deliver = verify
        pool = self.manager.model_work_pool
        pool.max_workers = 3
        key = self.manager._execution_key(self.task, self.task.execution_generation)
        reply = pool.submit(key, self.run_goal).result(30)
        self.assertIn("23 items", reply)
        self.assertCountEqual(self.roles()[:3], ["planner", "feasibility", "acceptance"])
        self.assertEqual(self.roles()[3:], ["execute", "review"])
        self.assertTrue(pool.wait_idle())

    def test_single_slot_does_not_wait_for_its_own_children(self):
        self.start("/goal 设计并且验收一个方案")
        pool = self.manager.model_work_pool
        pool.max_workers = 1
        key = self.manager._execution_key(self.task, self.task.execution_generation)
        self.assertIn("23 items", pool.submit(key, self.run_goal).result(30))
        self.assertEqual(self.roles(), ["planner", "feasibility", "acceptance", "execute", "review"])
        self.assertTrue(pool.wait_idle())

    def test_dispute_isolated_contexts_preserve_all_criteria_and_replay(self):
        self.start("/goal 全权委托：Draft an explanation", route="paired")
        self.complex = self.dispute = True
        reply = self.run_goal()
        self.assertIn("23 items", reply)
        self.assertEqual(self.roles(), ["planner", "feasibility", "acceptance", "risk", "adjudicator",
                                        "execute", "review"])
        sessions = {options["conversation_id"] for _, _, options in self.calls}
        self.assertNotIn("chat", sessions)
        self.assertEqual(len(sessions), len(self.calls))
        for role, prompt, options in self.calls:
            self.assertEqual(options["desktop_access_profile"], "restricted")
            self.assertEqual(options["client_route_id"], "paired")
            if role != "execute":
                self.assertEqual(options["execution_policy"]["execution_mode"], "plan_only")
            if role in ("planner", "feasibility", "acceptance", "risk"):
                self.assertNotIn("proposal:", prompt)
        for criterion in self.criteria:
            self.assertIn(criterion, self.calls[-1][1])
        self.assertEqual(self.run_goal(), reply)
        self.assertEqual(len(self.calls), 7)

    def test_three_roles_and_repair_only_after_failed_gate(self):
        self.start()
        self.complex = True
        self.rejected = 1
        self.assertIn("23 items", self.run_goal())
        self.assertEqual(self.roles(), ["planner", "feasibility", "acceptance", "execute", "review",
                                        "execute", "review"])
        self.assertIn("Missing evidence", self.calls[-2][1])
        self.assertEqual(len(set(row[2]["run_id"] for row in self.calls)), len(self.calls))

    def test_readers_share_one_prepared_workspace_and_do_not_invent_audits(self):
        self.start("/goal 计算并且核验总数，不需要外部工具")
        from task_workspace import task_workspace
        with patch("desktop_goal_delivery.task_workspace", wraps=task_workspace) as prepare:
            self.assertIn("23 items", self.run_goal())
        prepare.assert_called_once_with("g", "desktop")
        self.assertEqual(len({opts["working_directory"] for _, _, opts in self.calls}), 1)
        for role, prompt, _ in self.calls:
            if role != "execute":
                self.assertIn("optional preferences", prompt)
                self.assertIn("Preserve actual restrictions", prompt)

    def test_guided_same_task_feedback(self):
        self.start("/goal 一起定方案：Draft an explanation")
        original = self.task.prompt
        self.run_goal()
        self.assertEqual(self.task.status, "paused")
        self.assertEqual(self.roles(), ["planner"])
        self.assertIsNone(resume_desktop_goal(self.manager, "other", "/goal 继续 yes", Mock()))
        resumed = resume_desktop_goal(self.manager, "chat", "/goal 继续 use metric units", Mock())
        self.assertIs(resumed, self.task)
        self.assertIn("23 items", self.run_goal())
        self.assertEqual(self.roles(), ["planner", "execute", "review"])
        self.assertIn("use metric units", self.calls[-1][1])
        self.assertIn("use metric units", self.calls[-2][1])
        self.assertEqual(self.task.prompt, original)

    def test_budget_stops_before_dispatch(self):
        self.start()
        self.policy = replace(self.policy, task_budget=replace(self.policy.task_budget, max_input_tokens=1))
        self.run_goal()
        self.assertEqual(self.calls, [])
        self.assertEqual(self.task.status, "paused")

    def test_reported_block_requires_user_feedback_before_retry(self):
        self.start()
        original = self.deliver
        actions = []
        def reply(actor, prompt, **options):
            if options["run_id"].endswith(":execute"):
                actions.append((options["run_id"], prompt))
                if len(actions) == 1:
                    return {"reply": "BLOCKED: Already counted. Which units?"}
            return original(actor, prompt, **options)
        self.deliver = reply
        self.run_goal()
        self.assertEqual(self.task.status, "paused")
        resume_desktop_goal(self.manager, "chat", "/goal 继续", Mock())
        self.run_goal()
        self.assertEqual(len(actions), 1)
        resume_desktop_goal(self.manager, "chat", "/goal 继续 metric", Mock())
        self.assertIn("23 items", self.run_goal())
        self.assertNotEqual(actions[0][0], actions[1][0])
        self.assertIn("Already counted", actions[1][1])
        self.assertIn("metric", actions[1][1])

    def test_unknown_outcome_never_replays_mutation(self):
        self.start()
        original = self.deliver
        attempts = []
        def interrupted(actor, prompt, **options):
            if options["run_id"].endswith(":execute"):
                attempts.append(options["run_id"])
                raise ConnectionError()
            return original(actor, prompt, **options)
        self.deliver = interrupted
        self.run_goal()
        self.assertEqual(self.task.status, "paused")
        resume_desktop_goal(self.manager, "chat", "/goal 继续 test", Mock())
        self.assertIn("outcome is unknown", self.run_goal())
        self.assertEqual(len(attempts), 1)
        self.assertEqual(self.task.status, "paused")

    def test_no_authorization_fallback(self):
        self.start()
        self.deliver = Mock(side_effect=PermissionError())
        self.run_goal()
        self.assertEqual(self.task.status, "paused")
        self.deliver.assert_called_once()

    def test_unverified_does_not_complete_or_loop(self):
        self.start()
        self.rejected = 20
        self.run_goal()
        self.assertEqual(self.task.status, "paused")
        self.assertEqual(self.roles(), ["planner", "execute", "review", "execute", "review"])

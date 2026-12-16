import json
import unittest

from agent_answer_preview import research_answer_preview, supervised_answer_preview
from research_checkpoint import CONTRACT


class ResearchPreviewTest(unittest.TestCase):
    def setUp(self):
        identity = dict(task_id="task", turn_id="turn", client_route_id="route", execution_generation=1)
        self.row = dict(id="event", kind="finding", revision=1, status="resolved",
                        text="The forum starts on Friday.", quote="Friday at 9 AM",
                        url="https://example.org/event?private=1", provenance="source_observed_claim_unverified")
        self.entries = [self.row]
        self.task = dict(identity, status="running", agent_id="codex", status_seq=4, events=[{
            "kind": "research_checkpoint", "metadata": dict(identity, research_checkpoint={
                "contract": CONTRACT, "entries": self.entries})}])

    def test_provisional_only_with_origin_and_no_source_body(self):
        preview = research_answer_preview(self.task, "en")
        self.assertIn("Preliminary", preview)
        self.assertIn("The forum starts on Friday. (example.org)", preview)
        self.assertNotIn("9 AM", preview)
        self.assertNotIn("private", preview)
        self.assertNotIn("partial_result", self.task)
        self.assertIn("\u521d\u6b65\u7ed3\u679c", research_answer_preview(self.task, "zh-Hans-CN"))

    def test_corrections_replace_old_findings_and_withdrawn_claims_disappear(self):
        self.entries.extend([dict(self.row, revision=3, text="Starts Saturday."),
                             dict(self.row, revision=2, text="Starts Sunday.")])
        text = research_answer_preview(self.task, "en")
        self.assertIn("Saturday", text)
        self.assertNotIn("Sunday", text)
        self.assertNotIn("Friday", text)
        self.entries.append(dict(self.row, revision=4, status="uncertain"))
        self.assertEqual("", research_answer_preview(self.task, "en"))

    def test_only_same_run_public_summaries_can_be_projected(self):
        for override in [dict(kind="gap"), dict(kind="source"), dict(status="uncertain"),
                         dict(provenance="model_reported_unverified"), dict(quote=""),
                         dict(text=self.row["quote"]), dict(text='{"actions":[]}'),
                         dict(text="![image](https://example.org/x)"), dict(url="file:///tmp/test")]:
            self.entries[:] = [dict(self.row, **override)]
            self.assertEqual("", research_answer_preview(self.task, "en"), override)
        self.entries[:] = [self.row]
        for override in [dict(status="completed"), dict(status="cancelled"), dict(task_id="other"),
                         dict(client_route_id="other"), dict(execution_generation=2), dict(turn_id="other"),
                         dict(partial_result={"text": "control"}), dict(agent_id="other")]:
            self.assertEqual("", research_answer_preview(dict(self.task, **override), "en"), override)


class AnswerPreviewTest(unittest.TestCase):
    def test_every_split_is_a_prefix_never_control_or_broken_escape(self):
        answer = 'A readable first paragraph with "quoted text".\nSecond paragraph: \U0001f4a7.'
        raw = json.dumps(dict(disposition="respond", final_response=answer, rich_output={"hidden": "metadata"}))
        previews = [supervised_answer_preview(raw[:i]) for i in range(len(raw) + 1)]
        self.assertTrue(all(answer.startswith(v) for v in previews))
        self.assertTrue(any(len(v) >= 24 for v in previews[:raw.index("Second")]))
        self.assertEqual(answer, previews[-1])

    def test_plan_or_nested_lookalike_never_becomes_answer(self):
        for raw in ('{"disposition":"plan","final_response":"do something"}',
                    '{"args":{"disposition":"respond","final_response":"private argument"}}',
                    '{"disposition":"respond","final_response":{"tool":"x"}}', 'Planning...'):
            self.assertEqual("", supervised_answer_preview(raw))

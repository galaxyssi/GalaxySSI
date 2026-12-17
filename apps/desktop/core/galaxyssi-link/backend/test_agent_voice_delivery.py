from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from agent_task_recovery_query import IDENTITY_FIELDS, TASK_FIELDS
from agent_task_result_archive import TaskResultArchive
from agent_task_store import AgentTaskStore
from agent_voice_delivery import recent_voice_tasks


class VoiceDeliveryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.archive = TaskResultArchive(root / "results.db")
        self.store = AgentTaskStore(root / "tasks.db")
        self.task = dict(zip(TASK_FIELDS, (
            "route", "private-chat", "task", "rtvoice-direct-1", "contact", "42", "codex",
        )), status="completed", created_at=2000, updated_at=2400, prompt="private-question")
        self.result = {field: self.task[key] for field, key in zip(IDENTITY_FIELDS, TASK_FIELDS)}
        self.result.update(type="text", task_status="completed", content="private-answer")

    def read(self):
        return recent_voice_tasks(self.store.path, self.archive, {
            "started_at": "1970-01-01T00:00:01+00:00", "ended_at": "1970-01-01T00:00:03+00:00",
        })

    def test_only_a_matching_durable_receipt_confirms_delivery(self):
        self.store.upsert(self.task)
        self.assertEqual(self.read(), [dict(created_at=2000, status="completed", delivery="unknown")])
        self.assertFalse(self.archive.path.exists())
        receipt = self.archive.put(self.result)
        self.assertFalse(self.archive.acknowledge({**self.result, **receipt}, client_route_id="other"))
        self.assertEqual(self.read(), [dict(created_at=2000, status="completed", delivery="pending")])
        self.assertTrue(self.archive.acknowledge({**self.result, **receipt}, client_route_id="route"))
        self.assertEqual(self.read(), [dict(created_at=2000, status="completed", delivery="received")])

    def test_receipt_from_prior_attempt_or_other_conversation_does_not_transfer(self):
        self.store.upsert(dict(self.task, execution_generation=2))
        for result in (self.result, dict(self.result, conversation_id="other", execution_generation=2)):
            receipt = self.archive.put(result)
            self.assertTrue(self.archive.acknowledge({**result, **receipt}, client_route_id="route"))
        self.assertEqual(self.read()[0]["delivery"], "unknown")
        self.archive.put(dict(self.result, execution_generation=2))
        self.assertEqual(self.read()[0]["delivery"], "pending")

    def test_filter_order_and_redaction(self):
        for number, extra in enumerate([
            dict(created_at=999), dict(created_at=3001), dict(client_turn_id="ordinary"),
            dict(agent_id="other"), dict(status="private-error"), dict(status="running"),
            dict(created_at=2200, status="failed"),
        ]):
            self.store.upsert(dict(self.task, task_id=str(number), **extra))
        self.assertEqual(self.read(), [
            dict(created_at=2200, status="failed", delivery="unknown"),
            dict(created_at=2000, status="running", delivery=None),
        ])

    def test_unreadable_archive_preserves_execution_status(self):
        self.store.upsert(self.task)
        self.archive.put(self.result)
        with patch.object(self.archive, "_scope", side_effect=sqlite3.OperationalError("busy")):
            self.assertEqual(self.read(), [dict(created_at=2000, status="completed", delivery="unknown")])

    def test_receipt_of_failure_does_not_change_execution_status_or_neighboring_rows(self):
        self.store.upsert(self.task)
        self.store.upsert(dict(self.task, task_id="running", created_at=2100, status="running"))
        self.store.upsert(dict(self.task, task_id="failed", created_at=2300, status="timed_out"))
        result = dict(self.result, task_id="failed", task_status="timed_out")
        receipt = self.archive.put(result)
        self.assertTrue(self.archive.acknowledge({**result, **receipt}, client_route_id="route"))
        self.archive.put(self.result)
        self.assertEqual(self.read(), [
            dict(created_at=2300, status="timed_out", delivery="received"),
            dict(created_at=2100, status="running", delivery=None),
            dict(created_at=2000, status="completed", delivery="pending"),
        ])

    def test_only_eight_recent_entries_include_all_time_window(self):
        for number in range(12):
            self.store.upsert(dict(self.task, task_id=str(number), created_at=number + 1, updated_at=number + 1))
        rows = recent_voice_tasks(self.store.path, self.archive, {
            "started_at": None, "ended_at": "1970-01-01T00:00:03+00:00",
        })
        self.assertEqual([row["created_at"] for row in rows], list(range(12, 4, -1)))

"""A child importing the bridge must not claim work from the running coordinator."""
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

from agent_task_manager import AgentTask, AgentTaskManager, TASKS_DB_PATH
from runtime_test_isolation import TEST_ROOT


class TestRuntimeIsolation(unittest.TestCase):
    def test_runner_has_fresh_roots(self):
        self.assertIsNotNone(TEST_ROOT)
        for key in ("GALAXYSSI_STATE_DIR", "GALAXYSSI_DATA_DIR", "GALAXYSSI_WORKSPACE_ROOT"):
            self.assertEqual(TEST_ROOT, Path(os.environ[key]).parent)
        self.assertTrue(TASKS_DB_PATH.is_relative_to(TEST_ROOT))
        import galaxyssi_client
        import codex_app_server
        self.assertTrue(galaxyssi_client.SIGNAL_STORE_PATH.is_relative_to(TEST_ROOT))
        self.assertTrue(codex_app_server.CONVERSATION_THREADS_PATH.is_relative_to(TEST_ROOT))
        self.assertEqual("0", os.environ["GALAXYSSI_LINK_PORT"])
        self.assertTrue(Path(os.environ["CODEX_HOME"]).is_relative_to(TEST_ROOT))
        self.assertEqual("1", os.environ["GALAXYSSI_DISABLE_EXTERNAL_SERVICES"])
        import mqtt_bridge  # noqa: F401

    def test_import_and_nested_test_run_do_not_recover_running_task(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as root:
            env = dict(os.environ)
            for key in ("GALAXYSSI_STATE_DIR", "GALAXYSSI_DATA_DIR", "GALAXYSSI_WORKSPACE_ROOT",
                        "HOME", "USERPROFILE", "LOCALAPPDATA", "APPDATA", "CODEX_HOME"):
                location = Path(root) / key
                location.mkdir()
                env[key] = str(location)
            path = Path(env["GALAXYSSI_STATE_DIR"]) / TASKS_DB_PATH.relative_to(os.environ["GALAXYSSI_STATE_DIR"])
            manager = AgentTaskManager(state_path=path)
            task = AgentTask("synthetic", "codex", "test-contact", "test-source", "test", status="running",
                             started_at=int(time.time()*1000), client_turn_id="rtvoice-direct-test",
                             thread_id="test-thread", turn_id="test-turn")
            with manager._lock:
                manager._save_locked(task)

            def check(args, expected):
                result = subprocess.run([sys.executable, "-B", *args], env=env, cwd=Path(__file__).parent,
                                        capture_output=True, timeout=60)
                self.assertEqual(0, result.returncode, result.stderr[-800:])
                db = sqlite3.connect(path)
                try:
                    self.assertEqual(expected, db.execute("""SELECT status,json_extract(payload,'$.execution_generation')
                        FROM agent_tasks WHERE task_id='synthetic'""").fetchone())
                finally:
                    db.close()

            check(["-m", "unittest", "test_runtime_test_isolation.TestRuntimeIsolation.test_runner_has_fresh_roots"],
                  ("running", 1))
            check(["-c", "import mqtt_bridge"], ("running", 1))
            check(["-c", "from agent_task_manager import agent_task_manager as m\n"
                   "m.recover_at_startup()\nm.recover_at_startup()"], ("recovering", 2))

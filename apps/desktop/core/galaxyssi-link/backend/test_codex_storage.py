"""Offline tests. The optional CLI test uses fresh homes and a loopback-only model."""
import json
import os
import importlib.util
import tempfile
import threading
import time
import unittest
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import runtime_test_isolation
import codex_app_server
from codex_storage import mobile_chat_ids, private_environment, private_home


class ProfileTests(unittest.TestCase):
    def test_ordinary_and_restricted_codex_do_not_inherit_native_db_or_socket(self):
        from agent_gateway import _agent_env, BASE_AGENTS
        native = os.environ["CODEX_HOME"]
        with patch.dict(os.environ, CODEX_SQLITE_HOME=native, CODEX_THREAD_ID="parent",
                        CODEX_INTERNAL_ORIGINATOR_OVERRIDE="Codex Desktop", CODEX_APP_SERVER_URL="native"):
            for restricted in (False, True):
                env = _agent_env(BASE_AGENTS["codex"], restricted_workspace=restricted)
                self.assertNotEqual(native, env["CODEX_HOME"])
                self.assertEqual(env["CODEX_SQLITE_HOME"], env["CODEX_HOME"])
                self.assertNotIn("CODEX_APP_SERVER_URL", env)
                self.assertNotIn("CODEX_THREAD_ID", env)
                self.assertNotIn("CODEX_INTERNAL_ORIGINATOR_OVERRIDE", env)
            self.assertEqual(_agent_env(BASE_AGENTS["codex"], native_codex=True)["CODEX_HOME"], native)
            self.assertEqual(os.environ["CODEX_HOME"], native)

    def test_overlap_fails_closed(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(RuntimeError):
                private_environment(dict(GALAXYSSI_TEST_ROOT=folder, CODEX_HOME=folder))

    def test_private_store_does_not_share_auth_or_rollouts(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder).resolve()
            env = dict(GALAXYSSI_TEST_ROOT=str(root), CODEX_HOME=str(root / "native"))
            private_environment(env)
            (root / "native").mkdir()
            login = root / "native" / "auth.json"
            login.write_text("not a credential")
            self.assertFalse((private_home(env) / "auth.json").exists())
            os.link(login, private_home(env) / "auth.json")
            with self.assertRaises(RuntimeError):
                private_environment(env)


class _Model(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_error(404)

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.observed.append(body)
        self.server.received.set()
        self.server.release.wait(30)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        message = dict(type="message", id="msg_test", role="assistant", phase="final_answer",
                       content=[dict(type="output_text", text="offline reply", annotations=[])])
        for event in [dict(type="response.created", response=dict(id="resp_test")),
                      dict(type="response.output_item.done", output_index=0, item=message),
                      dict(type="response.completed", response=dict(id="resp_test", status="completed",
                           output=[message]))]:
            self.wfile.write(("event: " + event["type"] + "\ndata: " + json.dumps(event) + "\n\n").encode())


@unittest.skipUnless(os.environ.get("GALAXYSSI_OFFLINE_CODEX_EXE"), "requires installed CLI")
class StorageIntegration(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.model = ThreadingHTTPServer(("127.0.0.1", 0), _Model)
        self.model.received = threading.Event()
        self.model.release = threading.Event()
        self.model.observed = []
        threading.Thread(target=self.model.serve_forever, daemon=True).start()
        self.addCleanup(self.model.server_close)
        self.addCleanup(self.model.shutdown)
        self.addCleanup(self.model.release.set)
        self.env = {k: v for k, v in os.environ.items() if k.upper() in {
            "PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "COMSPEC", "PATHEXT"}}
        self.env.update(GALAXYSSI_TEST_ROOT=str(self.root), CODEX_HOME=str(self.root / "native"),
                        HOME=str(self.root), USERPROFILE=str(self.root), LOCALAPPDATA=str(self.root / "local"),
                        APPDATA=str(self.root / "roaming"), NO_PROXY="127.0.0.1,localhost",
                        HTTPS_PROXY="http://127.0.0.1:1", HTTP_PROXY="http://127.0.0.1:1")
        for env in (self.env, private_environment(self.env)):
            home = Path(env["CODEX_HOME"])
            home.mkdir(exist_ok=True)
            (home / "config.toml").write_text(
                'model="gpt-5"\nmodel_provider="loopback"\n[model_providers.loopback]\n'
                'name="Loopback"\nwire_api="responses"\nsupports_websockets=false\n'
                f'base_url="http://127.0.0.1:{self.model.server_port}/v1"\n')

    @contextmanager
    def server(self, native=False, mobile=False):
        env = self.env if native else private_environment(self.env)
        with patch.object(codex_app_server, "CONVERSATION_THREADS_PATH",
                          self.root / ("control.json" if native else "threads.json")):
            server = codex_app_server.CodexAppServer(os.environ["GALAXYSSI_OFFLINE_CODEX_EXE"], env, lambda *_: None)
            if native:
                server.client_name = "storage-control"
            elif mobile:
                server.client_name = "galaxyssi-remote-chat"
            try:
                server.warm()
                yield server
            finally:
                process = server.process
                server.close()
                if process:
                    for stream in (process.stdin, process.stdout, process.stderr):
                        stream.close()

    def listing(self, server):
        return {r["id"] for r in server._request("thread/list", dict(
            archived=False, modelProviders=[], limit=50), 15)["data"]}

    def send(self, server, key, text):
        self.model.received.clear()
        server._request("turn/start", dict(threadId=key, input=[dict(type="text", text=text)]), 20)
        self.assertTrue(self.model.received.wait(12), "No local model request")

    def wait_done(self, server, key):
        for _ in range(100):
            page = server._request("thread/turns/list", dict(threadId=key, limit=1, itemsView="full"), 10)
            if page["data"] and page["data"][0]["status"] == "completed":
                return
            time.sleep(.1)
        self.fail("Turn did not complete")

    def test_live_restart_and_resume(self):
        self.model.release.set()
        with self.server(native=True) as native, self.server() as managed:
            control = native._start_thread(str(self.root), "gpt-5", "control")
            self.send(native, control, "native control")
            self.wait_done(native, control)
            self.assertEqual(self.listing(native), {control})
            ids = set()
            for name in ("desktop-chat", "client:mobile", "scheduled-background"):
                self.model.release.clear()
                key = managed._start_thread(str(self.root), "gpt-5", name)
                ids.add(key)
                self.send(managed, key, name)
                self.assertEqual(self.listing(native), {control})
                self.model.release.set()
                self.wait_done(managed, key)
                self.assertEqual(self.listing(native), {control})
            self.assertEqual(self.listing(managed), ids)
        with self.server(native=True) as native, self.server() as managed:
            self.assertEqual(self.listing(native), {control})
            self.assertEqual(self.listing(managed), ids)
            for name in ("desktop-chat", "client:mobile", "scheduled-background"):
                key = managed._conversation_threads[managed._conversation_key(name)]
                managed._resume_thread(key)
                self.send(managed, key, "continue")
                self.assertIn(name.encode(), self.model.observed[-1])
                self.wait_done(managed, key)
                self.assertEqual(self.listing(native), {control})
            self.assertEqual(self.listing(managed), ids)
            native._resume_thread(control)
            self.send(native, control, "native follow up")
            self.assertIn(b"native control", self.model.observed[-1])
            self.wait_done(native, control)
        for key in ids:
            self.assertFalse(list((self.root / "native" / "sessions").rglob("*" + key + "*")))

    def test_new_mobile_chat_is_rediscoverable_only_in_private_profile(self):
        self.model.release.set()
        with self.server(mobile=True) as server:
            row = server._request("thread/start", dict(cwd=str(self.root), ephemeral=False), 15)["thread"]
            self.assertEqual(row.get("originator"), "galaxyssi-remote-chat")
            self.send(server, row["id"], "mobile only")
            self.wait_done(server, row["id"])
        with self.server(native=True) as native, self.server(mobile=True) as server:
            self.assertEqual(self.listing(native), set())
            ids = mobile_chat_ids(private_home(self.env))
            self.assertEqual(ids, [row["id"]])
            result = server._request("thread/list", dict(includedThreadIds=ids,
                                     useStateDbOnly=True, modelProviders=[], limit=100), 15)
            self.assertEqual([item["id"] for item in result["data"]], [row["id"]])
            self.assertEqual(result["data"][0]["originator"], "galaxyssi-remote-chat")

    def test_move_rollout_verify_before_removal_and_resume(self):
        self.model.release.set()
        with self.server(native=True) as native:
            control = native._start_thread(str(self.root), "gpt-5", "control")
            self.send(native, control, "native control")
            self.wait_done(native, control)
            key = native._start_thread(str(self.root), "gpt-5", "old chat")
            self.send(native, key, "old context")
            self.wait_done(native, key)
        src, = (self.root / "native" / "sessions").rglob("*" + key + ".jsonl")
        path = Path(__file__).resolve().parents[3] / "scripts" / "codex_history_migration.py"
        spec = importlib.util.spec_from_file_location("codex_history_migration", path)
        migration = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(migration)
        with self.server() as init:
            marker = init._request("thread/start", dict(cwd=str(self.root), ephemeral=False,
                                   historyMode="paginated"), 15)["thread"]["id"]
            self.send(init, marker, "synthetic init")
            self.wait_done(init, marker)
        db = migration.connect(self.root / "native", private_home(self.env))
        try:
            with db:
                migration.import_row(db, key, self.root / "native", private_home(self.env), src, migration.digest(src))
        finally:
            db.close()
        with self.server() as managed:
            row = managed._request("thread/read", dict(threadId=key, includeTurns=True), 15)["thread"]
            self.assertEqual(row["id"], key)
            page = managed._request("thread/turns/list", dict(threadId=key, limit=1, itemsView="full"), 15)
            self.assertIn("old context", json.dumps(page["data"]))
        with self.server(native=True) as native:
            native._request("thread/delete", dict(threadId=key), 15)
            self.assertEqual(self.listing(native), {control})
        with self.server(native=True) as native, self.server() as managed:
            self.assertEqual(self.listing(native), {control})
            managed._resume_thread(key)
            self.send(managed, key, "continue")
            self.assertIn(b"old context", self.model.observed[-1])
            self.wait_done(managed, key)
            self.assertEqual(self.listing(native), {control})

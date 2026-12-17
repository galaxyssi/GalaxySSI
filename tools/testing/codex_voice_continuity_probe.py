"""Exercise a real local App Server with isolated history and a loopback-only model fixture.

Run with python -B tools/testing/codex_voice_continuity_probe.py PATH_TO_CODEX.
No Desktop UI or existing user thread is accessed. Results apply to this binary only.
"""
import contextlib
import http.server
import json
import os
from pathlib import Path
import queue
import subprocess
import sys
import tempfile
import threading
import time
import uuid


class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        if self.path != "/v1/responses":
            self.send_error(404)
            return
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        self.server.started.set()
        self.server.release.wait(15)
        uid = uuid.uuid4().hex
        item = {"type": "message", "id": "msg_" + uid, "role": "assistant", "status": "completed",
                "content": [{"type": "output_text", "text": "synthetic reply", "annotations": []}]}
        response = {"id": "resp_" + uid, "output": [item], "status": "completed"}
        events = [{"type": "response.created", "response": {"id": response["id"]}},
                  {"type": "response.output_item.done", "output_index": 0, "item": item},
                  {"type": "response.completed", "response": response}]
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        for event in events:
            self.wfile.write(("data: " + json.dumps(event) + "\n\n").encode())


class RpcError(RuntimeError):
    pass


@contextlib.contextmanager
def server(binary, project, home, port):
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        "PATH", "SYSTEMROOT", "WINDIR", "PATHEXT", "COMSPEC", "TEMP", "TMP", "LANG"}}
    # The fixture needs neither the user's plugins nor background catalog clones.
    env.update(CODEX_HOME=str(home), HOME=str(home), USERPROFILE=str(home), NO_PROXY="127.0.0.1",
               GIT_ALLOW_PROTOCOL="", GIT_TERMINAL_PROMPT="0")
    config = ['model_provider="fixture"', 'model="fixture-model"', 'analytics.enabled=false',
              'features.plugins=false', 'features.remote_plugin=false', 'features.plugin_sharing=false',
              'model_providers.fixture.name="fixture"', 'model_providers.fixture.wire_api="responses"',
              f'model_providers.fixture.base_url="http://127.0.0.1:{port}/v1"']
    args = [str(binary), "app-server", "--listen", "stdio://"]
    for setting in config:
        args.extend(["-c", setting])
    with subprocess.Popen(args, cwd=project, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True, encoding="utf-8") as proc:
        messages = queue.Queue()
        # A Windows descendant may retain the write handle after the server exits.
        # Only the reader closes stdout; Popen.__exit__ must not race a blocked read.
        output, proc.stdout = proc.stdout, None

        def reader():
            try:
                with output:
                    for line in output:
                        messages.put(json.loads(line))
            finally:
                messages.put(None)

        threading.Thread(target=reader, daemon=True).start()

        def rpc(method, **params):
            rid = uuid.uuid4().hex
            proc.stdin.write(json.dumps(dict(id=rid, method=method, params=params)) + "\n")
            proc.stdin.flush()
            deadline = time.monotonic() + 20
            while True:
                msg = messages.get(timeout=max(0.01, deadline - time.monotonic()))
                if msg is None:
                    raise RuntimeError("App Server exited at " + method)
                if msg.get("method") == "turn/completed":
                    turn = msg["params"]["turn"]
                    rpc.finished[turn["id"]] = turn["status"]
                if "id" in msg and "method" in msg:
                    raise RuntimeError("Unexpected server request; not approved")
                if msg.get("id") == rid:
                    if "error" in msg:
                        raise RpcError(method, msg["error"]["code"])
                    return msg["result"]
                if time.monotonic() >= deadline:
                    raise TimeoutError(method)

        rpc.finished = {}
        try:
            rpc("initialize", clientInfo={"name": "voice_probe", "version": "1"})
            proc.stdin.write('{"method":"initialized"}\n')
            proc.stdin.flush()
            yield rpc
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=4)


def run(binary, root, model):
    project, home = root / "project", root / "home"
    project.mkdir()
    home.mkdir()
    args = binary, project, home, model.server_port

    def start(rpc, text):
        return rpc("turn/start", threadId=tid, input=[{"type": "text", "text": text}])["turn"]["id"]

    def read(rpc):
        return rpc("thread/read", threadId=tid, includeTurns=True)["thread"]

    def wait(rpc, turn_id, timeout=12):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            snapshot = read(rpc)
            status = rpc.finished.get(turn_id)
            if status and status != "completed":
                raise RuntimeError("fixture turn " + status)
            if status and any(t["id"] == turn_id and t["status"] == status for t in snapshot["turns"]):
                return True
            time.sleep(.1)
        return False

    def release(rpc):
        snapshot = read(rpc)
        if snapshot["id"] != tid or any(t["status"] != "completed" for t in snapshot["turns"]):
            raise RuntimeError("not releasing an unverified or busy fixture thread")
        status = rpc("thread/unsubscribe", threadId=tid).get("status")
        print("unsubscribe status:", status)
        started = time.monotonic()
        deadline = started + 8
        while time.monotonic() < deadline:
            page = rpc("thread/loaded/list", limit=10)
            if not page.get("nextCursor") and tid not in page["data"]:
                print("unloaded in seconds:", round(time.monotonic() - started, 1))
                return True
            time.sleep(.5)
        return False

    def take_over(rpc, previous, text):
        resumed = rpc("thread/resume", threadId=tid)["thread"]
        if resumed["id"] != tid or not Path(resumed["cwd"]).samefile(project):
            raise RuntimeError("wrong project or thread after release")
        saved = read(rpc)["turns"]
        if not all(any(t["id"] == key and t["status"] == "completed" for t in saved) for key in previous):
            raise RuntimeError("a completed fixture turn was lost during handoff")
        new_id = start(rpc, text)
        if new_id in previous or not wait(rpc, new_id):
            raise RuntimeError("handoff did not complete a distinct turn")
        return new_id

    exchanged = []

    with server(*args) as desktop:
        thread = desktop("thread/start", cwd=str(project), sandbox="read-only",
                         approvalPolicy="never", ephemeral=False)["thread"]
        tid = thread["id"]
        first = start(desktop, "synthetic desktop request")
        second = None
        if not model.started.wait(10):
            raise RuntimeError("loopback model was not reached")
        try:
            second = start(desktop, "synthetic busy request")
            print("busy turn/start:", "same turn" if second == first else "different turn id")
        except RpcError as error:
            print("busy turn/start rejected:", error.args[1])
        finally:
            model.release.set()
        if not wait(desktop, first):
            raise TimeoutError("original turn not verified")
        if second and second != first:
            if not wait(desktop, second, timeout=4):
                print("busy request completion could not be verified")
        print("persisted after busy request:", [t["status"] for t in read(desktop)["turns"]])
        if any(t["status"] != "completed" for t in read(desktop)["turns"]):
            raise RuntimeError("fixture did not become idle")
        queued = start(desktop, "synthetic follow-up sent only after confirmed idle")
        if queued in (first, second) or not wait(desktop, queued):
            raise RuntimeError("sequential follow-up did not complete as a distinct turn")
        print("same owner after idle: separate completed turn")
        exchanged.append(queued)
        with server(*args) as bridge:
            snapshot = read(bridge)
            print("independent reader sees original:", any(t["id"] == first for t in snapshot["turns"]))
            try:
                resumed = bridge("thread/resume", threadId=tid)["thread"]
            except RpcError as error:
                print("concurrent resume rejected:", error.args[1])
                # Both fixture processes stay alive. A readable history is not a writable binding.
                try:
                    if not release(desktop):
                        print("test thread still loaded after 8 seconds; handoff not verified")
                    else:
                        follow = take_over(bridge, [first, queued], "synthetic phone turn after release")
                        exchanged.append(follow)
                        print("bridge continued after release:", True)
                        if not release(bridge):
                            print("bridge still held test thread after 8 seconds; return not verified")
                        else:
                            back = take_over(desktop, [first, queued, follow], "synthetic desktop follow-up")
                            exchanged.append(back)
                            print("original process continued with prior turns:", True)
                except RpcError as transfer:
                    print("handoff refused:", *transfer.args)
            else:
                if resumed["id"] != tid or not Path(resumed["cwd"]).samefile(project):
                    raise RuntimeError("wrong project or thread")
                follow = start(bridge, "synthetic phone follow-up")
                if not wait(bridge, follow):
                    raise TimeoutError("concurrent turn not verified")
                exchanged.append(follow)
                print("original process sees follow-up:", any(t["id"] == follow for t in read(desktop)["turns"]))
    with server(*args) as reopened:
        resumed = reopened("thread/resume", threadId=tid)["thread"]
        snapshot = read(reopened)
        if resumed["id"] != tid or not Path(resumed["cwd"]).samefile(project):
            raise RuntimeError("reopen changed project or thread")
        print("reopened same id and project; persisted turn statuses:", [t["status"] for t in snapshot["turns"]])
        appended = start(reopened, "synthetic continuation after close")
        if not wait(reopened, appended):
            raise TimeoutError("resume after close not verified")
    with server(*args) as check:
        history = read(check)
        by_id = {turn["id"]: turn for turn in history["turns"]}
        if first == appended or not all(
                by_id.get(key, {}).get("status") == "completed" and "synthetic reply" in json.dumps(by_id[key])
                for key in (first, *exchanged, appended)):
            raise RuntimeError("original and follow-up were not both persisted")
        print("new reader verified completed turns and replies:", 2 + len(exchanged))


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp, http.server.ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as model:
        model.release = threading.Event()
        model.started = threading.Event()
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            run(Path(sys.argv[1]).resolve(strict=True), Path(temp), model)
        finally:
            model.release.set()
            model.shutdown()

"""Attach only to an already loaded Codex thread via the local control socket."""
from __future__ import annotations

from contextlib import contextmanager
from dataclasses import dataclass
import json
import os
from pathlib import Path
import socket
import subprocess
import threading
import time
import uuid

from codex_voice_project import ProjectStop, require


@dataclass(frozen=True)
class Submission:
    client: str
    turn: str | None


class LocalRPC:
    def __init__(self, ws):
        self.ws = ws
        self.sequence = 0

    def request(self, method, params, timeout=3):
        self.sequence += 1
        self.ws.send(json.dumps(dict(id=self.sequence, method=method, params=params)))
        deadline = time.monotonic() + timeout
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                raise TimeoutError(method)
            reply = json.loads(self.ws.recv(timeout=left))
            if "method" in reply or reply.get("id") != self.sequence:
                continue  # Notifications and approval requests belong to the native client.
            if "error" in reply or not isinstance(reply.get("result"), dict):
                raise RuntimeError(method)
            return reply["result"]

    def loaded(self, thread):
        params = {"limit": 100}
        seen = set()
        while True:
            page = self.request("thread/loaded/list", params)
            if thread in page.get("data", []):
                return True
            cursor = page.get("nextCursor")
            if not cursor or cursor in seen:
                return False
            seen.add(cursor)
            params["cursor"] = cursor


@contextmanager
def control_socket(cli, env):
    # Windows Python lacks AF_UNIX. Official proxy carries raw WebSocket bytes,
    # not JSONL. socketpair adapts its two anonymous pipes without a TCP listener.
    from websockets.sync.client import connect

    client, bridge = socket.socketpair()
    with client, bridge, subprocess.Popen(
        [cli, "app-server", "proxy"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL, env=env, creationflags=subprocess.CREATE_NO_WINDOW,
    ) as proxy:
        def forward(read, write):
            try:
                while data := read(65536):
                    write(data)
            except (OSError, ValueError):
                pass
            finally:
                try:
                    bridge.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

        def to_proxy(data):
            proxy.stdin.write(data)
            proxy.stdin.flush()

        workers = [threading.Thread(target=forward, args=pair, daemon=True) for pair in (
            (bridge.recv, to_proxy), (proxy.stdout.read1, bridge.sendall))]
        try:
            for worker in workers:
                worker.start()
            with connect("ws://localhost/", sock=client, open_timeout=3, close_timeout=1,
                         compression=None, max_size=4 << 20) as ws:
                rpc = LocalRPC(ws)
                rpc.request("initialize", {"clientInfo": {"name": "galaxyssi-desktop", "version": "1"},
                                           "capabilities": {"experimentalApi": True}})
                ws.send(json.dumps({"method": "initialized", "params": {}}))
                yield rpc
        finally:
            client.close()
            bridge.close()
            if proxy.poll() is None:
                proxy.terminate()
            for worker in workers:
                worker.join(timeout=1)


def steer_turn(request, thread, expected, goal, authorize):
    """A steer only acknowledges input to this turn, never completion or a new turn."""
    require(isinstance(expected, str) and expected.strip(), "steer_stale")
    authorize()
    try:
        result = request("turn/steer", {"threadId": thread, "expectedTurnId": expected,
                                        "input": [{"type": "text", "text": goal}]}, 12)
    except Exception:
        # The write may have reached Codex. Never click or start a turn as a fallback.
        raise ProjectStop("native_verify") from None
    require(isinstance(result, dict) and result.get("turnId") == expected, "native_verify")


def submit_loaded(rpc, project, tip, goal, authorize, checkpoint, *, steer=False):
    thread = project.thread
    if not rpc.loaded(thread):
        return None
    row = project.read_tip(rpc.request)
    state = (row.get("status") or {}).get("type")
    if steer:
        require(state == "active" and row["turns"] and row["turns"][-1].get("id") == tip, "steer_stale")
        flags = (row.get("status") or {}).get("activeFlags") or []
        require(row.get("canAcceptDirectInput") is not False and "waitingOnApproval" not in flags
                and "waitingOnUserInput" not in flags, "steer_unavailable")
        authorize()
        checkpoint({})
        steer_turn(rpc.request, thread, tip, goal, authorize)
        return "steered"
    if state == "active":
        return "busy"
    require(row.get("canAcceptDirectInput") is not False, "project_unavailable")
    require(state == "idle" and row["turns"] and row["turns"][-1].get("id") == tip, "native_target")
    client = str(uuid.uuid4())
    authorize()
    checkpoint({})
    # After this boundary a lost acknowledgement must never cause a UI retry.
    try:
        result = rpc.request("turn/start", {"threadId": thread, "clientUserMessageId": client,
                                           "input": [{"type": "text", "text": goal}]}, 12)
    except Exception:
        return Submission(client, None)
    turn = (result.get("turn") or {}).get("id")
    require(isinstance(turn, str) and turn.strip() and turn != tip, "native_verify")
    return Submission(client, turn)


def submit_if_listening(env, project, tip, goal, authorize, checkpoint, *, steer=False):
    if os.getenv("GALAXYSSI_TEST_MODE") or os.getenv("GALAXYSSI_TEST_ROOT"):
        return None
    home = Path(env.get("CODEX_HOME") or Path(env.get("USERPROFILE") or Path.home()) / ".codex")
    if not (home / "app-server-control" / "app-server-control.sock").exists():
        return None
    from agent_gateway import _find_codex_desktop_cli
    cli = _find_codex_desktop_cli()
    if not cli or Path(cli).name.lower() != "codex.exe":
        return None
    with control_socket(cli, env) as rpc:
        return submit_loaded(rpc, project, tip, goal, authorize, checkpoint, steer=steer)

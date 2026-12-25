"""Submit to the running Windows Codex owner, never to a second App Server writer."""
from __future__ import annotations

import base64
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import threading
import time
import uuid

from codex_voice_project import ProjectStop, require, saved_reply
from remote_codex_content import thread_state
from remote_codex_native import display_title, native_turns


def _route(env):
    home = env.get("CODEX_HOME") or Path(env.get("USERPROFILE") or Path.home()) / ".codex"
    path = Path(home) / ".codex-global-state.sqlite"
    try:
        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=0.25)) as db:
            rows = db.execute("SELECT value FROM settings WHERE scope LIKE 'electron-owner-atoms:%' "
                              "AND key='desktop-last-route-v1'").fetchmany(2)
        if len(rows) == 1:
            route = json.loads(rows[0][0]).get("route")
            if isinstance(route, str):
                return route
    except (sqlite3.Error, ValueError, TypeError, OSError, AttributeError):
        pass
    return None


# Values travel on the private pipe, not on the command line or the clipboard.
# Pause before editing and again before Invoke, so the parent can validate the
# current thread UUID and pairing at both points. Never send a global keystroke.
_SCRIPT = r"""
$ErrorActionPreference = 'Stop'
function finish($result) { [Console]::WriteLine($result); exit }
function readLineJson { return ([Console]::ReadLine() | ConvertFrom-Json) }
$req = readLineJson
$apps = @(Get-Process -Name ChatGPT,Codex -ErrorAction SilentlyContinue | Where-Object {
    $_.MainWindowHandle -ne 0 -and $_.Path -match ('^'+[regex]::Escape($env:ProgramFiles)+'\\WindowsApps\\OpenAI\.Codex_[^\\]+__2p2nqsd0c76g0\\app\\(ChatGPT|Codex)\.exe$')
})
if (!$apps.Count) { finish 'native_closed' }
if ($apps.Count -ne 1) { finish 'native_target' }
$app = $apps[0]
if ($req.op -eq 'navigate') {
    $id = [guid]::ParseExact($req.thread, 'D')
    Start-Process -FilePath $app.Path -ArgumentList ("codex://threads/"+$id)
    finish 'opened'
}
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$u = [Windows.Automation.AutomationElement]
$t = [Windows.Automation.ControlType]
$d = [Windows.Automation.TreeScope]::Descendants
$w = [Windows.Automation.TreeWalker]::ControlViewWalker
function ct($type) { [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty,$type) }
function currentEditor {
    $root = $u::FromHandle($app.MainWindowHandle)
    $docs = @($root.FindAll($d,(ct $t::Document)) | Where-Object {
        $_.Current.AutomationId -eq 'RootWebArea' -and $_.Current.Name -ceq $req.title
    })
    if ($docs.Count -ne 1) { finish 'native_target' }
    $edits = @($docs[0].FindAll($d,(ct $t::Edit)) | Where-Object {
        $_.Current.ClassName -match '^ProseMirror(\s|$)' -and $_.Current.IsEnabled
    })
    if ($edits.Count -ne 1) { finish 'native_input' }
    return $edits[0]
}
function valueOf($e) { $e.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern) }
function buttons($e) { $w.GetParent($e).FindAll($d,(ct $t::Button)) }
function primary($e) {
    buttons $e | Where-Object { $_.Current.ClassName -match '\bsize-token-button-composer\b' }
}
function normalized($s) { ([string]$s).Replace([string][char]13,'').TrimEnd([char]10) }
function emptyEditor($e) {
    $pattern = valueOf $e
    if ($pattern.Current.IsReadOnly) { finish 'native_input' }
    if ((normalized $pattern.Current.Value).Length) { finish 'native_draft' }
    foreach ($btn in (buttons $e)) {
        if ($btn.Current.Name -match '^(Remove (attachment|image|file)|\u79fb\u9664(\u9644\u4ef6|\u56fe\u7247|\u6587\u4ef6))') {
            finish 'native_draft'
        }
    }
}
$edit = currentEditor
if ($req.op -eq 'hint') {
    emptyEditor $edit
    $hint = $edit.Current.HelpText
    foreach ($x in $w.GetParent($edit).FindAll($d,(ct $t::Text))) {
        if ($x.Current.ClassName -match '(ghost-text|prompt-suggestion|inline-suggestion|placeholder)') {
            $hint = $x.Current.Name
            break
        }
    }
    if (!$hint) { $hint = $edit.Current.Name }
    if (!$hint -or $hint.Length -gt 16000) { finish 'empty' }
    finish ('hint:'+[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($hint)))
}
if ($req.op -ne 'send') { finish 'native_input' }
function idle($e) {
    foreach ($b in (primary $e)) {
        if ($b.Current.Name -match '^(\u505c\u6b62|Stop)(\s.*)?$') { finish 'busy' }
    }
    emptyEditor $e
}
idle $edit
[Console]::WriteLine('ready')
$data = readLineJson
if (!$data.goal) { finish 'native_input' }
$current = currentEditor
if (![Windows.Automation.Automation]::Compare($edit,$current)) { finish 'native_target' }
idle $current
$pattern = valueOf $current
$pattern.SetValue([string]$data.goal)
function sendButton {
    $e = currentEditor
    if (![Windows.Automation.Automation]::Compare($edit,$e)) { finish 'native_target' }
    if ((normalized (valueOf $e).Current.Value) -cne (normalized $data.goal)) { finish 'native_input' }
    $buttons = @(primary $e | Where-Object {
        $_.Current.IsEnabled -and $_.Current.Name -match '^(Send( message| prompt)?|Submit|\u53d1\u9001(\u6d88\u606f|\u63d0\u793a\u8bcd)?|\u63d0\u4ea4)(\s*\(.*\))?$'
    })
    if ($buttons.Count -eq 1) { return $buttons[0] }
}
for ($i=0; $i -lt 12; $i++) {
    Start-Sleep -Milliseconds 90
    if (sendButton) { break }
}
if ($i -ge 12) { finish 'native_input' }
[Console]::WriteLine('filled')
if ([Console]::ReadLine() -ne 'go') { exit }
$button = sendButton
if (!$button) { finish 'native_input' }
$button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
finish 'invoked'
"""


def _window(op, thread, title, *, validate=None, goal=None, checkpoint=None):
    require(not os.getenv("GALAXYSSI_TEST_MODE") and not os.getenv("GALAXYSSI_TEST_ROOT"), "native_closed")
    cmd = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    encoded = base64.b64encode(_SCRIPT.encode("utf-16-le")).decode("ascii")
    with subprocess.Popen([str(cmd), "-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", encoded],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          creationflags=subprocess.CREATE_NO_WINDOW) as child:
        timer = threading.Timer(25, child.kill)
        timer.daemon = True
        timer.start()

        def exchange(line):
            child.stdin.write(line.encode("ascii") + b"\n")
            child.stdin.flush()
            return child.stdout.readline(90000).decode("ascii").strip()

        try:
            state = exchange(json.dumps(dict(op=op, thread=thread, title=title)))
            if op != "send" or state != "ready":
                return state
            validate()
            state = exchange(json.dumps(dict(goal=goal)))
            if state != "filled":
                return state
            validate()
            checkpoint()
            return exchange("go")
        finally:
            timer.cancel()
            if child.poll() is None:
                child.kill()


class NativeComposer:
    """Serialize window use only. Execution and readback stay per-thread."""

    def __init__(self, window=_window):
        self.window = window
        self.lock = threading.Lock()
        self.hint_lock = threading.Lock()
        self.cached = None
        self.probing = False

    def hint(self, thread, row, env):
        # Hint-only changes need to travel even with an unchanged history revision.
        title = display_title(row)
        if not title or _route(env) != "/local/" + thread:
            return ""
        key = (thread, title, row.get("updatedAt"))
        with self.hint_lock:
            now = time.monotonic()
            if self.cached and self.cached[0] == key and now < self.cached[1]:
                return self.cached[2]
            if not self.probing:
                self.probing = True
                threading.Thread(target=self._probe, args=(key, env), daemon=True).start()
            if self.cached and self.cached[0] == key and now < self.cached[1] + 4:
                return self.cached[2]
        return ""

    def _probe(self, key, env):
        text = ""
        try:
            thread, title, _ = key
            state = self.window("hint", thread, title)
            if state.startswith("hint:") and _route(env) == "/local/" + thread:
                candidate = base64.b64decode(state[5:], validate=True).decode()
                if len(candidate) <= 16000 and candidate.strip() and candidate.lower() not in (
                        "codex", "prompt", "message", "ask anything", "codex editor", "message codex",
                        "work with codex", "\u548c codex \u4e00\u8d77\u5de5\u4f5c"):
                    text = candidate
        except (OSError, ValueError, KeyError, ProjectStop):
            pass
        finally:
            with self.hint_lock:
                self.probing = False
                self.cached = (key, time.monotonic() + 5, text)

    @staticmethod
    def _read(reader, project, prior=None):
        with reader.open() as server:
            row = project.read_tip(server._request, prior)
            latest = row["turns"][-1] if row["turns"] else {}
            native = native_turns(server, [project.thread]).get(project.thread)
            state = thread_state(row, latest, native)
            if state == "completed" and latest.get("status") == "interrupted":
                # An unloaded reader can synthesize a stop. Only thread_state's
                # matching, completed native turn may supersede it.
                latest = dict(latest, status=state)
                row = dict(row, turns=row["turns"][:-1] + [latest])
            return row, latest, state, server.env

    def _submit(self, reader, project, goal, stream, authorize):
        row, tip, status, env = self._read(reader, project)
        if status in ("running", "input", "approval"):
            return None
        thread = project.thread
        require(str(uuid.UUID(thread)) == thread, "native_target")
        title = display_title(row)
        route = "/local/" + thread
        current = _route(env)
        require(current and title and tip.get("id"), "native_target")
        if current != route:
            authorize()
            opened = self.window("navigate", thread, title)
            require(opened != "native_closed", "native_closed")
            require(opened == "opened", "native_target")
            deadline = time.monotonic() + 8
            while _route(env) != route:
                authorize()
                require(time.monotonic() < deadline, "native_target")
                time.sleep(0.2)

        def validate():
            _, latest, state, _ = self._read(reader, project)
            authorize()
            require(latest.get("id") == tip["id"] and state not in ("running", "input", "approval")
                    and _route(env) == route, "native_target")

        authorize()
        result = self.window("send", thread, title, validate=validate, goal=goal,
                             checkpoint=lambda: stream.checkpoint({}))
        if result == "busy" and not stream.submitting:
            return None
        if result in ("native_closed", "native_input", "native_draft", "native_target"):
            raise ProjectStop(result)
        require(result == "invoked", "native_verify" if stream.submitting else "native_input")
        return {tip["id"]}

    def send(self, reader, project, goal, stream, authorize, started, queued):
        try:
            while True:
                authorize()
                with self.lock:
                    authorize()
                    prior = self._submit(reader, project, goal, stream, authorize)
                if prior is not None:
                    break
                queued("active")
                time.sleep(1.5)
            return self._observe(reader, project, goal, stream, authorize, started, prior)
        except ProjectStop as exc:
            if stream.submitting and not stream.turn and str(exc) != "native_input":
                raise ProjectStop("native_verify") from None
            raise
        except Exception:
            raise ProjectStop("native_verify" if stream.submitting else "native_input") from None

    def _observe(self, reader, project, goal, stream, authorize, started, prior):
        deadline = time.monotonic() + 35
        heartbeat = time.monotonic()
        while True:
            authorize()
            try:
                row, latest, status, _ = self._read(reader, project, prior)
            except (OSError, TimeoutError):
                require(time.monotonic() < deadline, "native_verify")
                time.sleep(1)
                continue
            authorize()
            turn = latest.get("id")
            if turn and turn not in prior:
                users = [i for i in latest.get("items", []) if i.get("type") == "userMessage"]
                if users:
                    content = users[0].get("content") or []
                    require(len(users) == len(content) == 1 and content[0].get("type") == "text"
                            and content[0].get("text") == goal, "native_verify")
                    if not stream.turn:
                        stream.checkpoint(dict(turn=turn))
                        started()
                    require(stream.turn == turn, "native_verify")
                    if status == "completed":
                        return saved_reply(row, turn, users[0].get("clientId"),
                                           hashlib.sha256(goal.encode()).hexdigest())
                    require(status not in ("failed", "interrupted"), "project_incomplete")
                    if status in ("input", "approval", "running"):
                        deadline = time.monotonic() + 35
                        if time.monotonic() - heartbeat >= 15:
                            stream.emit("running", turn_id=turn)
                            heartbeat = time.monotonic()
            require(time.monotonic() < deadline, "native_verify")
            time.sleep(1 if stream.turn else 0.4)

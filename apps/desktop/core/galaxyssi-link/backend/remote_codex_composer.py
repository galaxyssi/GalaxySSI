"""Submit to a loaded Codex owner or the verified Windows editor, never both."""
from __future__ import annotations

import base64
from collections import OrderedDict
from contextlib import closing, contextmanager
import ctypes
from dataclasses import dataclass
import hashlib
import json
import logging
import os
from pathlib import Path
import sqlite3
import subprocess
import threading
import time
import uuid

from codex_voice_project import ProjectStop, require, saved_reply
from remote_codex_content import thread_state
from remote_codex_hint_vision import CAPTURE, PaintedSuggestions
from remote_codex_listener import Submission
from remote_codex_native import display_title, native_turns


def _prompt_digest(text):
    # Native editors can serialize a final paragraph break. Never rewrite the sent input.
    normalized = text.replace("\r\n", "\n").replace("\r", "\n").rstrip("\n")
    return hashlib.sha256(normalized.encode()).digest()


@dataclass(frozen=True)
class NativeProof:
    prior: str
    digest: bytes
    receipt: Submission | None

    def matches(self, turn, *, verified_turn=None):
        turn_id = turn.get("id")
        if not isinstance(turn_id, str) or not turn_id.strip() or turn_id == self.prior:
            return False
        receipt = self.receipt
        if receipt and receipt.turn is not None and turn_id != receipt.turn:
            return False
        users = [item for item in turn.get("items") or [] if item.get("type") == "userMessage"]
        if not users or (len(users) > 1 and turn_id != verified_turn and not (receipt and receipt.turn == turn_id)):
            return False
        client = users[0].get("clientId")
        # A lost RPC acknowledgement requires the original client ID, even for identical text.
        if receipt and (receipt.turn is None or client is not None) and client != receipt.client:
            return False
        content = users[0].get("content") or []
        return (len(content) == 1 and content[0].get("type") == "text"
                and isinstance(content[0].get("text"), str)
                and _prompt_digest(content[0]["text"]) == self.digest)


def _route(env):
    home = env.get("CODEX_HOME") or Path(env.get("USERPROFILE") or Path.home()) / ".codex"
    path = Path(home) / ".codex-global-state.sqlite"
    try:
        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=0.25)) as db:
            rows = db.execute("SELECT value FROM settings WHERE scope LIKE 'electron-owner-atoms:%' "
                              "AND key='desktop-last-route-v1'").fetchmany(2)
        if len(rows) == 1:
            location = json.loads(rows[0][0])
            route = location.get("route") if isinstance(location, dict) else location
            if isinstance(route, str) and route.startswith("/"):
                return route
    except (sqlite3.Error, ValueError, TypeError, OSError, AttributeError):
        pass
    return None


# Values travel on the private pipe, not on the command line or the clipboard.
# Pause before editing and again before Invoke, so the parent can validate the
# current thread UUID and pairing at both points. Never send a global keystroke.
_WINDOW_BASE = r"""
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
"""

_THREAD_EDITOR = r"""
# MainWindowHandle can be the floating voice bar. Only the signed process's
# unique app document owns the local route; window titles are presentation.
function threadPage($windows) {
    $pages = @(foreach ($win in $windows) {
        if ($win.Current.ClassName -ne 'Chrome_WidgetWin_1') { continue }
        foreach ($doc in $win.FindAll($d,(ct $t::Document))) {
            if ($doc.Current.AutomationId -ne 'RootWebArea') { continue }
            $url = $null
            if ($doc.TryGetCurrentPattern([Windows.Automation.ValuePattern]::Pattern,[ref]$url) -and
                    $url.Current.Value -ceq 'app://-/index.html') {
                [pscustomobject]@{doc=$doc; handle=[IntPtr]$win.Current.NativeWindowHandle}
            }
        }
    })
    if ($pages.Count -ne 1 -or !$pages[0].handle -or $pages[0].doc.Current.IsOffscreen) { finish 'native_target' }
    return $pages[0]
}
function hintPanel($e) {
    $panel = $w.GetParent($e)
    if ($panel.Current.ClassName -match '(^|\s)ComposerLayoutBody') { $panel = $w.GetParent($panel) }
    if ($panel.Current.ClassName -match '(^|\s)contents(\s|$)' -and
        $w.GetParent($panel).Current.ClassName -match '(^|\s)thread-scroll-container(\s|$)') { return $panel }
}
function currentEditor {
    $windows = $u::RootElement.FindAll([Windows.Automation.TreeScope]::Children,
        [Windows.Automation.PropertyCondition]::new($u::ProcessIdProperty,$app.Id))
    $page = threadPage $windows
    if ($script:ownerHandle -and ($script:ownerHandle -ne $page.handle -or
        ![Windows.Automation.Automation]::Compare($script:ownerDoc,$page.doc))) { finish 'native_target' }
    $script:ownerHandle = $page.handle
    $script:ownerDoc = $page.doc
    $edits = @($page.doc.FindAll($d,(ct $t::Edit)) | Where-Object {
        $_.Current.ClassName -match '^ProseMirror(\s|$)' -and $_.Current.IsEnabled -and
        !$_.Current.IsOffscreen -and !$_.Current.IsPassword -and
        (hintPanel $_) -and (@(primary $_).Count -eq 1 -or (($req.op -eq 'steer' -or $clicked) -and @(primary $_).Count -eq 2))
    })
    if ($edits.Count -ne 1) { finish 'native_input' }
    return $edits[0]
}
"""

# Dot is a separate editor inside thread-pane, not the project composer.
_DOT_EDITOR = r"""
$ownerHandle = $app.MainWindowHandle
function hintPanel($e) { $w.GetParent($e) }
function currentEditor {
    $root = $u::FromHandle($ownerHandle)
    $edits = @($root.FindAll($d,(ct $t::Edit)) | Where-Object {
        $_.Current.ClassName -match '^ProseMirror(\s|$)' -and $_.Current.IsEnabled -and
        !$_.Current.IsOffscreen -and !$_.Current.IsPassword -and
        $w.GetParent((hintPanel $_)).Current.ClassName -match '^thread-pane(\s|$)' -and
        (@(primary $_).Count -eq 1 -or ($req.op -eq 'send' -and @(primary $_).Count -eq 2))
    })
    if ($edits.Count -ne 1) { finish 'dot_closed' }
    return $edits[0]
}
function dotPlaceholder($e,$s) {
    if ($s -notmatch '^(Send a message|Send message|Message|\u53d1\u9001\u6d88\u606f|\u6d88\u606f)[.\u2026]*$') {return $false}
    $button = @(primary $e)[0]
    if ($button.Current.IsEnabled -or $button.Current.Name -notmatch '^(Send|\u53d1\u9001)') {return $false}
    $parts = $e.FindAll($d,(ct $t::Text))
    return ($parts.Count -eq 2 -and $parts[0].Current.Name -ceq $s -and
        $parts[1].Current.ClassName -eq 'ProseMirror-trailingBreak')
}
"""

_EDITOR_COMMON = r"""
function valueOf($e) { $e.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern) }
function buttons($e) {
    $panel = hintPanel $e
    $panel.FindAll($d,(ct $t::Button))
}
function primary($e) {
    buttons $e | Where-Object {
        !$_.Current.IsOffscreen -and $_.Current.ClassName -match '(^|\s)(size-token-button-composer|bg-composer-primary)(\s|$)'
    }
}
function normalized($s) {
    $lf = [string][char]10
    $cr = [string][char]13
    ([string]$s).Replace($cr+$lf,$lf).Replace($cr,$lf).TrimEnd([char]10)
}
function noAttachments($e) {
    foreach ($btn in (buttons $e)) {
        if ($btn.Current.Name -match '^(Remove (attachment|image|file)|\u79fb\u9664(\u9644\u4ef6|\u56fe\u7247|\u6587\u4ef6))') {
            finish 'native_draft'
        }
    }
}
function emptyEditor($e) {
    $pattern = valueOf $e
    if ($pattern.Current.IsReadOnly) { finish 'native_input' }
    $s = normalized $pattern.Current.Value
    if ($s.Length -and ($req.thread -ne '@dot' -or !(dotPlaceholder $e $s))) { finish 'native_draft' }
    noAttachments $e
}
$edit = currentEditor
"""

_SCRIPT = _WINDOW_BASE + _THREAD_EDITOR + _EDITOR_COMMON
_DOT_SCRIPT = _WINDOW_BASE + _DOT_EDITOR + _EDITOR_COMMON

_HINT = r"""
if ($req.op -eq 'hint') {
    emptyEditor $edit
    $hint = ''
    $bounds = $edit.Current.BoundingRectangle
    $inline = @()
    foreach ($x in (hintPanel $edit).FindAll($d,[Windows.Automation.Condition]::TrueCondition)) {
        $info = $x.Current
        if ($info.IsOffscreen -or !$bounds.IntersectsWith($info.BoundingRectangle)) { continue }
        if ($info.ClassName -match '(ghost[-_]?text|prompt[-_]?suggestion|inline[-_]?suggestion|placeholder|prediction|cumberbatch)') {
            $hint = $x.Current.Name
            if (!$hint) {
                $hint = ($x.FindAll($d,(ct $t::Text)) | ForEach-Object { $_.Current.Name }) -join ''
            }
            if ($hint) { break }
        }
        # Chromium may expose inline ghost text as an unlabelled StaticText.
        if ($info.ControlType -eq $t::Text -and $info.Name -and $bounds.Contains($info.BoundingRectangle) -and
            $info.BoundingRectangle.Width -gt 0 -and $info.Name -notmatch '^(Tab|Enter)$') {
            $inline += $info.Name
        }
    }
    if (!$hint -and $inline.Count -eq 1) { $hint = $inline[0] }
    if (!$hint) { $hint = $edit.Current.HelpText }
    if (!$hint) { $hint = $edit.Current.Name }
    if (![Windows.Automation.Automation]::Compare($edit,(currentEditor))) { finish 'native_target' }
    emptyEditor $edit
    if ($hint.Length -gt 16000) { finish 'empty' }
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes([string]$hint))
    [Console]::WriteLine("label:"+$ownerHandle.ToInt64()+":"+$b64)
    if ([Console]::ReadLine() -ne 'capture') { exit }
}
"""

_SUBMIT = r"""
$steering = $req.op -eq 'steer'
if (!$steering -and $req.op -ne 'send') { finish 'native_input' }
function draftText($e) {
    noAttachments $e
    $v = valueOf $e
    if ($v.Current.IsReadOnly) { finish 'native_input' }
    $s = [string]$v.Current.Value
    if ($req.thread -eq '@dot' -and (dotPlaceholder $e (normalized $s))) { return '' }
    if ($s.Length -gt 16000) { finish 'native_draft' }
    return $s
}
function idle($e) {
    foreach ($b in (primary $e)) {
        if (!$steering -and $req.thread -ne '@dot' -and $b.Current.Name -match '^(\u505c\u6b62|Stop(\s|$))') { finish 'busy' }
    }
}
function submitAction($e) {
    $send = '^(Send( message| prompt)?|Submit|\u53d1\u9001(\u6d88\u606f|\u63d0\u793a\u8bcd)?|\u63d0\u4ea4)(\s*\(.*\))?$'
    $now = '^(Steer( now| conversation| turn)?|Send now|\u5f15\u5bfc(\u5bf9\u8bdd)?|\u7acb\u5373\u5f15\u5bfc|\u7acb\u5373\u53d1\u9001|\u8c03\u6574\u65b9\u5411|\u7acb\u5373\u8ffd\u52a0)(\s*\(.*\))?$'
    $buttons = @(primary $e | Where-Object {
        $_.Current.IsEnabled -and ((!$steering -and $_.Current.Name -match $send) -or
            (($steering -or $req.thread -eq '@dot') -and $_.Current.Name -match $now))
    })
    if ($buttons.Count -eq 1) { return $buttons[0] }
}
idle $edit
$saved = draftText $edit
if ($saved.Length) {
    [Console]::WriteLine('draft:'+ [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($saved)))
} else { [Console]::WriteLine('ready') }
$data = readLineJson
if (!$data.goal) { finish 'native_input' }
$current = currentEditor
if (![Windows.Automation.Automation]::Compare($edit,$current)) { finish 'native_target' }
idle $current
$pattern = valueOf $current
if (![string]::Equals($saved,(draftText $current))) { finish 'draft_changed' }
function sendButton {
    $e = currentEditor
    if (![Windows.Automation.Automation]::Compare($edit,$e)) { finish 'native_target' }
    if ((normalized (valueOf $e).Current.Value) -cne (normalized $data.goal)) { finish 'native_write' }
    noAttachments $e
    submitAction $e
}
function waitButton {
    for ($i=0; $i -lt 12; $i++) {
        Start-Sleep -Milliseconds 90
        if (sendButton) { return $true }
    }
    return $false
}
function notifyEditor($text) {
if (!('EditorInput' -as [type])) {
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class EditorInput {
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll",CharSet=CharSet.Unicode)] static extern IntPtr SendMessageTimeoutW(
        IntPtr h, uint msg, IntPtr ch, IntPtr lp, uint flags, uint timeout, out IntPtr result);
    public static bool ReplaceCharacter(IntPtr win,char c) {
        if(char.IsControl(c) || char.IsSurrogate(c) || win==IntPtr.Zero || GetForegroundWindow()!=win) return false;
        IntPtr r;
        if(SendMessageTimeoutW(win,0x102,(IntPtr)c,(IntPtr)1,2,250,out r)==IntPtr.Zero) return false;
        return true;
    }
}
'@
}
if (![Windows.Automation.Automation]::Compare($current,(currentEditor))) {finish 'native_target'}
if ((normalized $pattern.Current.Value) -cne (normalized $text)) {finish 'native_write'}
$current.SetFocus()
Start-Sleep -Milliseconds 80
if (![Windows.Automation.Automation]::Compare($current,$u::FocusedElement)) {finish 'native_button'}
$doc = $current.GetCurrentPattern([Windows.Automation.TextPattern]::Pattern).DocumentRange
$ch = [regex]::Match($text,'[^\p{C}\p{M}\s]',[Text.RegularExpressions.RegexOptions]::RightToLeft).Value
if (!$ch) {finish 'native_button'}
$range = $doc.FindText($ch,$true,$false)
if (!$range -or $range.GetText(-1) -cne $ch) {finish 'native_button'}
$range.Select()
Start-Sleep -Milliseconds 65
if (![Windows.Automation.Automation]::Compare($current,$u::FocusedElement)) {finish 'native_button'}
if ((normalized $pattern.Current.Value) -cne (normalized $text)) {finish 'native_write'}
$selection = @($current.GetCurrentPattern([Windows.Automation.TextPattern]::Pattern).GetSelection())
if ($selection.Count -ne 1 -or $selection[0].GetText(-1) -cne $ch) {finish 'native_button'}
if (![EditorInput]::ReplaceCharacter($ownerHandle,[char]$ch)) {finish 'native_button'}
Start-Sleep -Milliseconds 200
}
function finish($result) { $script:outcome = $result; throw 'stop' }
$outcome = 'native_write'
$clicked = $false
try {
$stale = $false
if ($saved.Length -and !$data.existing) {
    $pattern.SetValue('')
    # A stale enabled button could still submit the original ProseMirror state.
    for ($i=0; $i -lt 12; $i++) {
        Start-Sleep -Milliseconds 75
        if (!(submitAction $current)) { break }
    }
    $stale = $i -eq 12
    if ($stale -and !$ownerHandle) { finish 'native_draft' }
    if (![Windows.Automation.Automation]::Compare($edit,(currentEditor))) { finish 'native_target' }
    if (normalized (draftText $current)) { finish 'native_draft' }
}
if (!$data.existing) { $pattern.SetValue([string]$data.goal) }
if ($stale -or !(waitButton)) {
    $buttons = @(primary $current)
    if (!$stale -and ($buttons.Count -ne 1 -or $buttons[0].Current.IsEnabled)) { finish 'native_button' }
    [Console]::WriteLine('staged')
    if ([Console]::ReadLine() -ne 'notify') { finish 'native_target' }
    if ($stale -or !(sendButton)) {
        try { notifyEditor $data.goal } catch { finish 'native_button' }
        if (!(waitButton)) { finish 'native_button' }
    }
}
[Console]::WriteLine('filled')
if ([Console]::ReadLine() -ne 'go') { finish 'native_target' }
$button = sendButton
if (!$button) { finish 'native_button' }
$clicked = $true
$outcome = 'native_verify'
$button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
$outcome = 'invoked'
} catch {}
$result = $outcome
if ($data.restore -or !$clicked -or $data.existing) {
    try {
        for ($i=0; $i -lt 25; $i++) {
            if (![Windows.Automation.Automation]::Compare($edit,(currentEditor))) { break }
            $now = draftText $edit
            if (!$clicked -or !(normalized $now)) { break }
            if ((normalized $now) -cne (normalized $data.goal)) { break }
            Start-Sleep -Milliseconds 80
        }
        if (!$clicked -or $data.restore) {
            [Console]::WriteLine('restore')
            $answer = [Console]::ReadLine()
            if ($answer -and [Windows.Automation.Automation]::Compare($edit,(currentEditor))) {
                $v = normalized (draftText $edit)
                if (!$v -or (!$clicked -and $v -ceq (normalized $data.goal))) {
                    $original = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($answer.Substring(1)))
                    $pattern.SetValue($original)
                    Start-Sleep -Milliseconds 100
                    if ($original -and $ownerHandle -and !(submitAction $edit)) {
                        try { notifyEditor $original } catch {}
                    }
                    if ((normalized (draftText $edit)) -ceq (normalized $original)) { $result = 'restored:'+$result }
                }
            }
        } elseif ($i -eq 25) {
            $result = 'native_verify'
        }
    } catch {}
}
[Console]::WriteLine($result)
"""


def _foreground(hwnd):
    foreground = ctypes.windll.user32.GetForegroundWindow
    foreground.restype = ctypes.c_void_p
    return bool(hwnd) and foreground() == hwnd


def _read_hint(state, exchange, validate, dot=False):
    if not state.startswith("label:"):
        return state
    _, handle, label = state.split(":", 2)
    if _is_suggestion(base64.b64decode(label, validate=True).decode().strip(), dot):
        return "hint:" + label
    if not validate or not _foreground(int(handle)) or not validate():
        return "empty"
    # Recheck pairing and route just before the empty-editor capture.
    if exchange("capture") != "ready" or not _foreground(int(handle)) or not validate():
        return "empty"
    result = exchange("read")
    if not result.startswith("frame:") or not _foreground(int(handle)) or not validate():
        return "empty"
    return "frame:" + handle + ":" + result[6:]


@contextmanager
def after_desktop_send():
    """Only a definite pre-invoke failure can return the second message as unsent."""
    try:
        yield
    except ProjectStop as exc:
        if str(exc) in ("native_verify", "project_unconfirmed"):
            raise
        raise ProjectStop("native_draft_partial") from None


@dataclass(repr=False)
class DraftPlan:
    """One explicit use of the current editor; never read a displaced draft from cache."""
    mode: str
    actual: str = ""

    def prepare(self, encoded, phone):
        require(self.mode in ("merge", "separate"), "native_draft_mode")
        desktop = base64.b64decode(encoded, validate=True).decode()
        require(desktop.strip(), "native_draft_empty")
        self.actual = desktop if self.mode == "separate" else desktop.rstrip("\r\n") + "\n\n" + phone
        require(len(self.actual.encode("utf-16le")) <= 32000, "native_draft_long")


def _write_editor(state, exchange, validate, goal, checkpoint, draft):
    """Keep native drafts on the private pipe, never in requests, hints, logs or clipboard."""
    if state != "ready" and not state.startswith("draft:"):
        return state
    cache, key, same_target, *options = draft
    plan = options[0] if options else None
    validate()
    pending = cache.get(key, [])
    encoded = state[6:] if state.startswith("draft:") else ""
    if plan:
        plan.prepare(encoded, goal)
        goal = plan.actual
    elif state.startswith("draft:"):
        require(encoded, "native_draft")
        # A newer draft takes priority. An earlier displaced one stays local
        # until this particular editor is free, without blocking another send.
        if not pending or pending[-1] != encoded:
            pending = [*pending, encoded]

    def finish(reply):
        if reply == "restore":
            # Neither a changed turn nor an ambiguous acknowledgement permits
            # replay. Only put text back into the same native conversation.
            # The helper requests rollback on a failed edit, but never restores
            # a desktop draft deliberately consumed by a successful send.
            original = encoded if plan else pending[-1] if pending else ""
            reply = exchange(":" + original if same_target() else "")
            if reply.startswith("restored:"):
                if plan:
                    return reply.removeprefix("restored:")
                if len(pending) > 1:
                    cache[key] = pending[:-1]
                else:
                    cache.pop(key, None)
                return reply.removeprefix("restored:")
        return reply

    previous = cache.get(key)
    if pending:
        cache[key] = pending
    packet = dict(goal=goal, restore=bool(pending) and not plan)
    if plan and plan.mode == "separate":
        packet["existing"] = True
    state = exchange(json.dumps(packet))
    if state == "draft_changed":
        if previous:
            cache[key] = previous
        else:
            cache.pop(key, None)
        return "native_draft"
    for step, action in (("staged", "notify"), ("filled", "go")):
        if state != step:
            continue
        try:
            validate()
            if action == "go":
                checkpoint()
        except Exception:
            # Allow rollback before the parent tears down the UI helper.
            finish(exchange("cancel"))
            raise
        state = exchange(action)
    return finish(state)


def _window(op, thread, title, *, validate=None, goal=None, checkpoint=None, draft=None):
    require(not os.getenv("GALAXYSSI_TEST_MODE") and not os.getenv("GALAXYSSI_TEST_ROOT"), "native_closed")
    cmd = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    # Read probes never load the editor write/submit code.
    script = (_DOT_SCRIPT if thread == "@dot" else _SCRIPT) + (_HINT + CAPTURE if op == "hint" else _SUBMIT)
    encoded = base64.b64encode(script.encode("utf-16-le")).decode("ascii")
    with subprocess.Popen([str(cmd), "-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", encoded],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          creationflags=subprocess.CREATE_NO_WINDOW) as child:
        timer = threading.Timer(60 if op in ("send", "steer") else 25, child.kill)
        timer.daemon = True
        timer.start()

        def exchange(line):
            child.stdin.write(line.encode("ascii") + b"\n")
            child.stdin.flush()
            return child.stdout.readline(701000 if op == "hint" else 90000).decode("ascii").strip()

        try:
            state = exchange(json.dumps(dict(op=op, thread=thread)))
            if op == "hint":
                return _read_hint(state, exchange, validate, thread == "@dot")
            if op not in ("send", "steer"):
                return state
            return _write_editor(state, exchange, validate, goal, checkpoint, draft)
        finally:
            timer.cancel()
            if child.poll() is None:
                child.kill()


def _is_suggestion(text, dot=False):
    key = "".join(text.casefold().split()).rstrip(".\u2026")
    if dot and key in ("message", "sendmessage", "sendamessage", "messagedot", "dot",
                       "\u6d88\u606f", "\u53d1\u9001\u6d88\u606f", "\u7ed9dot\u53d1\u6d88\u606f"):
        return False
    return 0 < len(text.strip()) <= 16000 and key not in (
        "codex", "prompt", "message", "askanything", "codexeditor", "messagecodex",
        "workwithcodex", "\u548ccodex\u4e00\u8d77\u5de5\u4f5c")


class NativeComposer:
    """Serialize window use only. Execution and readback stay per-thread."""

    def __init__(self, window=_window, *, listener=None):
        self.window = window
        self.drafts = {}  # Only while a draft is displaced; protected by the editor lock.
        self.listener = listener
        self.lock = threading.Lock()
        self.hint_lock = threading.Lock()
        self.cached = OrderedDict()
        self.painted = PaintedSuggestions()
        self.visible = OrderedDict()
        self.probing = False

    def pause_hint(self, owner):
        with self.hint_lock:
            if owner in self.visible:
                self.visible[owner] = None

    def hint(self, thread, row, env, owner, head, active):
        # Keep a suggestion across focus changes, never across grants or new turns.
        title = display_title(row)
        key = owner, thread
        revision = head["revision"]
        route = thread if thread.startswith("/dots/") else "/local/" + thread
        visible = not head["busy"] and _route(env) == route
        with self.hint_lock:
            now = time.monotonic()
            self.visible[owner] = (thread, revision) if visible else None
            self.visible.move_to_end(owner)
            if len(self.visible) > 24:
                self.visible.popitem(last=False)
            old = self.cached.get(key)
            if old and (old[0] != revision or now >= old[1] + 600 or head["busy"]
                        or (thread.startswith("/dots/") and not visible)):
                self.cached.pop(key)
                old = None
            if visible and not self.probing and (not old or now >= old[1] + (5 if old[2] else 1)):
                self.probing = True
                threading.Thread(target=self._probe, args=(key, title, revision, env, active), daemon=True).start()
            return old[2] if old else ""

    def _probe(self, key, title, revision, env, active):
        text = None
        try:
            _, thread = key
            dot = thread.startswith("/dots/")
            route = thread if dot else "/local/" + thread
            editor = "@dot" if dot else thread
            def valid():
                with self.hint_lock:
                    current = self.visible.get(key[0])
                return current == (thread, revision) and active() and _route(env) == route
            if not valid():
                return
            state = self.window("hint", editor, title, validate=valid)
            if not valid():
                return
            if state in ("empty", "native_draft"):
                text = ""
            elif state.startswith("hint:"):
                candidate = base64.b64decode(state[5:], validate=True).decode().strip()
                text = candidate if _is_suggestion(candidate, dot) else ""
            elif state.startswith("frame:"):
                _, handle, frame = state.split(":", 2)
                def live():
                    return _foreground(int(handle)) and valid()
                candidate = self.painted.resolve((key, revision), frame, live)
                if not live():
                    return
                # The user may have typed, or the suggestion changed while vision ran.
                if candidate and self.window("hint", editor, title, validate=valid) != state:
                    with self.hint_lock:
                        self.cached.pop(key, None)
                    return
                if valid():
                    text = candidate if _is_suggestion(candidate, dot) else ""
        except (OSError, ValueError, KeyError, ProjectStop):
            pass
        finally:
            with self.hint_lock:
                self.probing = False
                if text is not None and self.visible.get(key[0]) == (thread, revision):
                    self.cached[key] = (revision, time.monotonic(), text)
                    self.cached.move_to_end(key)
                    while len(self.cached) > 16:
                        self.cached.popitem(last=False)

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

    def _open_thread(self, env, thread, title, authorize):
        require(str(uuid.UUID(thread)) == thread, "native_target")
        route = "/local/" + thread
        current = _route(env)
        require(current, "native_target")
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
        return route

    def steer(self, reader, project, expected, goal, authorize, *, mode="phone"):
        with self.lock:
            plan = DraftPlan(mode) if mode != "phone" else None
            self._steer_once(reader, project, expected, goal, authorize, plan)
            if mode == "separate":
                with after_desktop_send():
                    self._steer_once(reader, project, expected, goal, authorize, None)

    def _steer_once(self, reader, project, expected, goal, authorize, plan):
        """Use only the owner of the active turn. No new writer, Enter key or queue fallback."""
        authorize()
        row, tip, status, env = self._read(reader, project, {expected})
        require(tip.get("id") == expected, "steer_stale")
        require(status not in ("approval", "input"), "steer_unavailable")
        invoked = False

        def checkpoint(_=None):
            nonlocal invoked
            authorize()
            invoked = True

        if self.listener and not plan:
            try:
                receipt = self.listener(env, project, expected, goal, authorize, checkpoint, steer=True)
            except ProjectStop:
                raise
            except Exception:
                require(not invoked, "native_verify")
                receipt = None
            if receipt == "steered":
                return
            require(not invoked and receipt is None, "native_verify")

        thread = project.thread
        require(status == "running", "steer_stale")
        route = self._open_thread(env, thread, display_title(row), authorize)

        def validate():
            authorize()
            require(_route(env) == route, "native_target")
            _, latest, state, _ = self._read(reader, project)
            require(latest.get("id") == expected and state == "running", "steer_stale")
            authorize()
            require(_route(env) == route, "native_target")

        def users(turn):
            return [item for item in turn.get("items", []) if item.get("type") == "userMessage"]

        before = users(tip)
        validate()
        try:
            result = self.window("steer", thread, display_title(row), goal=goal,
                                 validate=validate, checkpoint=checkpoint,
                                 draft=(self.drafts, route, lambda: _route(env) == route, plan))
            if not invoked:
                raise ProjectStop(result if result in ("native_draft", "native_closed", "native_target")
                                  else "steer_unavailable")
            require(result == "invoked", "native_verify")
            for attempt in range(12):
                if attempt:
                    time.sleep(0.35)
                authorize()
                _, latest, _, _ = self._read(reader, project, {expected})
                require(latest.get("id") == expected, "native_verify")
                current = users(latest)
                if len(current) > len(before):
                    require(current[:len(before)] == before, "native_verify")
                    content = current[len(before)].get("content") or []
                    require(len(content) == 1 and content[0].get("type") == "text"
                            and _prompt_digest(content[0]["text"]) == _prompt_digest(plan.actual if plan else goal),
                            "native_verify")
                    return
            raise ProjectStop("native_verify")
        except Exception as exc:
            if invoked:
                raise ProjectStop("native_verify") from None
            if isinstance(exc, ProjectStop):
                raise
            raise ProjectStop("steer_unavailable") from None

    def _submit(self, reader, project, goal, stream, authorize, remember, plan=None, after=None):
        row, tip, status, env = self._read(reader, project)
        if after:
            require(tip.get("id") == after, "steer_stale")
        if status in ("running", "input", "approval"):
            return None
        thread = project.thread
        require(str(uuid.UUID(thread)) == thread, "native_target")
        require(tip.get("id"), "native_target")
        if self.listener and not plan:
            authorize()
            try:
                receipt = self.listener(env, project, tip["id"], goal, authorize, stream.checkpoint)
            except ProjectStop:
                raise
            except Exception as exc:
                require(not stream.submitting, "native_verify")
                logging.getLogger(__name__).info("Local Codex listener unavailable: %s", type(exc).__name__)
                receipt = None
            if receipt == "busy":
                return None
            if receipt is not None:
                logging.getLogger(__name__).info("Codex submission via local listener; verifying original thread")
                proof = NativeProof(tip["id"], _prompt_digest(goal), receipt)
                remember(proof)
                return proof
            require(not stream.submitting, "native_verify")

        title = display_title(row)
        route = self._open_thread(env, thread, title, authorize)

        def validate():
            require(_route(env) == route, "native_target")
            _, latest, state, _ = self._read(reader, project)
            authorize()
            require(latest.get("id") == tip["id"] and state not in ("running", "input", "approval")
                    and _route(env) == route, "native_target")

        proof = None

        def checkpoint():
            # The click may succeed even if the window helper loses its acknowledgement.
            nonlocal proof
            proof = NativeProof(tip["id"], _prompt_digest(plan.actual if plan else goal), None)
            stream.checkpoint({})
            remember(proof)

        authorize()
        result = self.window("send", thread, title, validate=validate, goal=goal, checkpoint=checkpoint,
                             draft=(self.drafts, route, lambda: _route(env) == route, plan))
        if result == "busy" and not stream.submitting:
            return None
        if result in ("native_closed", "native_input", "native_draft", "native_target", "native_write", "native_button"):
            logging.getLogger(__name__).info("Codex native submission stopped before invoke: %s", result)
            raise ProjectStop(result)
        require(result == "invoked" and proof, "native_verify" if stream.submitting else "native_input")
        logging.getLogger(__name__).info("Codex submission via native editor; verifying original thread")
        return proof

    def send(self, reader, project, goal, stream, authorize, started, queued, remember, *, mode="phone"):
        plan = DraftPlan(mode) if mode != "phone" else None
        separate = mode == "separate"
        try:
            while True:
                authorize()
                with self.lock:
                    authorize()
                    # A receipt for only the computer draft must never acknowledge the phone message.
                    submission = self._submit(reader, project, goal, stream, authorize,
                                              (lambda _: None) if separate else remember, plan)
                    if submission is not None and separate:
                        turn, status = self._observe(reader, project, stream, authorize, started,
                                                     submission, first_only=True)
                        with after_desktop_send():
                            if status == "running":
                                self._steer_once(reader, project, turn, goal, authorize, None)
                                stream.checkpoint(dict(turn=turn))
                                remember(submission)
                                started()
                            else:
                                require(status == "completed", "steer_unavailable")
                                submission = self._submit(reader, project, goal, stream, authorize,
                                                          remember, after=turn)
                                require(submission, "steer_stale")
                if submission is not None:
                    break
                queued("active")
                time.sleep(1.5)
            return self._observe(reader, project, stream, authorize, started, submission)
        except ProjectStop as exc:
            if stream.submitting and not stream.turn and str(exc) not in (
                    "native_input", "native_button", "native_write", "native_draft_partial"):
                raise ProjectStop("native_verify") from None
            raise
        except Exception:
            raise ProjectStop("native_verify" if stream.submitting else "native_input") from None

    def _observe(self, reader, project, stream, authorize, started, proof, *, first_only=False):
        prior = {proof.prior}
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
            if isinstance(turn, str) and turn.strip() and turn not in prior:
                require(not stream.turn or turn == stream.turn, "native_verify")
                users = [i for i in latest.get("items", []) if i.get("type") == "userMessage"]
                if users:
                    require(proof.matches(latest, verified_turn=stream.turn), "native_verify")
                    if first_only:
                        return turn, status
                    if not stream.turn:
                        stream.checkpoint(dict(turn=turn))
                        started()
                    if status == "completed":
                        # Bind the final read to the exact stored bytes verified above.
                        stored = users[0]["content"][0]["text"]
                        return saved_reply(row, turn, users[0].get("clientId"),
                                           hashlib.sha256(stored.encode()).hexdigest(), interactive=True)
                    require(status not in ("failed", "interrupted"), "project_incomplete")
                    if status in ("input", "approval", "running"):
                        deadline = time.monotonic() + 35
                        if time.monotonic() - heartbeat >= 15:
                            stream.emit("running", turn_id=turn)
                            heartbeat = time.monotonic()
            require(time.monotonic() < deadline, "native_verify")
            time.sleep(1 if stream.turn else 0.4)

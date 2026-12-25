"""Separate, read-only Windows Dot badge and on-demand conversation snapshots."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import threading
import time

from codex_voice_project import ProjectStop, require


_WINDOWS = r"""
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$u = [Windows.Automation.AutomationElement]
$child = [Windows.Automation.TreeScope]::Children
$desc = [Windows.Automation.TreeScope]::Descendants
$type = [Windows.Automation.ControlType]
$lists = [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty, $type::List)
$items = [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty, $type::ListItem)
$apps = Get-Process -Name Codex,ChatGPT -ErrorAction SilentlyContinue | Where-Object {
    [long]$_.MainWindowHandle -ne 0 -and
    $_.Path -like "$env:ProgramFiles\WindowsApps\OpenAI.Codex_*__2p2nqsd0c76g0\app\*.exe"
}
"""

# Badge polling never reads message bodies or activates the conversation.
_BADGE = _WINDOWS + r"""
foreach ($app in $apps) {
    $root = $u::FromHandle($app.MainWindowHandle)
    foreach ($list in $root.FindAll($desc, $lists)) {
        $nav = [Windows.Automation.TreeWalker]::ControlViewWalker.GetParent($list)
        if (!$nav -or $nav.Current.ClassName -notmatch '\bsidebar-foreground\b') { continue }
        $rows = $list.FindAll($child, $items)
        if ($rows.Count -ne 1) { continue }
        $label = $rows[0].Current.Name.Trim()
        if ($label -match '^dot\s*(?:未读消息|unread messages?)\s*[:：]\s*([0-9]{1,7})\s*(?:条)?$' -or
            $label -match '^dot[,: ]+\s*([0-9]{1,7})\s+unread messages?$') {
            [int]$Matches[1]
        } elseif ($label -eq 'Dot') {
            0
        }
    }
}
"""


# Use the same packaged process as the sidebar. Neither the target executable
# nor the URI is supplied by the phone. Automatic refreshes never run this.
_OPEN_DOT = _WINDOWS + r"""
if (@($apps).Count -ne 1) { return }
$app = @($apps)[0]
if ($app.Path -notmatch '\\WindowsApps\\OpenAI\.Codex_[^\\]+__2p2nqsd0c76g0\\app\\(ChatGPT|Codex)\.exe$') { return }
Start-Process -FilePath $app.Path -ArgumentList 'codex://dots'
'opened'
"""

_MESSAGES = _WINDOWS + r"""
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$all = [Windows.Automation.Condition]::TrueCondition
$walk = [Windows.Automation.TreeWalker]::ControlViewWalker
function control($t) { [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty, $t) }
function byClass($name) { [Windows.Automation.PropertyCondition]::new($u::ClassNameProperty, $name) }
function activeDot($root) {
    foreach ($list in $root.FindAll($desc, $lists)) {
        $nav = $walk.GetParent($list)
        if (!$nav -or $nav.Current.ClassName -notmatch '\bsidebar-foreground\b') { continue }
        $entries = $list.FindAll($child, $items)
        if ($entries.Count -ne 1 -or $entries[0].Current.Name.Trim() -ine 'Dot') { continue }
        $button = $entries[0].FindFirst($child, (control $type::Button))
        if ($button -and $button.Current.ClassName -match '\bsidebar-item\b' -and
            $button.Current.ClassName -match '(^|\s)text-emphasis(\s|$)') { return $true }
    }
    return $false
}
function linkText($node) {
    $label = $node.Current.Name
    $url = $node.GetCurrentPropertyValue([Windows.Automation.ValuePattern]::ValueProperty)
    if ($url -match '^https?://[^\s]+$' -and $label -and $url -ne $label) {
        return '[' + $label + '](' + $url + ')'
    }
    return $label
}
function addTable($node) {
    $table = $node.FindFirst($desc, (control $type::Table))
    if (!$table) { return }
    $grid = [Collections.ArrayList]::new()
    foreach ($line in $table.FindAll($child, (control $type::DataItem))) {
        $cells = foreach ($cell in $line.FindAll($child, (control $type::DataItem))) {
            $link = $cell.FindFirst($desc, (control $type::Hyperlink))
            if ($link -and $link.Current.Name -eq $cell.Current.Name) { linkText $link }
            else { [string]$cell.Current.Name }
        }
        if ($cells) { [void]$grid.Add(@($cells)) }
    }
    if ($grid.Count) { [void]$out.Add(@{role='dotTable'; cells=$grid}) }
}
function addText {
    if ($lines.Count) {
        [void]$out.Add(@{role=$role; text=($lines -join [char]10)})
        $lines.Clear()
    }
}
if (@($apps).Count -ne 1) { 'closed'; return }
$root = $u::FromHandle(@($apps)[0].MainWindowHandle)
if (!(activeDot $root)) { 'closed'; return }
$panels = @($root.FindAll($desc, (control $type::Group)) | Where-Object {
    $_.Current.ClassName -match '^messages-scroll\s' -and
    $walk.GetParent($_).Current.ClassName -match '^thread-pane\s'
})
if ($panels.Count -ne 1) { return }
$panel = $panels[0]
$out = [Collections.ArrayList]::new()
$lines = [Collections.ArrayList]::new()
$bodies = $panel.FindAll($desc, (byClass 'message-body'))
foreach ($body in $bodies) {
    $row = $walk.GetParent($body)
    $class = $row.Current.ClassName
    if ($class -notmatch '^message-row(\s|$)' -or !$panel.Equals($walk.GetParent($row))) { continue }
    $role = if ($class -match '(^|\s)self(\s|$)') { 'user' } else { 'assistant' }
    foreach ($part in $body.FindAll($child, $all)) {
        $info = $part.Current
        if ($info.ClassName -match '(^|\s)(sr-only|message-inline-actions)(\s|$)') { continue }
        if ($info.ControlType -eq $type::Group -and $info.ClassName -match '\bTableContainer-') {
            addText
            addTable $part
        } elseif ($info.ControlType -eq $type::Text -and $info.Name) {
            [void]$lines.Add($info.Name)
        } elseif ($info.ControlType -eq $type::Hyperlink) {
            [void]$lines.Add((linkText $part))
        } elseif ($info.ControlType -in @($type::List, $type::Group)) {
            foreach ($text in $part.FindAll($desc, (control $type::Text))) {
                if ($text.Current.Name -and $text.Current.ClassName -notmatch '^sr-only') {
                    [void]$lines.Add($text.Current.Name)
                }
            }
        }
    }
    addText
}
if (!$out.Count -and ($bodies.Count -or ($panel.FindAll($child, (control $type::Group)) |
    Where-Object { $_.Current.ClassName -match '^message-row(\s|$)' } | Select-Object -First 1))) { return }
if (!(activeDot $root) -or !$walk.GetParent($panel)) { 'closed'; return }
ConvertTo-Json -InputObject @($out) -Depth 7 -Compress
"""


def _run(script):
    if os.name != "nt":
        return None
    shell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    encoded = base64.b64encode(script.encode("utf-16le")).decode("ascii")
    try:
        process = subprocess.run([str(shell), "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded],
                                 stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                                 creationflags=subprocess.CREATE_NO_WINDOW,
                                 timeout=10 if script == _MESSAGES else 5, check=True)
        return process.stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None


def _read_badge():
    data = _run(_BADGE)
    return int(data) if data and data.isdigit() and len(data) <= 7 else None


def _read_messages(activate=False, active=lambda: True):
    data = _run(_MESSAGES)
    if data == b"closed" and activate:
        require(active(), "project_access_revoked")
        if _run(_OPEN_DOT) == b"opened":
            time.sleep(0.7)
            require(active(), "project_access_revoked")
            data = _run(_MESSAGES)
    if data == b"closed":
        raise ProjectStop("dot_closed")
    require(data and len(data) < 8 * 1024 * 1024, "dot_unavailable")
    try:
        rows = json.loads(data)
    except (ValueError, RecursionError):
        raise ProjectStop("dot_unavailable") from None
    require(isinstance(rows, list), "dot_unavailable")
    messages = []
    for row in rows:
        if isinstance(row, dict) and row.get("role") == "dotTable":
            grid = row.get("cells")
            require(isinstance(grid, list) and grid and all(
                isinstance(line, list) and line and all(isinstance(v, str) for v in line)
                for line in grid), "dot_unavailable")
            messages.append(("dotTable", grid))
            continue
        require(isinstance(row, dict) and row.get("role") in ("user", "assistant")
                and isinstance(row.get("text"), str), "dot_unavailable")
        if row["text"].strip():
            messages.append((row["role"], row["text"]))
    return messages


def dot_history(request, active=lambda: True):
    before = request.get("before", "")
    revision = request.get("revision", "")
    require(isinstance(before, str) and (not before or re.fullmatch(r"[a-f0-9]{64}:[0-9]{1,8}", before))
            and isinstance(revision, str) and len(revision) <= 64, "project_invalid")
    messages = _read_messages(request.get("activate") is True and not before, active)
    digest = hashlib.sha256(json.dumps(messages, ensure_ascii=False).encode()).hexdigest()
    if revision == digest and not before:
        return dict(unchanged=True)
    # A changing desktop viewport must not stitch two different snapshots together.
    items = []
    for role, value in messages:
        for kind, text in _blocks(role, value):
            items.append(dict(key=f"{digest}:{len(items)}", role=kind, text=text))
    end = len(items)
    if before:
        token, index = before.split(":")
        require(token == digest and 0 < int(index) <= end, "dot_unavailable")
        end = int(index)
    start, size = end, 0
    while start:
        size += len(json.dumps(items[start - 1], ensure_ascii=False).encode()) + 2
        if size > 18000:
            break
        start -= 1
    require(not end or start < end, "dot_unavailable")
    return dict(revision=digest, items=items[start:end], before=items[start]["key"] if start else "")


def _blocks(role, value):
    if role == "dotTable":
        # Keep complete rows and repeat the header on each page. An oversized
        # individual row falls back to plain text, never a truncated JSON array.
        header, *rows = value
        # Each table is a JSON string inside the envelope: count the second escaping pass.
        def cost(line):
            return len(json.dumps(json.dumps(line, ensure_ascii=False), ensure_ascii=False).encode()) + 2
        base = cost(header)
        group, size = [header], base
        for line in rows:
            extra = cost(line)
            if size + extra > 16000:
                if len(group) > 1:
                    yield role, json.dumps(group, ensure_ascii=False)
                group, size = [header], base
                if size + extra > 16000:
                    yield from _blocks("assistant", "\n".join(" | ".join(r) for r in (header, line)))
                    continue
            group.append(line)
            size += extra
        if len(group) > 1 or not rows:
            if size <= 16000:
                yield role, json.dumps(group, ensure_ascii=False)
            else:
                yield from _blocks("assistant", " | ".join(header))
        return
    for start in range(0, len(value), 2400):
        yield role, value[start:start + 2400]


class DotBadge:
    def __init__(self):
        self.lock = threading.Lock()
        self.until = 0
        self.value = None

    def read(self):
        with self.lock:
            if time.monotonic() >= self.until:
                self.value = _read_badge()
                self.until = time.monotonic() + 4
            return self.value

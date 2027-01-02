"""Windows Dot badge, conversation snapshots and verified native messages."""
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
from remote_codex_composer import DraftPlan, _route, after_desktop_send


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
function dotEntries($root) {
    foreach ($list in $root.FindAll($desc, $lists)) {
        $nav = [Windows.Automation.TreeWalker]::ControlViewWalker.GetParent($list)
        if (!$nav -or $nav.Current.ClassName -notmatch '\bsidebar-foreground\b') { continue }
        $rows = $list.FindAll($child, $items)
        if ($rows.Count -ne 1) { continue }
        $label = $rows[0].Current.Name.Trim()
        if ($label -match '^dot\s*(?:未读消息|unread messages?)\s*[:：]\s*([0-9]{1,7})\s*(?:条)?$' -or
            $label -match '^dot[,: ]+\s*([0-9]{1,7})\s+unread messages?$') {
            $count = [int]$Matches[1]
        } elseif ($label -eq 'Dot') {
            $count = 0
        } else { continue }
        $button = $rows[0].FindFirst($child, [Windows.Automation.PropertyCondition]::new(
            $u::ControlTypeProperty, $type::Button))
        [pscustomobject]@{Button=$button; Unread=$count}
    }
}
function isDotButton($button) {
    return ($button -and $button.Current.ClassName -match '\bsidebar-item\b')
}
function isSelected($button) {
    return ((isDotButton $button) -and $button.Current.ClassName -match '(^|\s)text-emphasis(\s|$)')
}
"""

# Badge polling never reads message bodies or activates the conversation.
_BADGE = _WINDOWS + r"""
foreach ($app in $apps) {
    foreach ($entry in (dotEntries ($u::FromHandle($app.MainWindowHandle)))) { $entry.Unread }
}
"""


# Use the same packaged process as the sidebar. Neither the target executable
# nor the URI is supplied by the phone. Automatic refreshes never run this.
_OPEN_DOT = _WINDOWS + r"""
if (@($apps).Count -ne 1) { return }
$app = @($apps)[0]
if ($app.Path -notmatch '\\WindowsApps\\OpenAI\.Codex_[^\\]+__2p2nqsd0c76g0\\app\\(ChatGPT|Codex)\.exe$') { return }
$entries = @(dotEntries ($u::FromHandle($app.MainWindowHandle)))
if ($entries.Count -gt 1) { return }
if ($entries.Count -eq 1) {
    $button = $entries[0].Button
    if (!(isDotButton $button)) { return }
    if (isSelected $button) { 'opened'; return }
    if (!$button.Current.IsEnabled) { return }
    if ($button.GetCurrentPropertyValue($u::IsInvokePatternAvailableProperty)) {
        $button.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
        'opened'
        return
    }
}
Start-Process -FilePath $app.Path -ArgumentList 'codex://dots'
'opened'
"""

_PANEL = _WINDOWS + r"""
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$all = [Windows.Automation.Condition]::TrueCondition
$walk = [Windows.Automation.TreeWalker]::ControlViewWalker
function control($t) { [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty, $t) }
function byClass($name) { [Windows.Automation.PropertyCondition]::new($u::ClassNameProperty, $name) }
function activeDot($root) {
    $entries = @(dotEntries $root)
    return ($entries.Count -eq 1 -and (isSelected $entries[0].Button))
}
if (@($apps).Count -ne 1) { 'closed'; return }
$root = $u::FromHandle(@($apps)[0].MainWindowHandle)
if (!(activeDot $root)) { 'closed'; return }
$panels = @($root.FindAll($desc, (control $type::Group)) | Where-Object {
    $_.Current.ClassName -match '^messages-scroll\s' -and
    $walk.GetParent($_).Current.ClassName -match '^thread-pane\s'
})
if (!$panels.Count) { 'loading'; return }
if ($panels.Count -ne 1) { return }
$panel = $panels[0]
"""

_CONTENT = r"""
$coverage = @{partial=$false}
function linkText($node) {
    $label = $node.Current.Name
    $url = $node.GetCurrentPropertyValue([Windows.Automation.ValuePattern]::ValueProperty)
    if ($url -match '^https?://[^\s<>]+$' -and $label) {
        if ($url.Contains(')')) { $url = '<' + $url + '>' }
        return '[' + $label + '](' + $url + ')'
    }
    if (!$label -or $url -notmatch '^https?://[^\s<>]+$') { $coverage.partial = $true }
    return $label
}
function addTable($table) {
    $grid = [Collections.ArrayList]::new()
    foreach ($line in $table.FindAll($child, $all)) {
        if ($line.Current.ClassName -match '\bsr-only\b') { continue }
        $cells = [Collections.ArrayList]::new()
        foreach ($cell in $line.FindAll($child, $all)) {
            $c = $cell.Current
            if ($c.IsPassword -or $c.ClassName -match '\bsr-only\b') { continue }
            if ($c.ControlType -eq $type::Hyperlink) {
                [void]$cells.Add((linkText $cell))
                continue
            }
            if ($c.ControlType -notin @($type::DataItem,$type::HeaderItem,$type::Text,$type::Custom,$type::Group)) {
                $coverage.partial = $true
                [void]$cells.Add('')
                continue
            }
            $name = [string]$c.Name
            if (!$name) {
                $name = ($cell.FindAll($desc,(control $type::Text)) | Where-Object {
                    $_.Current.ClassName -notmatch '\bsr-only\b'
                } | ForEach-Object { $_.Current.Name }) -join ' '
            }
            [void]$cells.Add((inlineLinks $cell $name $desc))
        }
        if ($cells.Count) { [void]$grid.Add(@($cells)) }
        else { $coverage.partial = $true }
    }
    if ($grid.Count) { [void]$out.Add(@{role='dotTable'; cells=$grid}) }
    else { $coverage.partial = $true }
}
function addText {
    if ($lines.Count) {
        [void]$out.Add(@{role=$role; text=($lines -join [char]10)})
        $lines.Clear()
    }
}
function inlineLinks($item, $value, $scope) {
    # Chromium exposes the whole sentence on ListItem.Name, including the
    # visible link labels. Replace from right to left, once per actual link.
    $links = $item.FindAll($scope, (control $type::Hyperlink))
    $tail = ''
    for ($i = $links.Count - 1; $i -ge 0; $i--) {
        $label = $links[$i].Current.Name
        if (!$label) { $coverage.partial = $true; continue }
        $link = linkText $links[$i]
        $pos = $value.LastIndexOf($label, [StringComparison]::Ordinal)
        if ($pos -lt 0) {
            $tail = ' ' + $link + $tail
        } else {
            $tail = $link + $value.Substring($pos + $label.Length) + $tail
            $value = $value.Substring(0, $pos)
        }
    }
    return $value + $tail
}
function readContent($node) {
    foreach ($part in $node.FindAll($child, $all)) {
        $info = $part.Current
        if ($info.IsPassword -or $info.ClassName -match '(^|\s)(sr-only|message-inline-actions)(\s|$)') { continue }
        if ($info.ControlType -eq $type::Group -and $info.ClassName -match '\bTableContainer-') {
            $table = $part.FindFirst($desc, (control $type::Table))
            if ($table) {
                addText
                addTable $table
            } else {
                readContent $part
                $coverage.partial = $true
            }
        } elseif ($info.ControlType -in @($type::Table, $type::DataGrid)) {
            addText
            addTable $part
        } elseif ($info.ControlType -eq $type::Text -and $info.Name) {
            [void]$lines.Add($info.Name)
        } elseif ($info.ControlType -eq $type::Hyperlink) {
            [void]$lines.Add((linkText $part))
        } elseif ($info.ControlType -eq $type::ListItem -and ![string]::IsNullOrWhiteSpace($info.Name)) {
            $nestedLists = $part.FindAll($child, $lists)
            $scope = if ($nestedLists.Count) { $child } else { $desc }
            $line = inlineLinks $part $info.Name $scope
            if ($line -notmatch '^\s*(?:[\u2022\u25cf\u25e6*-]|\d+[.)])\s') {
                $line = [string][char]0x2022 + ' ' + $line
            }
            [void]$lines.Add($line)
            # Named rows already include their inline Text children.
            foreach ($nested in $nestedLists) { readContent $nested }
        } elseif ($info.ControlType -in @($type::List, $type::ListItem, $type::Group, $type::Custom,
                                        $type::Pane, $type::Document, $type::Header, $type::HeaderItem, $type::DataItem)) {
            $n = $lines.Count + $out.Count
            readContent $part
            if ($n -eq ($lines.Count + $out.Count) -and $info.Name) {
                if ($info.ControlType -in @($type::Header, $type::HeaderItem, $type::DataItem)) {
                    [void]$lines.Add($info.Name)
                } else { $coverage.partial = $true }
            }
        } elseif ($info.ControlType -eq $type::Image) {
            if ($info.Name -and $info.Name -notmatch '^(?:[/\\]|[a-z]+:)') { [void]$lines.Add($info.Name) }
            $coverage.partial = $true
        } elseif ($info.ControlType -notin @($type::Text,$type::Separator,$type::ScrollBar)) {
            # Never fall back to a control's value or a draft.
            $coverage.partial = $true
        }
    }
}
"""

_VIEW = _PANEL + _CONTENT + r"""
function readBody($body) {
    $row = $walk.GetParent($body)
    $class = $row.Current.ClassName
    if ($class -notmatch '^message-row(\s|$)' -or !$panel.Equals($walk.GetParent($row))) { return }
    $role = if ($class -match '(^|\s)self(\s|$)') { 'user' } else { 'assistant' }
    readContent $body
    addText
}
$out = [Collections.ArrayList]::new()
$lines = [Collections.ArrayList]::new()
"""

_MESSAGES = _VIEW + r"""
$bodies = $panel.FindAll($desc, (byClass 'message-body'))
foreach ($body in $bodies) { readBody $body }
if (!$out.Count -and ($bodies.Count -or ($panel.FindAll($child, (control $type::Group)) |
    Where-Object { $_.Current.ClassName -match '^message-row(\s|$)' } | Select-Object -First 1))) { return }
if (!(activeDot $root) -or !$walk.GetParent($panel)) { 'closed'; return }
ConvertTo-Json -InputObject @($out) -Depth 7 -Compress
"""

# Read one already mounted reply only. The badge by itself never authorizes
# navigating to Dot or scrolling the user's conversation to the end.
_NOTICE_VIEW = _VIEW + r"""
if ($panel.GetCurrentPropertyValue($u::IsScrollPatternAvailableProperty)) {
    $scroll = $panel.GetCurrentPattern([Windows.Automation.ScrollPattern]::Pattern).Current
    if ($scroll.VerticallyScrollable -and $scroll.VerticalScrollPercent -lt 99.9) { return }
}
$rows = @($panel.FindAll($child, (control $type::Group)) | Where-Object {
    $_.Current.ClassName -match '^message-row(\s|$)'
})
if (!$rows.Count -or $rows[-1].Current.ClassName -match '(^|\s)self(\s|$)') { return }
$body = $rows[-1].FindFirst($child, (byClass 'message-body'))
if (!$body -or $body.Current.IsOffscreen) { return }
readBody $body
if (!(activeDot $root) -or !$walk.GetParent($panel)) { return }
ConvertTo-Json -InputObject @($out) -Depth 7 -Compress
"""

# Dot keeps row containers in the tree but unmounts distant message bodies.
# Ordinary polls never scroll. Only a pull with a validated anchor may move
# this specific ScrollPattern; no wheel events or foreground key presses.
_PAGE = r"""
$sha = [Security.Cryptography.SHA256]::Create()
function rowKey($r) {
    $bytes = [Text.Encoding]::ASCII.GetBytes(($r.GetRuntimeId() -join '.'))
    return ([BitConverter]::ToString($sha.ComputeHash($bytes))).Replace('-','').ToLowerInvariant().Substring(0,32)
}
function rows {
    $panel.FindAll($child, (control $type::Group)) | Where-Object { $_.Current.ClassName -match '^message-row(\s|$)' }
}
function locate($list,$key) {
    for ($j=0;$j -lt $list.Count;$j++) {
        if ((rowKey $list[$j]) -eq $key) {return $j}
    }
    throw 'stale row'
}
function moveTo($r) {
    $s = $sp.Current
    $box = $panel.Current.BoundingRectangle
    $range = $box.Height * (100 / $s.VerticalViewSize - 1)
    if ($range -le 0) {return}
    $delta = $r.Current.BoundingRectangle.Top - $box.Top - $box.Height * 0.35
    $pct = [Math]::Max(0.0,[Math]::Min(100.0,$s.VerticalScrollPercent + 100.0*$delta/$range))
    $sp.SetScrollPercent(-1,$pct)
}
$list = @(rows)
$result = [Collections.ArrayList]::new()
$condition = byClass 'message-body'
$moved = $false
$more = $false
$tailMissing = $false
try {
    $end = $list.Count
    if ($anchor) {
        $end = locate $list $anchor
        $sp = $panel.GetCurrentPattern([Windows.Automation.ScrollPattern]::Pattern)
        $saved = $sp.Current.VerticalScrollPercent
        if ($end -lt 30 -and $sp.Current.VerticallyScrollable) {
            $moved = $true
            $sp.SetScrollPercent(-1,0)
            Start-Sleep -Milliseconds 400
            $list = @(rows)
            $end = locate $list $anchor
        }
    }
    for ($i=$end-1;$i -ge 0 -and $result.Count -lt 30;$i--) {
        $r = $list[$i]
        $body = $r.FindFirst($child,$condition)
        if (!$body -and !$anchor) {
            if ($result.Count) {break}
            $tailMissing = $true
            continue
        }
        if (!$body -and $sp.Current.VerticallyScrollable) {
            if (!(activeDot $root) -or !$walk.GetParent($panel)) { throw 'lost panel' }
            $moved = $true
            moveTo $r
            for ($j=0;!$body -and $j -lt 10;$j++) {
                Start-Sleep -Milliseconds 70
                $body = $r.FindFirst($child,$condition)
            }
            if (!$body) {throw 'row not available'}
        }
        if (!$body) {throw 'row not available'}
        $out.Clear()
        readBody $body
        if ($out.Count) {
            [void]$result.Insert(0,@{id=(rowKey $r); parts=@($out)})
            $more = $i -gt 0
        } else {
            $coverage.partial = $true
        }
    }
    if ($list.Count -and !$result.Count -and !$anchor) { 'loading'; return }
} finally {
    if ($moved -and $walk.GetParent($panel) -and (activeDot $root)) {
        $sp.SetScrollPercent(-1,$saved)
    }
    $sha.Dispose()
}
if (!(activeDot $root) -or !$walk.GetParent($panel)) { 'closed'; return }
ConvertTo-Json -InputObject @{rows=@($result); more=$more; partial=$coverage.partial; tailMissing=$tailMissing} -Depth 10 -Compress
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
                                 timeout=32 if script.endswith(_PAGE) else 10 if script == _MESSAGES else 5, check=True)
        return process.stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None


def _read_badge():
    data = _run(_BADGE)
    return int(data) if data and data.isdigit() and len(data) <= 7 else None


# Do not activate Dot, inspect message bodies or read composer values for notifications.
_SIGNAL = _WINDOWS + r"""
$root = $null
foreach ($app in $apps) {
    $candidate = $u::FromHandle($app.MainWindowHandle)
    $found = @(dotEntries $candidate)
    if (!$found.Count) { continue }
    if ($root -or $found.Count -ne 1) { return }
    $root = $candidate
    $entries = $found
}
if (!$root) { return }
$signal = @{unread=$entries[0].Unread; state='closed'}
if (isSelected $entries[0].Button) {
    function ctrl($t) { [Windows.Automation.PropertyCondition]::new($u::ControlTypeProperty, $t) }
    $walk = [Windows.Automation.TreeWalker]::ControlViewWalker
    $groups = ctrl $type::Group
    $panels = @($root.FindAll($desc,$groups) | Where-Object {
        $_.Current.ClassName -match '^messages-scroll\s' -and
        $walk.GetParent($_).Current.ClassName -match '^thread-pane\s'
    })
    if ($panels.Count -ne 1) { return }
    $pane = $walk.GetParent($panels[0])
    $rows = @($panels[0].FindAll($child,$groups) | Where-Object { $_.Current.ClassName -match '^message-row(\s|$)' })
    $signal.state = 'idle'
    if ($rows.Count) {
        $signal.state = if ($rows[-1].Current.ClassName -match '(^|\s)self(\s|$)') { 'user' } else { 'assistant' }
    }
    $buttons = $pane.FindAll($desc,(ctrl $type::Button))
    foreach ($button in $buttons) {
        if (!$button.Current.IsEnabled -or $button.Current.IsOffscreen) { continue }
        $name = $button.Current.Name
        if ($name -match '^(Submit answers?|Answer questions?|\u63d0\u4ea4\u7b54\u6848|\u56de\u7b54\u95ee\u9898)$') {
            $signal.state = 'input'; break
        }
        if ($name -match '^(Approve once|Allow once|\u4ec5\u5141\u8bb8\u4e00\u6b21|\u5141\u8bb8\u4e00\u6b21)$') {
            $signal.state = 'approval'; break
        }
        if ($name -match '^(Stop|Stop generating|Stop response|Stop streaming|\u505c\u6b62|\u505c\u6b62\u751f\u6210|\u505c\u6b62\u56de\u590d)$') {
            $signal.state = 'running'
        }
    }
    if (!(isSelected $entries[0].Button)) { return }
}
ConvertTo-Json -InputObject $signal -Compress
"""


def dot_signal():
    data = _run(_SIGNAL)
    if not data:
        return None
    try:
        signal = json.loads(data)
        if (isinstance(signal, dict) and type(signal.get("unread")) is int
                and signal.get("state") in ("closed", "idle", "assistant", "running", "user", "approval", "input")):
            return signal["unread"], signal["state"]
    except ValueError:
        pass
    return None


def _read_view(script, activate, active, *, wait=False):
    data = _run(script)
    if activate and data == b"closed":
        require(active(), "project_access_revoked")
        require(_run(_OPEN_DOT) == b"opened", "dot_closed")
    if activate or wait:
        # The sidebar, mounted rows and persisted route become ready separately.
        # Retry only the read, never the navigation action or a submission.
        deadline = time.monotonic() + 7
        for delay in (0.2, 0.4, 0.7, 1.0, 1.5):
            if data not in (b"closed", b"loading") or time.monotonic() >= deadline:
                break
            time.sleep(delay)
            require(active(), "project_access_revoked")
            data = _run(script)
    if data == b"closed":
        raise ProjectStop("dot_closed")
    require(data and len(data) < 8 * 1024 * 1024, "dot_unavailable")
    try:
        return json.loads(data)
    except (ValueError, RecursionError):
        raise ProjectStop("dot_unavailable") from None


def _read_messages(activate=False, active=lambda: True, wait=False):
    return _parts(_read_view(_MESSAGES, activate, active, wait=wait))


def dot_notice_text():
    try:
        parts = _parts(_read_view(_NOTICE_VIEW, False, lambda: True))
    except ProjectStop:
        return ""
    return "\n".join(text for role, text in parts if role == "assistant")


def _parts(rows):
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


def dot_location():
    route = _route(os.environ)
    return route if route and re.fullmatch(r"/dots/[^/?#\s]+", route) else None


def _target(location, owner):
    # The phone never supplies a native URI or receives a Dot account identifier.
    return hashlib.sha256(json.dumps([owner, location]).encode()).hexdigest()


def _reopen(target, owner, active):
    """Only explicit phone actions can reopen the fixed native Dot URI."""
    require(isinstance(target, str) and re.fullmatch("[0-9a-f]{64}", target), "project_invalid")
    require(active(), "project_access_revoked")
    require(_run(_OPEN_DOT) == b"opened", "dot_closed")
    for _ in range(20):
        time.sleep(0.25)
        require(active(), "project_access_revoked")
        location = dot_location()
        if location:
            require(_target(location, owner) == target, "dot_closed")
            return location
    raise ProjectStop("dot_closed")


def _window_page(anchor, revision, activate, active):
    require(not anchor or re.fullmatch("[a-f0-9]{32}", anchor), "project_invalid")
    script = _VIEW + "\n$anchor='" + anchor + "'\n" + _PAGE
    page = _decode_window(_read_view(script, activate, active), anchor, revision)
    if not anchor and revision and page.get("items") == []:
        # During a remount the panel can exist before even its row containers
        # do. Confirm a transition to empty without navigating or sending.
        time.sleep(0.4)
        require(active(), "project_access_revoked")
        return _decode_window(_read_view(script, False, active), anchor, revision)
    return page


def _decode_window(raw, anchor, revision):
    require(isinstance(raw, dict) and isinstance(raw.get("rows"), list) and len(raw["rows"]) <= 30,
            "dot_unavailable")
    # Never let an older desktop viewport replace an already loaded head.
    require(not (revision and not anchor and raw.get("tailMissing")), "dot_unavailable")
    partial = bool(raw.get("partial") or raw.get("tailMissing"))
    items, seen = [], set()
    for row in raw["rows"]:
        key = row.get("id") if isinstance(row, dict) else None
        require(isinstance(key, str) and re.fullmatch("[a-f0-9]{32}", key)
                and key not in seen and key != anchor, "dot_unavailable")
        seen.add(key)
        index = 0
        for role, value in _parts(row.get("parts")):
            for kind, text in _blocks(role, value):
                items.append(dict(key=f"{key}:{index}", role=kind, text=text))
                index += 1
        require(index > 0, "dot_unavailable")
    require(items or not (raw.get("more") or partial), "dot_unavailable")
    before = "row:" + raw["rows"][0]["id"] if items and raw.get("more") else ""
    digest = hashlib.sha256(json.dumps([items, before, partial], ensure_ascii=False).encode()).hexdigest()
    if not anchor and revision == digest:
        return dict(unchanged=True, dot_window=True)
    return dict(items=items, before=before, revision=revision if anchor else digest, dot_window=True,
                dot_partial=partial, dot_count=len(items))


def dot_packets(result):
    """Transport chunks are not UI pages. Preserve whole blocks and row order."""
    if not result.get("dot_window") or not result.get("items"):
        return [result]
    blocks, size = [[]], 0
    for item in result["items"]:
        length = len(json.dumps(item, ensure_ascii=False).encode()) + 2
        require(length <= 18000, "dot_unavailable")
        if size + length > 18000:
            blocks.append([])
            size = 0
        blocks[-1].append(item)
        size += length
    require(len(blocks) <= 512, "dot_unavailable")
    if len(blocks) == 1:
        return [result]
    return [dict(result, items=chunk, part=i, parts=len(blocks)) for i, chunk in enumerate(blocks)]


def dot_history(request, active=lambda: True, *, composer=None, owner=None):
    before = request.get("before", "")
    revision = request.get("revision", "")
    require(isinstance(before, str) and isinstance(revision, str) and len(revision) <= 64, "project_invalid")
    window = composer is not None and request.get("page_size") == 30 and (not before or before.startswith("row:"))
    pull = request.get("pull") is True
    if pull or before.startswith("row:"):
        require(window and pull and re.fullmatch(r"row:[a-f0-9]{32}", before)
                and re.fullmatch(r"[a-f0-9]{64}", revision) and request.get("dot_target"), "project_invalid")
    else:
        require(not before or re.fullmatch(r"[a-f0-9]{64}:[0-9]{1,8}", before), "project_invalid")
    start = dot_location() if composer else None
    target = request.get("dot_target")
    activate = request.get("activate") is True and not before
    if pull and not start:
        start = _reopen(target, owner, active)
    if target and (start or not activate):
        require(start and target == _target(start, owner), "dot_closed")
    if window:
        result = _window_page(before[4:], revision, activate, active)
    else:
        messages = _read_messages(activate, active)
        result = _snapshot(messages, before, revision)
    if composer:
        location = dot_location()
        if not start and not location and not before:
            # Never give a writable client a targetless first page. A route
            # appearing after the read needs a fresh snapshot for that target.
            for _ in range(8):
                require(active(), "project_access_revoked")
                time.sleep(0.15)
                location = dot_location()
                if location:
                    break
            require(location, "dot_unavailable")
            require(not target or target == _target(location, owner), "dot_closed")
            require(active(), "project_access_revoked")
            start = location
            if window:
                result = _window_page("", revision, False, active)
            else:
                result = _snapshot(_read_messages(False, active), "", revision)
            location = dot_location()
        require(not start or location == start, "dot_closed")
        if target:
            require(location and _target(location, owner) == target, "dot_closed")
        if location:
            result["dot_target"] = _target(location, owner)
        if not before:
            if location and request.get("prompt_hint") is True:
                result["prompt_hint"] = composer.hint(location, {"name": "Dot"}, os.environ, owner,
                    dict(revision=result.get("revision", revision), busy=False), active)
            else:
                composer.pause_hint(owner)
                result["prompt_hint"] = ""
    return result


def _snapshot(messages, before="", revision=""):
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


def send_dot(composer, owner, target, goal, active, *, reopen=False, mode="phone"):
    """Confirm the new outgoing row, not a finished assistant answer."""
    def validate():
        require(active(), "project_access_revoked")
        location = dot_location()
        require(location and _target(location, owner) == target, "dot_closed")
        return True

    def users(messages):
        return [text.replace("\r\n", "\n").strip() for role, text in messages if role == "user"]

    def deliver(previous, plan):
        invoked = False

        def checkpoint():
            nonlocal invoked
            validate()
            invoked = True

        try:
            validate()

            def same_target():
                location = dot_location()
                return bool(location and _target(location, owner) == target)

            result = composer.window("send", "@dot", "Dot", validate=validate, goal=goal, checkpoint=checkpoint,
                                     draft=(composer.drafts, ("dot", target), same_target, plan))
            if not invoked:
                if result in ("native_input", "native_write", "native_button", "native_target",
                              "native_draft", "native_closed", "dot_closed"):
                    raise ProjectStop(result)
                raise ProjectStop("project_busy" if result == "busy" else "native_input")
            require(result == "invoked", "native_verify")
            actual = plan.actual if plan else goal
            expected = previous + [actual.replace("\r\n", "\n").strip()]
            for attempt in range(5):
                if attempt:
                    time.sleep(0.4)
                validate()
                messages = _read_messages(False, active)
                validate()
                if users(messages) == expected:
                    return messages
            raise ProjectStop("native_verify")
        except ProjectStop:
            if invoked:
                raise ProjectStop("native_verify") from None
            raise
        except Exception:
            raise ProjectStop("native_verify" if invoked else "native_input") from None

    with composer.lock:
        composer.pause_hint(owner)
        if reopen and not dot_location():
            _reopen(target, owner, active)
        validate()
        previous = users(_read_messages(False, validate, reopen))
        messages = deliver(previous, DraftPlan(mode) if mode != "phone" else None)
        if mode == "separate":
            with after_desktop_send():
                messages = deliver(users(messages), None)
        return dict(_snapshot(messages), dot_target=target)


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
    start = 0
    while start < len(value):
        end = min(start + 2400, len(value))
        if role == "assistant" and end < len(value):
            # The phone renders blocks independently. Keep a list row and
            # its inline references together whenever they fit in one block.
            line = value.rfind("\n", start, end)
            if line > start:
                end = line + 1
        yield role, value[start:end]
        start = end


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

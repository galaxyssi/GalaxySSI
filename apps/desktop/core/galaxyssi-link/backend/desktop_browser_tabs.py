"""Review native browser controls only. Never traverse pages, open URLs or send input."""
from __future__ import annotations

from dataclasses import dataclass
import json
import os
import re
import secrets
import unicodedata

from desktop_perception import DesktopPerceptionError, _run_powershell_json
from desktop_surfaces import window_identity


class TabUnavailable(Exception):
    pass


@dataclass(frozen=True)
class BrowserTab:
    identity: str
    browser: str
    title: str
    runtime: tuple[int, ...]


class BrowserTabs:
    """Pass numeric window identities and literal search data separately from the fixed script."""

    def __init__(self):
        self._page_key = secrets.token_hex(32)

    @staticmethod
    def candidate(row):
        title = row.get("title", "")
        return (os.name == "nt" and row.get("class_name") == "Chrome_WidgetWin_1"
                and not row.get("minimized") and 0 < len(title) < 500
                and ("Google Chrome" in title or "Microsoft Edge" in title.replace("\u200b", "")))

    @staticmethod
    def _inspect(surfaces, rows, terms=(), selection=None, deadline=None, page=None):
        windows = []
        for row in rows:
            pid = row["process_id"]
            handle = surfaces.review_handle(row["window_id"], pid)
            if not handle or window_identity(handle, pid) != row["window_id"]:
                raise TabUnavailable()
            windows.append({"handle": handle, "process": pid, "title": row["title"]})
        data = {"windows": windows, "terms": terms}
        if page is not None:
            data["page"] = page
        if selection is not None:
            if len(rows) != 1 or rows[0]["window_id"] != selection.identity:
                raise TabUnavailable()
            data["select"] = {"runtime": selection.runtime, "title": selection.title,
                              "browser": selection.browser, "until": int(deadline * 1000)}
        try:
            return _run_powershell_json(_TABS_SCRIPT, environment={"GALAXYSSI_TAB_SCOPE": json.dumps(data)},
                                        timeout_seconds=6.0)
        except DesktopPerceptionError:
            # Do not propagate script diagnostics, element names or environment data.
            raise TabUnavailable() from None

    def locate(self, surfaces, rows, terms):
        result = self._inspect(surfaces, rows, terms)
        matches = result.get("matches")
        if not isinstance(matches, list) or result.get("inspected") is not True:
            raise TabUnavailable()
        choices = []
        seen = set()
        for item in matches:
            if not isinstance(item, dict):
                raise TabUnavailable()
            index, runtime = item.get("index"), item.get("runtime")
            title, browser = item.get("title"), item.get("browser")
            if (type(index) is not int or not 0 <= index < len(rows) or browser not in ("chrome", "msedge")
                    or not isinstance(runtime, list) or not 1 <= len(runtime) <= 32
                    or not all(type(n) is int and -(2**31) <= n < 2**31 for n in runtime)
                    or not isinstance(title, str) or not 1 <= len(title) <= 320 or title != title.strip()
                    or any(unicodedata.category(c)[0] == "C" or c in "\u2028\u2029" for c in title)
                    or not any(term in unicodedata.normalize("NFKC", title).casefold() for term in terms)):
                raise TabUnavailable()
            identity = rows[index]["window_id"]
            key = (identity, tuple(runtime))
            if key in seen:
                raise TabUnavailable()
            seen.add(key)
            choices.append(BrowserTab(identity, browser, title, key[1]))
        return choices

    def select(self, surfaces, row, chosen, deadline):
        result = self._inspect(surfaces, [row], selection=chosen, deadline=deadline)
        if result.get("selected") is not True:
            raise TabUnavailable()

    def page_identity(self, surfaces, row, browser, source, runtime):
        if browser not in ("chrome", "msedge") or source not in ("wechat", "taobao"):
            raise TabUnavailable()
        result = self._inspect(surfaces, [row], page={
            "source": source, "browser": browser, "key": self._page_key,
            "runtime": runtime,
        })
        proof = result.get("page")
        if not isinstance(proof, str) or not re.fullmatch("[a-f0-9]{64}", proof):
            raise TabUnavailable()
        return proof


# A web page can itself contain tabs. Stop at document boundaries, require native
# browser-process tab headers and use only SelectionItem (never Invoke, hotkeys or coordinates).
_TABS_SCRIPT = r"""
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class ReviewedBrowser {
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll", CharSet=CharSet.Unicode)]
    static extern int GetWindowText(IntPtr hwnd, StringBuilder text, int count);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    public static bool Matches(IntPtr hwnd, uint process, string title, bool foreground) {
        var text = new StringBuilder(1024);
        uint pid;
        return GetWindowText(hwnd, text, text.Capacity) > 0 && text.ToString().Trim() == title &&
            GetWindowThreadProcessId(hwnd, out pid) != 0 && process == pid &&
            (!foreground || hwnd == GetForegroundWindow());
    }
}
'@
$scope = ConvertFrom-Json -InputObject $env:GALAXYSSI_TAB_SCOPE
$walker = [Windows.Automation.TreeWalker]::ControlViewWalker
$found = [Collections.Generic.List[object]]::new()
$inspected = $false
for ($i = 0; $i -lt $scope.windows.Count; $i++) {
    $window = $scope.windows[$i]
    $process = [Diagnostics.Process]::GetProcessById($window.process)
    $browser = $process.ProcessName.ToLowerInvariant()
    if ($browser -notin @('chrome', 'msedge')) { continue }
    $root = [Windows.Automation.AutomationElement]::FromHandle([IntPtr]$window.handle)
    if ($root.Current.ProcessId -ne $window.process -or $root.Current.ClassName -ne 'Chrome_WidgetWin_1' -or
        ![ReviewedBrowser]::Matches([IntPtr]$window.handle, $window.process, $window.title, $false)) {
        throw 'Window changed'
    }
    $nodes = [Collections.Queue]::new()
    $nodes.Enqueue(@($root, 0, $false, $false))
    $remaining = 360
    $sawTabs = $false
    $page = $scope.page
    $address = $null
    $active = $null
    if ($null -ne $page -and ($browser -cne $page.browser -or
        ![ReviewedBrowser]::Matches([IntPtr]$window.handle, $window.process, $window.title, $true))) {
        throw 'Browser not in front'
    }
    while ($nodes.Count -gt 0) {
        $entry = $nodes.Dequeue()
        $node = $entry[0]
        $depth = $entry[1]
        $inStrip = $entry[2]
        $inToolbar = $entry[3]
        $info = $node.Current
        $kind = $info.ControlType.ProgrammaticName
        if ($null -ne $page -and $kind -eq 'ControlType.Edit' -and $inToolbar -and
            $info.ProcessId -eq $window.process -and !$info.IsPassword -and !$info.IsOffscreen -and
            $info.IsEnabled -and ($info.ClassName -eq 'OmniboxViewViews' -or
            $info.AutomationId -in @('addressEditBox', 'view_1025'))) {
            if ($null -ne $address -or $info.HasKeyboardFocus) { throw 'Ambiguous or edited address' }
            $address = $node
        }
        if ($kind -in @('ControlType.Document','ControlType.Edit','ControlType.Menu','ControlType.MenuItem') -or
            $info.IsPassword -or $info.ProcessId -ne $window.process) { continue }
        if ($kind -eq 'ControlType.TabItem') {
            if (!$inStrip -or $info.IsOffscreen -or !$info.IsEnabled) { continue }
            $pattern = $null
            if (!$node.TryGetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern, [ref]$pattern)) {
                continue
            }
            $sawTabs = $true
            if ($null -ne $page) {
                if ($pattern.Current.IsSelected) {
                    if ($null -ne $active) { throw 'Ambiguous selection' }
                    $active = $node
                }
                continue
            }
            $title = $info.Name.Trim()
            if (!$title -or $pattern.Current.IsSelected) { continue }
            $runtime = $node.GetRuntimeId()
            if ($null -ne $scope.select) {
                $pick = $scope.select
                if ($browser -cne $pick.browser -or $title -cne $pick.title -or
                    ($runtime -join ',') -cne ($pick.runtime -join ',')) { continue }
                if ($node.Current.Name.Trim() -cne $pick.title -or $pattern.Current.IsSelected -or
                    ![ReviewedBrowser]::Matches([IntPtr]$window.handle, $window.process, $window.title, $true) -or
                    [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() -ge $pick.until) { throw 'Stale selection' }
                $pattern.Select()
                if (!$pattern.Current.IsSelected) { throw 'Selection unverified' }
                '{"selected":true}'
                exit
            }
            $key = $title.Normalize([Text.NormalizationForm]::FormKC).ToLowerInvariant()
            foreach ($term in $scope.terms) {
                if (!$key.Contains($term)) { continue }
                if ($title.Length -gt 320) { throw 'Tab title too long' }
                $found.Add(@{index=$i; browser=$browser; title=$title; runtime=@($runtime)})
                break
            }
            continue
        }
        if ($depth -ge 14) { continue }
        $child = $walker.GetFirstChild($node)
        while ($null -ne $child) {
            $remaining--
            if ($remaining -lt 0) { throw 'Browser structure incomplete' }
            $nodes.Enqueue(@($child, ($depth + 1), ($inStrip -or $kind -eq 'ControlType.Tab'),
                ($inToolbar -or $kind -eq 'ControlType.ToolBar')))
            $child = $walker.GetNextSibling($child)
        }
    }
    if ($null -ne $page) {
        if ($null -eq $active -or $null -eq $address -or $address.Current.HasKeyboardFocus) {
            throw 'Native address unavailable'
        }
        $runtime = $active.GetRuntimeId() -join ','
        if (!$runtime -or ($null -ne $page.runtime -and ($page.runtime -join ',') -cne $runtime)) {
            throw 'Different browser tab'
        }
        $text = $address.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).Current.Value
        # Reject userinfo, ports, elided schemes, non-ASCII hosts and lookalikes. Never
        # return a URL (which may contain private search terms, order IDs or tokens).
        $origin = [regex]::Match($text, '\Ahttps://([a-z0-9.-]+)(?:[/?#]|\z)')
        if (!$origin.Success -or $text -match '[\\\s\p{C}]') {
            throw 'Cannot establish page origin'
        }
        $domain = $origin.Groups[1].Value
        $allowed = switch ($page.source) {
            'wechat' { @('wx.qq.com','wx2.qq.com','web.wechat.com','mp.weixin.qq.com','channels.weixin.qq.com') }
            'taobao' { @('taobao.com','www.taobao.com','i.taobao.com','buyertrade.taobao.com',
                         'trade.taobao.com','wuliu.taobao.com','logistics.taobao.com',
                         'order.taobao.com','world.taobao.com') }
            default { throw 'Unknown source' }
        }
        if ($domain -cnotin $allowed -or $address.Current.HasKeyboardFocus -or
            !$active.GetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern).Current.IsSelected -or
            ![ReviewedBrowser]::Matches([IntPtr]$window.handle, $window.process, $window.title, $true)) {
            throw 'Page changed or outside scope'
        }
        $mac = [Security.Cryptography.HMACSHA256]::new([Text.Encoding]::ASCII.GetBytes($page.key))
        try {
            $bytes = [Text.Encoding]::UTF8.GetBytes($runtime + ':' + $text)
            $digest = [BitConverter]::ToString($mac.ComputeHash($bytes)).Replace('-', '').ToLowerInvariant()
            @{page=$digest} | ConvertTo-Json -Compress
        } finally { $mac.Dispose() }
        exit
    }
    if (!$sawTabs -or ![ReviewedBrowser]::Matches([IntPtr]$window.handle, $window.process, $window.title, $false)) {
        throw 'Browser tab strip unavailable'
    }
    $inspected = $true
}
@{matches=$found.ToArray(); inspected=$inspected} | ConvertTo-Json -Compress -Depth 6
"""

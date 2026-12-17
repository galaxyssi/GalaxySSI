"""One-use, session-bound foreground window preview and wheel gesture."""
from __future__ import annotations

import base64
import ctypes
from ctypes import wintypes as w
from dataclasses import dataclass
from datetime import date
import hashlib
import ntpath
import os
import queue
import secrets
import struct
import threading
import time
import unicodedata

from desktop_browser_tabs import BrowserTab, BrowserTabs, TabUnavailable
from desktop_screenshot_encoding import encode_desktop_screenshot
from desktop_surfaces import DesktopSurfaceError, MAX_WINDOWS, window_identity


WINDOW_REVIEW = "desktop.window.review"
_ALIASES = {"wechat": ("微信", "wechat", "weixin"), "taobao": ("淘宝", "taobao")}
_CLIENTS = {"wechat": ("wechat.exe", "weixin.exe"), "taobao": ("taobao.exe",)}


class ReviewError(Exception):
    def __init__(self, message, code="window_review_failed"):
        super().__init__(message)
        self.code = code


@dataclass(frozen=True)
class Window:
    handle: int
    pid: int
    title: str
    bounds: tuple[int, int, int, int]


@dataclass(frozen=True)
class ReviewSource:
    key: str
    process: tuple[str, int]
    browser: str | None = None
    runtime: tuple[int, ...] | None = None


@dataclass(frozen=True)
class LocatedWindow:
    session: str
    batch: str
    expires: float
    identity: str
    title: str
    foreground: bool
    tab: BrowserTab | None = None
    source: ReviewSource | None = None

    def matches(self, target: Window) -> bool:
        return (window_identity(target.handle, target.pid) == self.identity
                and target.title.strip() == self.title)


@dataclass(frozen=True)
class TabSearch:
    session: str
    expires: float
    terms: tuple[str, ...]
    titles: dict[str, str]
    sources: dict[str, ReviewSource]


@dataclass(frozen=True)
class PendingFrame:
    expires: float
    session: str
    target: Window
    revision: str = ""
    source: ReviewSource | None = None
    page: str | None = None


def _terms(value):
    if (not isinstance(value, str) or not 2 <= len(value) <= 64 or value.strip() != value
            or sum(c.isalnum() for c in value) < 2
            or any(unicodedata.category(c)[0] == "C" or c in "\u2028\u2029" for c in value)):
        raise ReviewError("A short literal application or window name is required")
    key = unicodedata.normalize("NFKC", value).casefold()
    for aliases in _ALIASES.values():
        if key in aliases:
            return aliases
    return (key,)


class WindowReview:
    """Called under the executor input lock. Tokens never outlive a Desktop session."""

    def __init__(self, now=time.time, provider=None):
        self.now = now
        self.provider = provider or WindowsWindow()
        self.pending = {}
        self.located = {}
        self.tabs = BrowserTabs()
        self.searches = {}

    def _prune(self):
        now = self.now()
        self.pending = {k: v for k, v in self.pending.items() if v.expires > now}
        self.located = {k: v for k, v in self.located.items() if v.expires > now}
        self.searches = {k: v for k, v in self.searches.items() if v.expires > now}

    def _count(self):
        return len(self.pending) + len(self.located) + len(self.searches)

    @staticmethod
    def _windows(surfaces):
        if surfaces is None:
            raise ReviewError("Window discovery unavailable", "window_search_unavailable")
        try:
            rows = surfaces.windows(surfaces.displays())
        except DesktopSurfaceError as exc:
            raise ReviewError("Window discovery unavailable", "window_search_unavailable") from exc
        if len(rows) >= MAX_WINDOWS:
            raise ReviewError("Window discovery incomplete", "window_search_incomplete")
        return rows

    def _candidate(self, row, key, allow_tabs):
        process = self.provider.process(row["process_id"])
        if not process:
            return None
        if process[0] in _CLIENTS[key]:
            return ReviewSource(key, process)
        if allow_tabs and process[0] in ("chrome.exe", "msedge.exe") and self.tabs.candidate(row):
            return ReviewSource(key, process, process[0][:-4])
        return None

    def _locate(self, session, query, surfaces, guard, allow_tabs):
        terms = _terms(query)
        source_key = next((k for k, v in _ALIASES.items() if terms == v), None)
        guard()
        rows = self._windows(surfaces)
        matches = [r for r in rows if any(term in unicodedata.normalize("NFKC", r["title"]).casefold()
                                          for term in terms)]
        sources = {}
        if source_key:
            for row in rows:
                if row not in matches and not (allow_tabs and self.tabs.candidate(row)):
                    continue
                source = self._candidate(row, source_key, allow_tabs)
                if source:
                    sources[row["window_id"]] = source
            matches = [r for r in matches if r["window_id"] in sources]
        guard()
        self._prune()
        if len(matches) > 6:
            return {"stage": "locate", "outcome": "narrow", "choices": []}
        if not matches:
            result = {"stage": "locate", "outcome": "not_found", "choices": []}
            if allow_tabs and self._count() < 64:
                titles = {r["window_id"]: r["title"] for r in rows if self.tabs.candidate(r)
                          and (not source_key or r["window_id"] in sources and sources[r["window_id"]].browser)}
                if 0 < len(titles) <= 6:
                    key = secrets.token_hex(32)
                    self.searches[key] = TabSearch(session, self.now() + 45, terms, titles, sources)
                    result["tab_search_v1"] = key
            return result
        if self._count() + len(matches) > 64:
            raise ReviewError("Too many pending reviews")
        batch = secrets.token_hex(16)
        choices = []
        for row in matches:
            title = row["title"]
            if len(title) >= 500 or any(unicodedata.category(c)[0] == "C" or c in "\u2028\u2029" for c in title):
                return {"stage": "locate", "outcome": "narrow", "choices": []}
            choices.append({"window": secrets.token_hex(32), "title": title, "foreground": bool(row["foreground"])})
        # Only opaque single-use handles go to the requesting phone, never the catalog or OS ids.
        for choice, row in zip(choices, matches):
            self.located[choice["window"]] = LocatedWindow(session, batch, self.now() + 60,
                row["window_id"], choice["title"], choice["foreground"], source=sources.get(row["window_id"]))
        result = {"stage": "locate", "outcome": "matched", "choices": choices}
        if source_key:
            result["source_check_v1"] = source_key
        return result

    def _find_tabs(self, session, token, surfaces, guard):
        search = self.searches.get(token)
        if not search or search.session != session:
            raise ReviewError("Tab search expired", "window_selection_expired")
        del self.searches[token]
        rows = [r for r in self._windows(surfaces) if self.tabs.candidate(r)]
        if search.sources:
            rows = [r for r in rows if r["window_id"] in search.titles]
            if any(self.provider.process(r["process_id"]) != search.sources[r["window_id"]].process for r in rows):
                raise ReviewError("Browser process changed", "window_selection_changed")
        if {r["window_id"]: r["title"] for r in rows} != search.titles:
            raise ReviewError("Browser windows changed", "window_selection_changed")
        guard()
        if self.now() >= search.expires:
            raise ReviewError("Tab search expired", "window_selection_expired")
        try:
            matches = self.tabs.locate(surfaces, rows, search.terms)
        except TabUnavailable as exc:
            raise ReviewError("Cannot verify open tabs", "window_tab_unavailable") from exc
        guard()
        if self.now() >= search.expires:
            raise ReviewError("Tab search expired", "window_selection_expired")
        result = {"stage": "locate_tabs", "window": token, "outcome": "not_found", "choices": []}
        if not matches:
            return result
        if len(matches) > 6 or self._count() + len(matches) > 64:
            return dict(result, outcome="narrow")
        batch = secrets.token_hex(16)
        for tab in matches:
            key = secrets.token_hex(32)
            source = search.sources.get(tab.identity)
            if source:
                if source.browser != tab.browser:
                    raise ReviewError("Browser process changed", "window_selection_changed")
                source = ReviewSource(source.key, source.process, tab.browser, tab.runtime)
                result["source_check_v1"] = source.key
            self.located[key] = LocatedWindow(session, batch, self.now() + 60,
                                              tab.identity, search.titles[tab.identity], False, tab, source)
            result["choices"].append({"window": key, "title": tab.title, "foreground": False,
                                      "browser": tab.browser})
        return dict(result, outcome="matched")

    def _open(self, session, token, surfaces, guard, authorize_activation, *, is_tab, until):
        chosen = self.located.get(token)
        if not chosen or chosen.session != session or chosen.expires <= self.now():
            raise ReviewError("Window selection unavailable or expired", "window_selection_expired")
        if is_tab != (chosen.tab is not None):
            raise ReviewError("Wrong review scope", "window_selection_changed")
        self.located = {k: v for k, v in self.located.items() if v.batch != chosen.batch}
        current = next((r for r in self._windows(surfaces) if r["window_id"] == chosen.identity), None)
        if (not current or current["title"] != chosen.title
                or chosen.source and self.provider.process(current["process_id"]) != chosen.source.process
                or is_tab and (not self.tabs.candidate(current) or self.now() >= until)):
            raise ReviewError("Selected window changed", "window_selection_changed")
        if not current["foreground"]:
            if chosen.foreground or authorize_activation is None:
                raise ReviewError("Switching windows was not approved", "window_selection_changed")
            guard()
            authorize_activation()
            if (self.now() >= chosen.expires or is_tab and self.now() >= until
                    or not surfaces.activate_window(chosen.identity)):
                raise ReviewError("Could not verify window activation", "window_switch_uncertain")
        guard()
        target = self.provider.foreground()
        if not chosen.matches(target) or chosen.source and self.provider.process(target.pid) != chosen.source.process:
            raise ReviewError("Selected window is not in front", "window_switch_uncertain")
        if chosen.tab:
            deadline = min(chosen.expires, until)
            guard()
            if self.now() >= deadline:
                raise ReviewError("Browser changed", "window_switch_uncertain")
            try:
                self.tabs.select(surfaces, current, chosen.tab, deadline)
            except TabUnavailable as exc:
                raise ReviewError("Could not verify tab selection", "window_switch_uncertain") from exc
            # UIA selection can precede the native title change. Wait only for the
            # same window, and never match a short prefix of a different page.
            for _ in range(12):
                guard()
                target = self.provider.foreground()
                if window_identity(target.handle, target.pid) != chosen.identity or self.now() >= deadline:
                    raise ReviewError("Browser focus changed", "window_switch_uncertain")
                if target.title != chosen.title:
                    break
                time.sleep(0.05)
            title = chosen.tab.title
            if target.title == chosen.title or not (target.title == title or
                    target.title.startswith(tuple(title + s for s in (" - ", " \u2013 ", " \u2014 ")))):
                raise ReviewError("Tab change unverified", "window_switch_uncertain")
        return PendingFrame(chosen.expires, session, target, source=chosen.source)

    def execute(self, session, args, guard, *, surfaces=None, authorize_activation=None,
                authorize_browser=None, allow_tabs=False, until=0):
        if args.get("stage") == "locate" and set(args) == {"stage", "query"}:
            return self._locate(session, args["query"], surfaces, guard, allow_tabs)
        if set(args) != {"stage", "window", "revision"} or not all(isinstance(x, str) for x in args.values()):
            raise ReviewError("Unexpected window review arguments")
        stage, token, revision = args["stage"], args["window"], args["revision"]
        guard()
        if stage == "identify" and not token and not revision:
            target = self.provider.foreground()
            token = secrets.token_hex(32)
            self._prune()
            if self._count() >= 64:
                raise ReviewError("Too many pending reviews")
            self.pending[token] = PendingFrame(self.now() + 45, session, target)
            return {"stage": stage, "window": token, "title": target.title}

        self._prune()
        if stage in ("locate_tabs", "open_tab") and (not allow_tabs or revision or self.now() >= until):
            raise ReviewError("No current tab authorization", "window_tab_unavailable")
        if stage == "locate_tabs":
            return self._find_tabs(session, token, surfaces, guard)
        def browser_guard():
            if not allow_tabs or authorize_browser is None:
                raise ReviewError("Browser verification not authorized", "window_source_unverified")
            authorize_browser()

        if stage in ("open_preview", "open_tab") and not revision:
            choice = self.located.get(token)
            if choice and choice.session == session and choice.source and choice.source.browser:
                browser_guard()
            entry = self._open(session, token, surfaces, guard, authorize_activation,
                               is_tab=stage == "open_tab", until=until)
        else:
            entry = self.pending.get(token)
            if not entry or entry.session != session or stage == "open_preview":
                raise ReviewError("Window review unavailable or expired")
            del self.pending[token]
        target, expected, source, page = entry.target, entry.revision, entry.source, entry.page
        scroll = stage in ("scroll_up", "scroll_down")
        if revision != expected or bool(expected) != scroll or not (scroll or stage in ("preview", "open_preview", "open_tab")):
            raise ReviewError("Invalid window review step")

        gesture_started = False

        def verify():
            guard()
            if (self.now() >= entry.expires or self.provider.foreground() != target
                    or source and self.provider.process(target.pid) != source.process):
                if scroll and not gesture_started:
                    raise ReviewError("Window changed before scrolling", "window_preview_stale")
                raise ReviewError("The reviewed foreground window changed or expired")

        def verify_page():
            nonlocal page
            if not source or not source.browser:
                return
            browser_guard()
            row = {"window_id": window_identity(target.handle, target.pid), "process_id": target.pid,
                   "title": target.title.strip()}
            try:
                proof = self.tabs.page_identity(surfaces, row, source.browser, source.key, source.runtime)
            except TabUnavailable:
                proof = None
            if not proof or page is not None and not secrets.compare_digest(page, proof):
                if scroll and not gesture_started:
                    raise ReviewError("Browser page changed before scroll", "window_preview_stale")
                raise ReviewError("Cannot verify the reviewed site", "window_source_unverified")
            page = proof
            browser_guard()
            verify()

        def frame():
            verify()
            verify_page()
            day = date.today() if source and source.key == "wechat" else None
            image = self.provider.capture(target)
            if day is not None and date.today() != day:
                day = None  # Relative date labels are unsafe across midnight.
            verify()
            verify_page()
            digest = hashlib.sha256(base64.b64decode(image["image_base64"], validate=True)).hexdigest()
            return image, digest, day

        image, digest, day = frame()
        if scroll:
            if not secrets.compare_digest(digest, expected):
                raise ReviewError("The preview is stale; scroll was not sent", "window_preview_stale")
            verify()
            gesture_started = True
            self.provider.wheel(target, 120 if stage == "scroll_up" else -120)
            time.sleep(0.2)
            image, digest, day = frame()
        changed = scroll and digest != expected
        result = {"stage": stage, "window": token, "revision": digest, "screenshot": image,
                  "frame_changed": changed}
        if source:
            result["checked_source_v1"] = source.key
        if day is not None:
            result["capture_day_v1"] = day.isoformat()
        if not scroll or changed:
            # Each approved frame can drive at most one gesture. Never revive the consumed token.
            following = secrets.token_hex(32) if scroll else token
            self.pending[following] = PendingFrame(self.now() + 45, session, target, digest, source, page)
            result["next_window"] = following
        return result


class WindowsWindow:
    """No monitor crop or global mouse input, even if the foreground changes."""

    def __init__(self):
        self._printing = threading.Lock()

    @staticmethod
    def process(pid):
        # The same HWND/PID and title may reappear after the app restarts. Keep
        # only the executable basename and creation time, never its install path.
        if os.name != "nt" or type(pid) is not int or pid <= 0:
            return None
        kernel = ctypes.WinDLL("kernel32")
        kernel.OpenProcess.restype = w.HANDLE
        process = w.HANDLE(kernel.OpenProcess(0x1000, False, w.DWORD(pid)))
        if not process:
            return None
        try:
            path = ctypes.create_unicode_buffer(32768)
            length = w.DWORD(len(path))
            times = [w.FILETIME() for _ in range(4)]
            if (not kernel.QueryFullProcessImageNameW(process, 0, path, ctypes.byref(length))
                    or not kernel.GetProcessTimes(process, *(ctypes.byref(t) for t in times))):
                return None
            born = times[0].dwHighDateTime << 32 | times[0].dwLowDateTime
            return ntpath.basename(path.value).lower(), born
        finally:
            kernel.CloseHandle(process)

    def foreground(self):
        if os.name != "nt":
            raise ReviewError("Foreground window review requires Windows")
        user = ctypes.WinDLL("user32")
        user.GetForegroundWindow.restype = w.HWND
        hwnd = w.HWND(user.GetForegroundWindow())
        pid, rect = w.DWORD(), w.RECT()
        title = ctypes.create_unicode_buffer(1024)
        if (not hwnd or user.IsIconic(hwnd) or not user.IsWindowVisible(hwnd)
                or not user.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
                or not user.GetWindowRect(hwnd, ctypes.byref(rect))
                or not user.GetWindowTextW(hwnd, title, len(title))):
            raise ReviewError("No visible foreground window")
        width, height = rect.right - rect.left, rect.bottom - rect.top
        if min(width, height) < 32 or width * height > 16_000_000:
            raise ReviewError("Window size outside capture limits")
        return Window(hwnd.value, pid.value, title.value, (rect.left, rect.top, width, height))

    def capture(self, target):
        # PrintWindow is synchronous and can hang inside an unresponsive application.
        if not self._printing.acquire(False):
            raise ReviewError("Window capture busy")
        result = queue.Queue(maxsize=1)

        def worker():
            try:
                result.put(self._print(target))
            except Exception:
                result.put(None)
            finally:
                self._printing.release()

        threading.Thread(target=worker, daemon=True).start()
        try:
            frame = result.get(timeout=4)
        except queue.Empty:
            frame = None
        if not frame:
            raise ReviewError("Window capture unavailable")
        return frame

    def _print(self, target):
        from PIL import Image

        user, gdi = ctypes.WinDLL("user32"), ctypes.WinDLL("gdi32")
        gdi.CreateCompatibleDC.restype = w.HDC
        gdi.CreateDIBSection.restype = w.HBITMAP
        gdi.SelectObject.restype = w.HANDLE
        _, _, width, height = target.bounds
        header = struct.pack("<IiiHHIIiiII", 40, width, -height, 1, 32, 0, 0, 0, 0, 0, 0)
        pixels = ctypes.c_void_p()
        dc = w.HDC(gdi.CreateCompatibleDC(None))
        if not dc:
            return None
        bitmap = previous = None
        try:
            bitmap = w.HBITMAP(gdi.CreateDIBSection(dc, header, 0, ctypes.byref(pixels), None, 0))
            if not bitmap or not pixels:
                return None
            previous = w.HANDLE(gdi.SelectObject(dc, bitmap))
            if not previous or self.foreground() != target or not user.PrintWindow(w.HWND(target.handle), dc, 2):
                return None
            gdi.GdiFlush()
            data = ctypes.string_at(pixels, width * height * 4)
        finally:
            if previous:
                gdi.SelectObject(dc, previous)
            if bitmap:
                gdi.DeleteObject(bitmap)
            gdi.DeleteDC(dc)
        with Image.frombytes("RGB", (width, height), data, "raw", "BGRX") as image:
            if all(lo == hi for lo, hi in image.getextrema()):
                return None
            encoded = encode_desktop_screenshot(image)
        if not encoded:
            return None
        return {
            "image_mime": encoded.mime_type, "bytes": len(encoded.data),
            "image_base64": base64.b64encode(encoded.data).decode("ascii"),
            "width": encoded.width, "height": encoded.height,
            "original_width": width, "original_height": height,
            "captured_at": int(time.time() * 1000),
        }

    def wheel(self, target, delta):
        user = ctypes.WinDLL("user32")
        user.WindowFromPoint.restype = user.GetAncestor.restype = w.HWND
        left, top, width, height = target.bounds
        x, y = left + width // 2, top + height // 2
        child = w.HWND(user.WindowFromPoint(w.POINT(x, y)))
        if (not child or user.GetAncestor(child, 2) != target.handle or self.foreground() != target
                or not (-32768 <= x <= 32767 and -32768 <= y <= 32767)):
            raise ReviewError("Foreground window is no longer the wheel target")
        point = (x & 0xffff) | ((y & 0xffff) << 16)
        # WM_MOUSEWHEEL to the verified child only; never activate or move the cursor.
        result = ctypes.c_size_t()
        if not user.SendMessageTimeoutW(child, 0x020A, w.WPARAM((delta & 0xffff) << 16),
                                        w.LPARAM(point), 2, 1000, ctypes.byref(result)):
            raise ReviewError("Scroll result uncertain")

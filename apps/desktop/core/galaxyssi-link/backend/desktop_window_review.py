"""One-use, session-bound foreground window preview and wheel gesture."""
from __future__ import annotations

import base64
import ctypes
from ctypes import wintypes as w
from dataclasses import dataclass
import hashlib
import os
import queue
import secrets
import struct
import threading
import time

from desktop_screenshot_encoding import encode_desktop_screenshot


WINDOW_REVIEW = "desktop.window.review"


class ReviewError(Exception):
    pass


@dataclass(frozen=True)
class Window:
    handle: int
    pid: int
    title: str
    bounds: tuple[int, int, int, int]


class WindowReview:
    """Called under the executor input lock. Tokens never outlive a Desktop session."""

    def __init__(self, now=time.time, provider=None):
        self.now = now
        self.provider = provider or WindowsWindow()
        self.pending = {}

    def execute(self, session, args, guard):
        if set(args) != {"stage", "window", "revision"} or not all(isinstance(x, str) for x in args.values()):
            raise ReviewError("Unexpected window review arguments")
        stage, token, revision = args["stage"], args["window"], args["revision"]
        guard()
        if stage == "identify" and not token and not revision:
            target = self.provider.foreground()
            token = secrets.token_hex(32)
            self.pending = {k: v for k, v in self.pending.items() if v[0] > self.now()}
            if len(self.pending) >= 64:
                raise ReviewError("Too many pending reviews")
            self.pending[token] = (self.now() + 45, session, target, "")
            return {"stage": stage, "window": token, "title": target.title}

        entry = self.pending.get(token)
        if not entry or entry[1] != session or entry[0] <= self.now():
            raise ReviewError("Window review unavailable or expired")
        expires, _, target, expected = self.pending.pop(token)
        scroll = stage in ("scroll_up", "scroll_down")
        if revision != expected or bool(expected) != scroll or not (scroll or stage == "preview"):
            raise ReviewError("Invalid window review step")

        def verify():
            guard()
            if self.now() >= expires or self.provider.foreground() != target:
                raise ReviewError("The reviewed foreground window changed or expired")

        def frame():
            verify()
            image = self.provider.capture(target)
            verify()
            digest = hashlib.sha256(base64.b64decode(image["image_base64"], validate=True)).hexdigest()
            return image, digest

        image, digest = frame()
        if scroll:
            if not secrets.compare_digest(digest, expected):
                raise ReviewError("The preview is stale; scroll was not sent")
            verify()
            self.provider.wheel(target, 120 if stage == "scroll_up" else -120)
            time.sleep(0.2)
            image, digest = frame()
        else:
            self.pending[token] = (self.now() + 45, session, target, digest)
        return {"stage": stage, "window": token, "revision": digest, "screenshot": image,
                "frame_changed": scroll and digest != expected}


class WindowsWindow:
    """No monitor crop or global mouse input, even if the foreground changes."""

    def __init__(self):
        self._printing = threading.Lock()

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

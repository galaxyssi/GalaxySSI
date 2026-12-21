import base64
import hashlib
import tempfile
import threading
import unittest
import uuid
from pathlib import Path

from pairing_access import (
    DESKTOP_CONTROL,
    DESKTOP_EXTERNAL_FILES,
    DESKTOP_NATIVE_TOOLS,
    grant_for_executor,
)
from desktop_control import (
    CLICK_XY,
    DEFAULT_ALLOWED_TOOLS,
    DESKTOP_SESSION_TTL_SECONDS,
    FILE_SELECT,
    PERCEIVE,
    SCREENSHOT,
    SCROLL,
    SURFACE_LIST,
    SURFACE_SELECT,
    TYPE_TEXT,
    WINDOW_ACTIVATE,
    WINDOW_SWITCH,
    RECEIPT_SIGNED_FIELDS,
    CONTROL_STATE_PURPOSE,
    DesktopControlError,
    DesktopControlManager,
    WindowsInputController,
    _canonical_json,
    allowed_tools_for_scopes,
)
from desktop_run_control import TASK_PAUSE
from secure_state import PROTOCOL, read_secure_json
from tool_handle_registry import ToolHandleRegistry, ToolHandleScope


class FakeClock:
    def __init__(self, value: float = 1_800_000_000.0):
        self.value = value

    def __call__(self) -> float:
        return self.value


class FakeInput:
    def __init__(self):
        self.calls = []
        self.locked = False

    def is_locked(self):
        return self.locked

    def click(
        self,
        x,
        y,
        button,
        *,
        source_width=None,
        source_height=None,
        target_bounds=None,
    ):
        self.calls.append(("click", x, y, button))
        self.coordinate_space = (source_width, source_height)
        self.target_bounds = target_bounds

    def type_text(self, text):
        self.calls.append(("type", text))

    def hotkey(self, keys):
        self.calls.append(("hotkey", list(keys)))

    def scroll(self, delta):
        self.calls.append(("scroll", delta))

    def move_pointer(self, x, y, *, source_width, source_height, target_bounds):
        self.calls.append(("move", x, y, source_width, source_height))
        self.target_bounds = target_bounds

    def window_switch(self, direction):
        self.calls.append(("window_switch", direction))

    def select_file(self, path):
        self.calls.append(("file_select", path))


class FakeSurfaceProvider:
    def __init__(self):
        self.activated = []

    def displays(self):
        return [
            {
                "display_id": "display:primary",
                "name": "Primary",
                "bounds": {"left": 0, "top": 0, "width": 1920, "height": 1080},
                "work_area": {"left": 0, "top": 0, "width": 1920, "height": 1040},
                "primary": True,
            },
            {
                "display_id": "display:left",
                "name": "Left",
                "bounds": {"left": -1280, "top": 40, "width": 1280, "height": 1024},
                "work_area": {"left": -1280, "top": 40, "width": 1280, "height": 984},
                "primary": False,
            },
        ]

    def windows(self, _displays):
        return [{
            "window_id": "window:browser",
            "title": "Browser",
            "display_id": "display:left",
            "bounds": {"left": -1200, "top": 100, "width": 1000, "height": 760},
            "foreground": bool(self.activated),
            "minimized": False,
        }]

    def activate_window(self, window_id):
        self.activated.append(window_id)
        return window_id == "window:browser"


class FakeReceiptIdentity:
    signer_id = "desktop_test"
    signature_key_id = hashlib.sha256(b"desktop-test-public-key").hexdigest()
    secret = b"desktop-test-signing-key"

    def identity(self):
        return {
            "signer_id": self.signer_id,
            "signature_key_id": self.signature_key_id,
        }

    def sign(self, payload):
        return {
            **self.identity(),
            "signature": hashlib.sha256(self.secret + payload).hexdigest(),
        }

    def verify(self, receipt):
        payload = _canonical_json({
            key: receipt[key]
            for key in RECEIPT_SIGNED_FIELDS
        })
        return receipt.get("signature") == hashlib.sha256(self.secret + payload).hexdigest()


class DesktopControlTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.clock = FakeClock()
        self.input = FakeInput()
        self.identity = FakeReceiptIdentity()
        self.handles = ToolHandleRegistry(now=self.clock)
        self.surfaces = FakeSurfaceProvider()
        self.screenshot_calls = 0

        def screenshot():
            self.screenshot_calls += 1
            return {
                "image_mime": "image/jpeg",
                "image_base64": "/9j/2Q==",
                "width": 960,
                "height": 540,
                "original_width": 1920,
                "original_height": 1080,
                "bytes": 4,
                "captured_at": int(self.clock() * 1000),
            }

        self.manager = DesktopControlManager(
            Path(self.temporary.name) / "control.json",
            now=self.clock,
            screenshot_provider=screenshot,
            input_controller=self.input,
            identity_provider=self.identity.identity,
            receipt_signer=self.identity.sign,
            handle_registry=self.handles,
            surface_provider=self.surfaces,
        )
        self.client = {
            "client_route_id": "client-route-1",
            "identity_fingerprint": "a" * 64,
            "signal_name": "galaxyssi:" + "a" * 16,
            "display_name": "Test Phone",
            "platform": "android",
            "access": grant_for_executor(
                True,
                issued_at_millis=int(self.clock() * 1_000),
            ),
        }

    def tearDown(self):
        self.temporary.cleanup()

    def raw_state(self) -> str:
        return (Path(self.temporary.name) / "control.json").read_text(
            encoding="ascii"
        )

    def decrypted_state_text(self) -> str:
        value = read_secure_json(
            Path(self.temporary.name) / "control.json",
            purpose=CONTROL_STATE_PURPOSE,
        ).value
        return str(value)

    def authorize(self):
        self.manager.update_settings(enabled=True)
        offer = self.manager.create_offer("pair-token")
        self.assertIsNotNone(offer)
        authorization = self.manager.accept_pairing_offer(
            offer["token"],
            "pair-token",
            self.client,
        )
        self.assertEqual("active", authorization["status"])
        return authorization

    def request(self, authorization, tool=SCREENSHOT, input_value=None, action_id=None):
        now = int(self.clock() * 1000)
        return {
            "type": "desktop_executor_request",
            "task_id": "task-1",
            "action_id": action_id or str(uuid.uuid4()),
            "authorization_id": authorization["authorization_id"],
            "desktop_session_id": authorization["desktop_session_id"],
            "tool_id": tool,
            "input": input_value or {},
            "sent_at": now,
            "expires_at": now + 30_000,
        }

    def test_offer_requires_enabled_executor_and_is_single_use(self):
        self.assertIsNone(self.manager.create_offer("pair-token"))
        authorization = self.authorize()
        self.assertEqual("active", authorization["status"])
        consumed_offer = self.manager.create_offer("second-pair-token")
        self.assertIsNotNone(consumed_offer)
        pending = self.manager.accept_pairing_offer(
            consumed_offer["token"],
            "second-pair-token",
            {**self.client, "client_route_id": "client-route-2", "identity_fingerprint": "b" * 64},
        )
        self.assertEqual("active", pending["status"])
        with self.assertRaises(DesktopControlError) as raised:
            self.manager.accept_pairing_offer(
                consumed_offer["token"],
                "second-pair-token",
                {**self.client, "client_route_id": "client-route-2", "identity_fingerprint": "b" * 64},
            )
        self.assertEqual("authorization_offer_invalid", raised.exception.code)

    def test_pairing_qr_approves_executor_access_in_the_same_consent_step(self):
        self.manager.update_settings(enabled=True)
        offer = self.manager.create_offer("pair-token")

        authorization = self.manager.accept_pairing_offer(
            offer["token"],
            "pair-token",
            self.client,
        )

        self.assertEqual("active", authorization["status"])
        self.assertGreater(authorization["granted_at"], 0)
        self.assertEqual("pairing_qr", authorization["grant_source"])
        self.assertEqual("desktop_executor", authorization["access_profile"])
        self.assertEqual(64, len(authorization["pairing_access_sha256"]))
        self.assertEqual("galaxyssi:" + "a" * 16, authorization["app_instance_id"])
        self.assertEqual("Test Phone", authorization["app_name"])
        self.assertEqual("a" * 64, authorization["app_identity_fingerprint"])
        self.assertEqual("android", authorization["app_platform"])
        self.assertIn("desktop.control", authorization["access_scopes"])
        self.assertEqual(
            "galaxyssi.authorized-app/1.0",
            self.manager.status()["authorized_app_contract"],
        )

    def test_default_policy_requires_unlocked_short_lived_scoped_sessions(self):
        self.assertTrue(self.manager.settings()["require_unlocked"])
        authorization = self.authorize()
        policy = self.manager.status()["least_privilege"]

        self.assertTrue(policy["tools_derived_from_scopes"])
        self.assertEqual(
            DESKTOP_SESSION_TTL_SECONDS,
            policy["desktop_session_ttl_seconds"],
        )
        self.assertEqual(
            int(self.clock() * 1_000) + DESKTOP_SESSION_TTL_SECONDS * 1_000,
            authorization["desktop_session_expires_at"],
        )

    def test_tool_permissions_are_derived_from_the_pairing_scopes(self):
        control_only = allowed_tools_for_scopes([DESKTOP_CONTROL])
        with_external_files = allowed_tools_for_scopes(
            [DESKTOP_CONTROL, DESKTOP_EXTERNAL_FILES]
        )
        with_task_control = allowed_tools_for_scopes(
            [DESKTOP_CONTROL, DESKTOP_NATIVE_TOOLS]
        )

        self.assertIn(SCREENSHOT, control_only)
        self.assertNotIn(FILE_SELECT, control_only)
        self.assertNotIn(TASK_PAUSE, control_only)
        self.assertNotIn("desktop.window.review", control_only)
        self.assertIn("desktop.window.review", with_task_control)
        self.assertIn(FILE_SELECT, with_external_files)
        self.assertIn(TASK_PAUSE, with_task_control)

    def window_fixture(self):
        from unittest.mock import Mock
        from desktop_window_review import WINDOW_REVIEW, Window

        provider = Mock()
        provider.foreground.return_value = Window(10, 27, "Synthetic private title", (20, 30, 200, 180))
        provider.capture.return_value = self.manager._screenshot_provider()
        self.manager._window_review.provider = provider
        auth = self.authorize()

        def send(stage, window="", revision=""):
            request = self.request(auth, WINDOW_REVIEW, {
                "stage": stage, "window": window, "revision": revision,
            })
            result = self.manager.execute_request(request, self.client)
            self.assertTrue(self.identity.verify(result))
            return result

        token = send("identify")["output"]["window"]
        provider.capture.assert_not_called()
        return provider, send, token

    def named_window_fixture(self):
        from unittest.mock import Mock
        from desktop_window_review import WINDOW_REVIEW, Window
        from desktop_surfaces import window_identity

        auth = self.authorize()
        view = self.manager._window_review.provider = Mock()
        view.foreground.return_value = Window(12, 29, "WeChat - Client A", (0, 0, 320, 240))
        view.process.side_effect = lambda pid: {27: ("chrome.exe", 40), 29: ("weixin.exe", 42)}.get(pid)
        view.capture.return_value = self.manager._screenshot_provider()
        rows = [{"title": "Unrelated notes", "window_id": window_identity(10, 27), "process_id": 27, "foreground": True},
                {"title": "WeChat - Client A", "window_id": window_identity(12, 29), "process_id": 29, "foreground": False},
                {"title": "微信 - Client B", "window_id": window_identity(13, 29), "process_id": 29, "foreground": False}]
        self.surfaces.windows = Mock(return_value=rows)
        self.surfaces.activate_window = Mock(return_value=True)

        def send(stage="locate", query="微信", token=None, revision=""):
            args = {"stage": stage, "query": query} if token is None else {
                "stage": stage, "window": token, "revision": revision}
            result = self.manager.execute_request(self.request(auth, WINDOW_REVIEW, args), self.client)
            self.assertTrue(self.identity.verify(result))
            return result

        return send, rows, view, auth["authorization_id"]

    def test_locate_returns_only_matches_and_switches_once_after_selection(self):
        send, rows, view, _ = self.named_window_fixture()
        result = send()
        options = result["output"]["choices"]
        self.assertEqual([r["title"] for r in rows[1:]], [r["title"] for r in options])
        self.assertNotIn("Unrelated notes", str(result))
        self.assertNotIn(rows[1]["window_id"], str(result))
        view.capture.assert_not_called()
        self.surfaces.activate_window.assert_not_called()
        self.assertEqual("succeeded", send("open_preview", token=options[0]["window"])["status"])
        for option in options:
            self.assertEqual("failed", send("open_preview", token=option["window"])["status"])
        self.surfaces.activate_window.assert_called_once_with(rows[1]["window_id"])
        view.capture.assert_called_once_with(view.foreground.return_value)
        view.wheel.assert_not_called()
        self.assertNotIn("Client A", self.decrypted_state_text())

    def test_wechat_day_is_scoped_to_the_signed_frame_and_omitted_at_midnight(self):
        from datetime import date
        from unittest.mock import patch

        send, _, _, _ = self.named_window_fixture()
        for after in (16, 17):
            choice = send()["output"]["choices"][0]
            with patch("desktop_window_review.date") as clock:
                clock.today.side_effect = [date(2026, 12, 16), date(2026, 12, after)]
                preview = send("open_preview", token=choice["window"])["output"]
            self.assertEqual("wechat", preview["checked_source_v1"])
            if after == 16:
                self.assertEqual("2026-12-16", preview["capture_day_v1"])
            else:
                self.assertNotIn("capture_day_v1", preview)

    def test_source_excludes_unrelated_processes_and_pins_the_client_instance(self):
        send, rows, view, _ = self.named_window_fixture()
        rows[0]["title"] = "WeChat - Notes"
        view.process.side_effect = lambda pid: ("notepad.exe", 3) if pid == 27 else ("wechat.exe", 1)
        result = send()["output"]
        self.assertEqual("wechat", result["source_check_v1"])
        self.assertNotIn("Notes", str(result))
        self.assertEqual(2, len(result["choices"]))
        view.process.side_effect = lambda pid: ("wechat.exe", 2)
        result = send("open_preview", token=result["choices"][0]["window"])
        self.assertEqual("window_selection_changed", result["error"]["code"])
        self.surfaces.activate_window.assert_not_called()
        view.capture.assert_not_called()

    def tab_fixture(self):
        from unittest.mock import Mock
        from desktop_browser_tabs import BrowserTab
        from desktop_window_review import Window

        send, rows, view, auth = self.named_window_fixture()
        rows[0]["title"] = "Unrelated notes - Google Chrome"
        before = Window(10, 27, rows[0]["title"], (0, 0, 320, 240))
        after = Window(10, 27, "Taobao orders - Google Chrome", before.bounds)
        view.foreground.return_value = before
        tabs = self.manager._window_review.tabs = Mock()
        tabs.candidate.side_effect = lambda row: row is rows[0]
        tabs.page_identity.return_value = "f" * 64
        tabs.locate.return_value = [
            BrowserTab(rows[0]["window_id"], "chrome", "Taobao orders", (1, 7)),
            BrowserTab(rows[0]["window_id"], "chrome", "Taobao delivery", (1, 8))]
        def select(*args):
            view.foreground.return_value = after
        tabs.select.side_effect = select
        miss = send(query="Taobao")["output"]
        self.assertEqual("not_found", miss["outcome"])
        self.assertNotIn("Unrelated", str(miss))
        tabs.locate.assert_not_called()
        return send, tabs, view, auth, miss["tab_search_v1"]

    def test_tab_lookup_and_open_require_distinct_single_use_handles(self):
        send, tabs, view, _, key = self.tab_fixture()
        result = send("locate_tabs", token=key)
        self.assertEqual("succeeded", result["status"])
        self.assertNotIn("Unrelated", str(result))
        self.assertNotIn("runtime", str(result))
        choices = result["output"]["choices"]
        self.assertEqual(["Taobao orders", "Taobao delivery"], [t["title"] for t in choices])
        self.assertEqual("failed", send("locate_tabs", token=key)["status"])
        self.assertEqual("failed", send("open_preview", token=choices[0]["window"])["status"])
        tabs.select.assert_not_called()
        view.capture.assert_not_called()
        preview = send("open_tab", token=choices[0]["window"])
        self.assertEqual("succeeded", preview["status"])
        self.assertEqual("open_tab", preview["output"]["stage"])
        self.assertEqual("taobao", preview["output"]["checked_source_v1"])
        self.assertNotIn("capture_day_v1", preview["output"])
        self.assertEqual(("chrome", "taobao", (1, 7)), tabs.page_identity.call_args.args[2:])
        self.assertNotIn("f" * 64, str(preview))
        for choice in choices:
            self.assertEqual("failed", send("open_tab", token=choice["window"])["status"])
        tabs.locate.assert_called_once()
        tabs.select.assert_called_once()
        view.capture.assert_called_once()
        self.assertNotIn("Taobao orders", self.decrypted_state_text())

    def test_active_browser_title_alone_never_proves_the_site(self):
        from unittest.mock import Mock
        from desktop_browser_tabs import TabUnavailable
        from desktop_window_review import Window
        send, rows, view, _ = self.named_window_fixture()
        rows[0]["title"] = "Taobao - Orders - Google Chrome"
        view.foreground.return_value = Window(10, 27, rows[0]["title"], (0, 0, 320, 240))
        tabs = self.manager._window_review.tabs = Mock()
        tabs.candidate.side_effect = lambda row: row is rows[0]
        tabs.page_identity.side_effect = TabUnavailable("Private URL")
        choice, = send(query="淘宝")["output"]["choices"]
        result = send("open_preview", token=choice["window"])
        self.assertEqual("window_source_unverified", result["error"]["code"])
        self.assertNotIn("Private URL", str(result))
        view.capture.assert_not_called()
        tabs.select.assert_not_called()

    def test_same_title_navigation_during_preview_discards_the_entire_frame(self):
        send, tabs, view, _, key = self.tab_fixture()
        token = send("locate_tabs", token=key)["output"]["choices"][0]["window"]
        tabs.page_identity.side_effect = ["a" * 64, "b" * 64]
        response = send("open_tab", token=token)
        self.assertEqual("window_source_unverified", response["error"]["code"])
        self.assertNotIn("image_base64", str(response))
        self.assertNotIn(token, self.manager._window_review.pending)
        view.capture.assert_called_once()

    def test_same_title_navigation_invalidates_a_reviewed_scroll(self):
        send, tabs, view, _, key = self.tab_fixture()
        token = send("locate_tabs", token=key)["output"]["choices"][0]["window"]
        frame = send("open_tab", token=token)["output"]
        tabs.page_identity.return_value = "a" * 64
        result = send("scroll_down", token=token, revision=frame["revision"])
        self.assertEqual("window_preview_stale", result["error"]["code"])
        self.assertNotIn(token, self.manager._window_review.pending)
        view.wheel.assert_not_called()
        view.capture.assert_called_once()

    def test_stale_tab_title_does_not_capture_a_similarly_named_page(self):
        from desktop_window_review import Window
        send, tabs, view, _, key = self.tab_fixture()
        token = send("locate_tabs", token=key)["output"]["choices"][0]["window"]
        def wrong(*args):
            view.foreground.return_value = Window(10, 27, "Taobao orders draft - Google Chrome", (0, 0, 320, 240))
        tabs.select.side_effect = wrong
        self.assertEqual("window_switch_uncertain", send("open_tab", token=token)["error"]["code"])
        self.assertEqual("failed", send("open_tab", token=token)["status"])
        tabs.select.assert_called_once()
        view.capture.assert_not_called()

    def test_browser_permission_loss_prevents_selection(self):
        from desktop_control import WINDOW_SWITCH
        send, tabs, view, auth, key = self.tab_fixture()
        token = send("locate_tabs", token=key)["output"]["choices"][0]["window"]
        self.manager._state["authorizations"][auth]["allowed_tools"].remove(WINDOW_SWITCH)
        self.assertEqual("failed", send("open_tab", token=token)["status"])
        tabs.select.assert_not_called()
        view.capture.assert_not_called()

    def test_tab_search_never_extends_an_expired_window_lookup(self):
        send, tabs, view, _, key = self.tab_fixture()
        self.clock.value += 46
        self.assertEqual("window_selection_expired", send("locate_tabs", token=key)["error"]["code"])
        tabs.locate.assert_not_called()
        view.capture.assert_not_called()

    def test_locate_no_matches_scope_limit_and_duplicate_title_are_not_authority(self):
        send, rows, view, _ = self.named_window_fixture()
        self.assertEqual("not_found", send(query="Taobao")["output"]["outcome"])
        self.assertEqual("failed", send(query=".*")["status"])
        token = send()["output"]["choices"][0]["window"]
        rows[1]["title"] = "WeChat - Another account"
        self.assertEqual("window_selection_changed", send("open_preview", token=token)["error"]["code"])
        rows.extend([dict(rows[1]) for _ in range(5)])
        self.assertEqual({"stage": "locate", "outcome": "narrow", "choices": []}, send()["output"])
        self.surfaces.activate_window.assert_not_called()
        view.capture.assert_not_called()

    def test_switch_requires_fresh_selection_and_separate_activation_permission(self):
        send, _, view, auth = self.named_window_fixture()
        token = send()["output"]["choices"][0]["window"]
        self.clock.value += 61
        self.assertEqual("window_selection_expired", send("open_preview", token=token)["error"]["code"])
        token = send()["output"]["choices"][0]["window"]
        tools = self.manager._state["authorizations"][auth]["allowed_tools"]
        self.manager._state["authorizations"][auth]["allowed_tools"] = [t for t in tools if t != WINDOW_ACTIVATE]
        self.assertEqual("failed", send("open_preview", token=token)["status"])
        self.surfaces.activate_window.assert_not_called()
        view.capture.assert_not_called()

    def test_switch_ack_is_not_proof_that_the_matching_window_is_in_front(self):
        send, rows, view, _ = self.named_window_fixture()
        token = send()["output"]["choices"][1]["window"]
        self.assertEqual("window_switch_uncertain", send("open_preview", token=token)["error"]["code"])
        self.surfaces.activate_window.assert_called_once_with(rows[2]["window_id"])
        view.capture.assert_not_called()

    def test_window_review_one_use_signed_images_and_no_persistence(self):
        provider, send, token = self.window_fixture()
        preview = send("preview", token)
        digest = hashlib.sha256(b"\xff\xd8\xff\xd9").hexdigest()
        self.assertEqual(digest, preview["evidence_sha256"])
        self.assertEqual(digest, preview["output"]["revision"])
        provider.wheel.side_effect = lambda *_: provider.capture.return_value.update(image_base64="YWJjZA==")
        after = send("scroll_down", token, digest)
        self.assertTrue(after["output"]["frame_changed"])
        self.assertEqual(hashlib.sha256(b"abcd").hexdigest(), after["evidence_sha256"])
        self.assertEqual("failed", send("scroll_down", token, digest)["status"])
        provider.wheel.assert_called_once_with(provider.foreground.return_value, -120)
        state = self.decrypted_state_text()
        for secret in ("Synthetic private title", "YWJjZA==", "/9j/2Q==", token):
            self.assertNotIn(secret, state)

    def test_window_review_no_change_is_reported(self):
        provider, send, token = self.window_fixture()
        digest = send("preview", token)["output"]["revision"]
        result = send("scroll_up", token, digest)
        self.assertFalse(result["output"]["frame_changed"])
        self.assertNotIn("next_window", result["output"])
        provider.wheel.assert_called_once_with(provider.foreground.return_value, 120)

    def test_window_scroll_chain_rotates_after_each_verified_change_and_refuses_duplicate(self):
        provider, send, token = self.window_fixture()
        images = iter((b"abcd", b"abcde"))
        def change_frame(*_):
            frame = next(images)
            provider.capture.return_value = dict(provider.capture.return_value,
                image_base64=base64.b64encode(frame).decode("ascii"), bytes=len(frame))
        provider.wheel.side_effect = change_frame
        start = send("preview", token)["output"]
        self.assertEqual(token, start["next_window"])
        page = send("scroll_down", token, start["revision"])["output"]
        self.assertNotEqual(token, page["next_window"])
        self.assertEqual("failed", send("scroll_down", token, start["revision"])["status"])
        following = send("scroll_down", page["next_window"], page["revision"])["output"]
        self.assertNotIn(following["next_window"], (token, page["next_window"]))
        self.assertNotEqual(following["revision"], page["revision"])
        self.assertEqual(2, provider.wheel.call_count)
        self.assertNotIn(following["next_window"], self.decrypted_state_text())

    def test_same_title_on_another_window_cannot_receive_followup(self):
        from desktop_window_review import Window
        provider, send, token = self.window_fixture()
        preview = send("preview", token)["output"]
        target = provider.foreground.return_value
        provider.foreground.return_value = Window(11, target.pid, target.title, target.bounds)
        failed = send("scroll_down", token, preview["revision"])
        self.assertEqual("window_preview_stale", failed["error"]["code"])
        provider.foreground.return_value = target
        self.assertEqual("failed", send("scroll_down", token, preview["revision"])["status"])
        provider.wheel.assert_not_called()

    def test_focus_lost_after_gesture_is_not_reported_as_no_input(self):
        provider, send, token = self.window_fixture()
        preview = send("preview", token)["output"]
        provider.wheel.side_effect = lambda *_: setattr(provider.foreground, "return_value", None)
        failed = send("scroll_down", token, preview["revision"])
        self.assertEqual("failed", failed["status"])
        self.assertNotEqual("window_preview_stale", failed["error"]["code"])
        self.assertEqual("failed", send("scroll_down", token, preview["revision"])["status"])
        provider.wheel.assert_called_once()

    def test_window_review_rejects_changed_pixels_and_focus(self):
        provider, send, token = self.window_fixture()
        digest = send("preview", token)["output"]["revision"]
        provider.capture.return_value.update(image_base64="YWJjZA==")
        self.assertEqual("failed", send("scroll_down", token, digest)["status"])
        other = send("identify")["output"]["window"]
        provider.foreground.return_value = None
        self.assertEqual("failed", send("preview", other)["status"])
        provider.wheel.assert_not_called()

    def test_window_review_rechecks_lock_and_expiration_before_scroll(self):
        provider, send, token = self.window_fixture()
        digest = send("preview", token)["output"]["revision"]
        self.clock.value += 46
        self.assertEqual("failed", send("scroll_up", token, digest)["status"])
        token = send("identify")["output"]["window"]
        digest = send("preview", token)["output"]["revision"]
        provider.capture.side_effect = lambda *_: setattr(self.input, "locked", True) or provider.capture.return_value
        self.assertEqual("failed", send("scroll_up", token, digest)["status"])
        provider.wheel.assert_not_called()

    def test_window_review_never_scrolls_without_preview_or_across_sessions(self):
        from desktop_window_review import ReviewError
        provider, send, token = self.window_fixture()
        with self.assertRaises(ReviewError):
            self.manager._window_review.execute("other", {
                "stage": "preview", "window": token, "revision": ""
            }, lambda: None)
        for stage in ("scroll_up", "click", "type_text"):
            self.assertEqual("failed", send(stage, token)["status"])
        provider.wheel.assert_not_called()
        provider.capture.assert_not_called()

    def test_locked_desktop_rejects_remote_actions_by_default(self):
        authorization = self.authorize()
        self.input.locked = True

        receipt = self.manager.execute_request(
            self.request(authorization),
            self.client,
        )

        self.assertEqual("failed", receipt["status"])
        self.assertEqual("desktop_locked", receipt["error_code"])

    def test_expired_desktop_session_does_not_revoke_pairing(self):
        authorization = self.authorize()
        self.clock.value += DESKTOP_SESSION_TTL_SECONDS + 1

        with self.assertRaises(DesktopControlError) as raised:
            self.manager.execute_request(
                self.request(authorization),
                self.client,
            )

        self.assertEqual("tool_handle_expired", raised.exception.code)
        self.assertTrue(raised.exception.retryable)
        self.assertEqual(
            "active",
            self.manager.status()["authorizations"][0]["status"],
        )

    def test_repairing_refreshes_the_authorized_standard_tool_set(self):
        authorization = self.authorize()
        authorization_id = authorization["authorization_id"]
        self.manager._state["authorizations"][authorization_id]["allowed_tools"] = [
            SCREENSHOT
        ]
        offer = self.manager.create_offer("renewed-pair-token")

        rebound = self.manager.accept_pairing_offer(
            offer["token"],
            "renewed-pair-token",
            self.client,
        )

        self.assertEqual(authorization_id, rebound["authorization_id"])
        self.assertEqual(list(DEFAULT_ALLOWED_TOOLS), rebound["allowed_tools"])

    def test_restricted_pairing_cannot_be_promoted_by_the_control_offer(self):
        self.manager.update_settings(enabled=True)
        offer = self.manager.create_offer("pair-token")
        restricted = {
            **self.client,
            "access": grant_for_executor(
                False,
                issued_at_millis=int(self.clock() * 1_000),
            ),
        }

        with self.assertRaises(DesktopControlError) as raised:
            self.manager.accept_pairing_offer(
                offer["token"],
                "pair-token",
                restricted,
            )

        self.assertEqual("desktop_executor_scope_required", raised.exception.code)
        self.assertEqual([], self.manager.status()["authorizations"])

    def test_offer_is_rejected_if_executor_is_disabled_before_pairing_completes(self):
        self.manager.update_settings(enabled=True)
        offer = self.manager.create_offer("pair-token")
        self.manager.update_settings(enabled=False)
        with self.assertRaises(DesktopControlError) as raised:
            self.manager.accept_pairing_offer(offer["token"], "pair-token", self.client)
        self.assertEqual("desktop_executor_disabled", raised.exception.code)

    def test_authorized_screenshot_emits_running_and_replays_without_recapture(self):
        authorization = self.authorize()
        action_id = str(uuid.uuid4())
        events = []
        request = self.request(authorization, action_id=action_id)
        result = self.manager.execute_request(request, self.client, on_running=events.append)
        self.assertEqual("succeeded", result["status"])
        self.assertEqual(SCREENSHOT, result["tool_id"])
        self.assertEqual(4, result["receipt_version"])
        self.assertEqual(
            authorization["desktop_session_id"],
            result["desktop_session_id"],
        )
        self.assertTrue(self.identity.verify(result))
        self.assertEqual("galaxyssi:" + "a" * 16, result["controller_app_instance_id"])
        self.assertEqual("Test Phone", result["controller_name"])
        self.assertEqual("android", result["controller_platform"])
        self.assertEqual("a" * 64, result["controller_fingerprint"])
        self.assertEqual(
            hashlib.sha256(b"\xff\xd8\xff\xd9").hexdigest(),
            result["evidence_sha256"],
        )
        self.assertEqual(1, len(events))
        self.assertEqual(1, self.screenshot_calls)
        replay = self.manager.execute_request(request, self.client)
        self.assertTrue(replay["replayed"])
        self.assertTrue(self.identity.verify(replay))
        self.assertEqual(1, self.screenshot_calls)
        state_text = self.raw_state()
        self.assertNotIn("/9j/2Q==", state_text)
        self.assertIn(PROTOCOL, state_text)
        self.assertNotIn(authorization["authorization_id"], state_text)
        self.assertNotIn(self.client["identity_fingerprint"], state_text)

    def test_low_rate_stream_frame_is_signed_without_persisting_activity(self):
        authorization = self.authorize()
        before = self.manager.status(self.client["client_route_id"])
        events = []
        request = self.request(
            authorization,
            SCREENSHOT,
            {"stream_frame": True, "stream_fps": 3},
        )

        receipt = self.manager.execute_request(
            request,
            self.client,
            on_running=events.append,
        )

        after = self.manager.status(self.client["client_route_id"])
        self.assertEqual("succeeded", receipt["status"])
        self.assertTrue(receipt["output"]["stream_frame"])
        self.assertEqual(3, receipt["output"]["stream_fps"])
        self.assertTrue(self.identity.verify(receipt))
        self.assertEqual([], events)
        self.assertEqual(before["recent_receipts"], after["recent_receipts"])
        self.assertEqual(before["recent_audit"], after["recent_audit"])
        replay = self.manager.execute_request(request, self.client)
        self.assertTrue(replay["replayed"])
        self.assertTrue(self.identity.verify(replay))
        self.assertEqual(1, self.screenshot_calls)

    def test_fast_stream_coalesces_waiting_frames_and_signs_skips(self):
        from concurrent.futures import ThreadPoolExecutor

        authorization = self.authorize()
        self.assertEqual(30, authorization["screenshot_stream_max_fps"])
        frame = {"stream_frame": True, "stream_fps": 30}
        first = self.request(authorization, SCREENSHOT, frame)
        self.clock.value += 0.034
        second = self.request(authorization, SCREENSHOT, frame)
        before = self.raw_state()
        # Both requests have passed validation before either can start capturing.
        barrier = threading.Barrier(2, timeout=2)
        lock = self.manager._input_lock

        class ContendedLock:
            def __enter__(self):
                barrier.wait()
                lock.acquire()

            def __exit__(self, *_):
                lock.release()

        self.manager._input_lock = ContendedLock()
        with ThreadPoolExecutor(max_workers=2) as pool:
            old, latest = list(pool.map(
                lambda req: self.manager.execute_request(req, self.client), (first, second)
            ))
        self.assertTrue(old["output"]["stream_skipped"])
        self.assertNotIn("screenshot", old["output"])
        self.assertIn("screenshot", latest["output"])
        self.assertEqual(1, self.screenshot_calls)
        self.assertEqual(before, self.raw_state())
        self.assertFalse(self.manager._waiting_stream_frames)
        for receipt in (old, latest):
            self.assertTrue(self.identity.verify(receipt))
            self.assertEqual(30, receipt["output"]["stream_fps"])

    def test_fast_stream_rechecks_lock_and_tool_permission(self):
        authorization = self.authorize()
        frame = {"stream_frame": True, "stream_fps": 30}
        self.input.locked = True
        locked = self.manager.execute_request(self.request(authorization, SCREENSHOT, frame), self.client)
        self.assertTrue(self.identity.verify(locked))
        self.assertEqual("desktop_locked", locked["error"]["code"])
        self.assertFalse(self.manager._waiting_stream_frames)
        self.input.locked = False
        self.manager._state["authorizations"][authorization["authorization_id"]]["allowed_tools"] = []
        with self.assertRaises(DesktopControlError) as raised:
            self.manager.execute_request(self.request(authorization, SCREENSHOT, frame), self.client)
        self.assertEqual("tool_not_allowed", raised.exception.code)
        self.assertEqual(0, self.screenshot_calls)

    def test_stream_rejects_invalid_rate_and_non_screenshot_tool(self):
        authorization = self.authorize()

        for fps in (0, 31, True, 30.5, "fast"):
            with self.subTest(fps=fps), self.assertRaises(DesktopControlError) as raised:
                self.manager.execute_request(
                    self.request(
                        authorization,
                        SCREENSHOT,
                        {"stream_frame": True, "stream_fps": fps},
                    ),
                    self.client,
                )
            self.assertEqual("invalid_input", raised.exception.code)

        with self.assertRaises(DesktopControlError) as raised:
            self.manager.execute_request(
                self.request(
                    authorization,
                    TYPE_TEXT,
                    {"text": "private", "stream_frame": True, "stream_fps": 1},
                ),
                self.client,
            )
        self.assertEqual("invalid_input", raised.exception.code)

    def test_perception_receipt_is_signed_but_sensitive_layers_are_not_persisted(self):
        authorization = self.authorize()
        before = self.manager.status(self.client["client_route_id"])
        calls = []

        class FakePerception:
            def capture(self, **options):
                calls.append(dict(options))
                return {
                    "contract_version": "galaxyssi.desktop-perception/1.0",
                    "capture_id": "capture-1",
                    "captured_at": 1_800_000_000_000,
                    "available_layers": ["ui_tree", "ocr", "screenshot"],
                    "preferred_grounding": "ui_tree",
                    "untrusted_evidence": True,
                    "active_window": {"title": "Private window"},
                    "ui_tree": {
                        "status": "available",
                        "element_count": 1,
                        "elements": [{"name": "Private control"}],
                    },
                    "ocr": {
                        "status": "available",
                        "character_count": 11,
                        "text": "Private OCR",
                    },
                    "screenshot_layer": {"status": "available"},
                    "screenshot": {
                        "image_mime": "image/jpeg",
                        "image_base64": "/9j/2Q==",
                        "width": 960,
                        "height": 540,
                        "original_width": 1920,
                        "original_height": 1080,
                        "bytes": 4,
                        "captured_at": 1_800_000_000_000,
                    },
                }

        self.manager._perception = FakePerception()
        self.manager._custom_perception_service = True
        request = self.request(authorization, PERCEIVE, {})
        receipt = self.manager.execute_request(request, self.client)
        after = self.manager.status(self.client["client_route_id"])

        self.assertEqual("succeeded", receipt["status"])
        self.assertTrue(self.identity.verify(receipt))
        self.assertEqual("Private OCR", receipt["output"]["ocr"]["text"])
        self.assertEqual(1, len(calls))
        self.assertEqual(before["recent_receipts"], after["recent_receipts"])
        self.assertEqual(len(before["recent_audit"]) + 1, len(after["recent_audit"]))
        replay = self.manager.execute_request(request, self.client)
        self.assertTrue(replay["replayed"])
        self.assertEqual(1, len(calls))
        persisted = self.raw_state()
        self.assertNotIn("Private OCR", persisted)
        self.assertNotIn("Private control", persisted)
        self.assertNotIn("Private window", persisted)

    def test_surface_catalog_selection_scopes_screenshot_and_click(self):
        authorization = self.authorize()

        listed = self.manager.execute_request(
            self.request(authorization, SURFACE_LIST),
            self.client,
        )
        selected = self.manager.execute_request(
            self.request(
                authorization,
                SURFACE_SELECT,
                {"display_id": "display:left"},
            ),
            self.client,
        )
        screenshot = self.manager.execute_request(
            self.request(authorization, SCREENSHOT),
            self.client,
        )
        clicked = self.manager.execute_request(
            self.request(
                authorization,
                CLICK_XY,
                {
                    "x": 640,
                    "y": 512,
                    "button": "left",
                    "coordinate_width": 1280,
                    "coordinate_height": 1024,
                },
            ),
            self.client,
        )

        self.assertEqual(2, listed["output"]["surface_catalog"]["display_count"])
        self.assertEqual(
            "display:left",
            selected["output"]["surface_catalog"]["selection"]["selected_display_id"],
        )
        self.assertEqual(
            "display:left",
            screenshot["output"]["screenshot"]["surface"]["display_id"],
        )
        self.assertEqual("succeeded", clicked["status"])
        self.assertEqual(
            {"left": -1280, "top": 40, "width": 1280, "height": 1024},
            self.input.target_bounds,
        )

    def test_window_activation_updates_session_and_captures_selected_window(self):
        authorization = self.authorize()

        activated = self.manager.execute_request(
            self.request(
                authorization,
                WINDOW_ACTIVATE,
                {"window_id": "window:browser"},
            ),
            self.client,
        )

        self.assertEqual("succeeded", activated["status"])
        self.assertEqual(["window:browser"], self.surfaces.activated)
        self.assertEqual(
            "window:browser",
            activated["output"]["surface_catalog"]["selection"]["selected_window_id"],
        )
        self.assertEqual(
            "window:browser",
            activated["post_screenshot"]["surface"]["window_id"],
        )

    def test_duplicate_action_with_different_input_is_rejected(self):
        authorization = self.authorize()
        action_id = str(uuid.uuid4())
        first = self.request(
            authorization,
            CLICK_XY,
            {"x": 100, "y": 200, "button": "left"},
            action_id,
        )
        self.assertEqual("succeeded", self.manager.execute_request(first, self.client)["status"])
        conflicting = self.request(
            authorization,
            CLICK_XY,
            {"x": 101, "y": 200, "button": "left"},
            action_id,
        )
        with self.assertRaises(DesktopControlError) as raised:
            self.manager.execute_request(conflicting, self.client)
        self.assertEqual("duplicate_action_conflict", raised.exception.code)

    def test_click_and_text_are_executed_but_text_is_redacted_from_audit(self):
        authorization = self.authorize()
        click = self.manager.execute_request(
            self.request(authorization, CLICK_XY, {"x": 100, "y": 200, "button": "left"}),
            self.client,
        )
        self.assertEqual("succeeded", click["status"])
        secret = "private text must not enter the audit log"
        typed = self.manager.execute_request(
            self.request(authorization, TYPE_TEXT, {"text": secret}),
            self.client,
        )
        self.assertEqual("succeeded", typed["status"])
        state_text = self.raw_state()
        self.assertNotIn(secret, state_text)
        self.assertIn("typed 41 chars", self.decrypted_state_text())

    def test_window_switch_and_file_select_use_standard_tools(self):
        authorization = self.authorize()
        selected = Path(self.temporary.name) / "private project.txt"
        selected.write_text("private", encoding="utf-8")

        next_window = self.manager.execute_request(
            self.request(
                authorization,
                WINDOW_SWITCH,
                {"direction": "next"},
            ),
            self.client,
        )
        previous_window = self.manager.execute_request(
            self.request(
                authorization,
                WINDOW_SWITCH,
                {"direction": "previous"},
            ),
            self.client,
        )
        file_selection = self.manager.execute_request(
            self.request(
                authorization,
                FILE_SELECT,
                {"path": str(selected)},
            ),
            self.client,
        )

        self.assertEqual("succeeded", next_window["status"])
        self.assertEqual("succeeded", previous_window["status"])
        self.assertEqual("succeeded", file_selection["status"])
        self.assertEqual(
            [
                ("window_switch", "next"),
                ("window_switch", "previous"),
                ("file_select", str(selected.resolve())),
            ],
            self.input.calls,
        )
        self.assertEqual("private project.txt", file_selection["output"]["file_name"])
        state_text = self.raw_state()
        self.assertNotIn(str(selected), state_text)
        self.assertIn(
            "selected an existing file in the active file dialog",
            self.decrypted_state_text(),
        )

    def test_file_select_rejects_missing_files_without_input(self):
        authorization = self.authorize()
        missing = Path(self.temporary.name) / "missing.txt"

        receipt = self.manager.execute_request(
            self.request(
                authorization,
                FILE_SELECT,
                {"path": str(missing)},
            ),
            self.client,
        )

        self.assertEqual("failed", receipt["status"])
        self.assertEqual("file_not_found", receipt["error_code"])
        self.assertEqual([], self.input.calls)
        self.assertNotIn(str(missing), str(receipt))

    def test_swipe_positions_pointer_before_scroll_without_click(self):
        args = dict(interactive_input=True, delta=-240, x=300, y=50, coordinate_width=1920, coordinate_height=1080)
        receipt = self.manager.execute_request(self.request(self.authorize(), SCROLL, args), self.client)
        self.assertEqual("succeeded", receipt["status"])
        self.assertEqual([("move", 300, 50, 1920, 1080), ("scroll", -240)], self.input.calls)

    def test_swipe_rejects_incomplete_or_outside_anchor(self):
        auth = self.authorize()
        for point in [dict(y=0), dict(x=100, y=0, coordinate_width=100, coordinate_height=50)]:
            args = dict(interactive_input=True, delta=120, **point)
            receipt = self.manager.execute_request(self.request(auth, SCROLL, args), self.client)
            self.assertNotEqual("succeeded", receipt["status"])
        self.assertFalse(self.input.calls)

    def test_click_coordinate_space_is_forwarded_and_scaled_for_windows_dpi(self):
        authorization = self.authorize()
        click = self.manager.execute_request(
            self.request(
                authorization,
                CLICK_XY,
                {
                    "x": 3000,
                    "y": 1800,
                    "button": "left",
                    "coordinate_width": 3840,
                    "coordinate_height": 2160,
                },
            ),
            self.client,
        )
        self.assertEqual("succeeded", click["status"])
        self.assertEqual((3840, 2160), self.input.coordinate_space)
        self.assertEqual(
            (1200, 719),
            WindowsInputController.scale_point(
                3000,
                1800,
                source_width=3840,
                source_height=2160,
                target_width=1536,
                target_height=864,
            ),
        )

    def test_identity_mismatch_expiry_disable_and_revoke_are_rejected(self):
        authorization = self.authorize()
        request = self.request(authorization)
        mismatched = {**self.client, "identity_fingerprint": "b" * 64}
        with self.assertRaises(DesktopControlError) as mismatch:
            self.manager.execute_request(request, mismatched)
        self.assertEqual("authorization_identity_mismatch", mismatch.exception.code)

        expired = self.request(authorization)
        self.clock.value += 31
        with self.assertRaises(DesktopControlError) as expiry:
            self.manager.execute_request(expired, self.client)
        self.assertEqual("message_expired", expiry.exception.code)

        self.manager.update_settings(enabled=False)
        with self.assertRaises(DesktopControlError) as disabled:
            self.manager.execute_request(self.request(authorization), self.client)
        self.assertEqual("desktop_executor_disabled", disabled.exception.code)

        self.manager.update_settings(enabled=True)
        self.manager.revoke_by_client(authorization["authorization_id"], self.client)
        with self.assertRaises(DesktopControlError) as revoked:
            self.manager.execute_request(self.request(authorization), self.client)
        self.assertEqual("authorization_not_found", revoked.exception.code)

    def test_execution_rejects_downgraded_or_replaced_pairing_grants(self):
        authorization = self.authorize()
        restricted = {
            **self.client,
            "access": grant_for_executor(
                False,
                issued_at_millis=int(self.clock() * 1_000),
            ),
        }
        with self.assertRaises(DesktopControlError) as downgraded:
            self.manager.execute_request(self.request(authorization), restricted)
        self.assertEqual("desktop_executor_scope_required", downgraded.exception.code)

        replaced_grant = {
            **self.client,
            "access": grant_for_executor(
                True,
                issued_at_millis=int(self.clock() * 1_000) + 1,
            ),
        }
        with self.assertRaises(DesktopControlError) as replaced:
            self.manager.execute_request(self.request(authorization), replaced_grant)
        self.assertEqual("pairing_authorization_stale", replaced.exception.code)

    def test_pairing_authorization_survives_restart_without_another_approval(self):
        authorization = self.authorize()
        reloaded_handles = ToolHandleRegistry(now=self.clock)
        reloaded = DesktopControlManager(
            Path(self.temporary.name) / "control.json",
            now=self.clock,
            screenshot_provider=lambda: {
                "image_mime": "image/jpeg",
                "image_base64": "/9j/2Q==",
                "width": 1,
                "height": 1,
                "original_width": 1,
                "original_height": 1,
                "bytes": 4,
                "captured_at": int(self.clock() * 1_000),
            },
            input_controller=self.input,
            identity_provider=self.identity.identity,
            receipt_signer=self.identity.sign,
            handle_registry=reloaded_handles,
        )

        restored = reloaded.status(self.client["client_route_id"])["authorizations"][0]
        self.assertEqual(authorization["authorization_id"], restored["authorization_id"])
        self.assertEqual("active", restored["status"])
        self.assertNotEqual(authorization["desktop_session_id"], restored["desktop_session_id"])
        self.assertEqual(
            "succeeded",
            reloaded.execute_request(
                self.request(restored),
                self.client,
            )["status"],
        )

    def test_surface_selection_follows_rotated_session_after_restart(self):
        authorization = self.authorize()
        selected = self.manager.execute_request(
            self.request(
                authorization,
                SURFACE_SELECT,
                {"display_id": "display:left"},
            ),
            self.client,
        )
        self.assertEqual("succeeded", selected["status"])

        reloaded = DesktopControlManager(
            Path(self.temporary.name) / "control.json",
            now=self.clock,
            screenshot_provider=lambda: {
                "image_mime": "image/jpeg",
                "image_base64": "/9j/2Q==",
                "width": 640,
                "height": 512,
                "original_width": 1280,
                "original_height": 1024,
                "bytes": 4,
                "captured_at": int(self.clock() * 1_000),
            },
            input_controller=self.input,
            identity_provider=self.identity.identity,
            receipt_signer=self.identity.sign,
            handle_registry=ToolHandleRegistry(now=self.clock),
            surface_provider=self.surfaces,
        )
        refreshed = reloaded.status(
            self.client["client_route_id"]
        )["authorizations"][0]
        self.assertNotEqual(
            authorization["desktop_session_id"],
            refreshed["desktop_session_id"],
        )

        screenshot = reloaded.execute_request(
            self.request(refreshed),
            self.client,
        )

        self.assertEqual(
            "display:left",
            screenshot["output"]["screenshot"]["surface"]["display_id"],
        )

    def test_explicit_desktop_session_is_required_and_route_scoped(self):
        authorization = self.authorize()
        missing = self.request(authorization)
        missing.pop("desktop_session_id")
        with self.assertRaises(DesktopControlError) as required:
            self.manager.execute_request(missing, self.client)
        self.assertEqual("desktop_session_required", required.exception.code)

        released = self.request(authorization)
        self.assertTrue(
            self.handles.release(
                authorization["desktop_session_id"],
                scope=ToolHandleScope(
                    self.client["client_route_id"],
                    authorization["authorization_id"],
                ),
            )
        )
        with self.assertRaises(DesktopControlError) as stale:
            self.manager.execute_request(released, self.client)
        self.assertEqual("tool_handle_not_found", stale.exception.code)
        self.assertTrue(stale.exception.retryable)

        refreshed = self.manager.status(
            self.client["client_route_id"]
        )["authorizations"][0]
        wrong_scope = self.handles.create(
            kind="desktop_session",
            resource_id=refreshed["authorization_id"],
            scope=ToolHandleScope("another-client-route"),
            capabilities=[SCREENSHOT],
        )
        crossed = self.request(refreshed)
        crossed["desktop_session_id"] = wrong_scope["handle_id"]
        with self.assertRaises(DesktopControlError) as mismatch:
            self.manager.execute_request(crossed, self.client)
        self.assertEqual("tool_handle_owner_mismatch", mismatch.exception.code)

    def test_revocation_while_waiting_for_input_lock_prevents_execution(self):
        authorization = self.authorize()
        request = self.request(
            authorization,
            CLICK_XY,
            {"x": 10, "y": 20, "button": "left"},
        )
        running = threading.Event()
        completed = []
        self.manager._input_lock.acquire()
        worker = threading.Thread(
            target=lambda: completed.append(
                self.manager.execute_request(
                    request,
                    self.client,
                    on_running=lambda _event: running.set(),
                )
            ),
        )
        worker.start()
        self.assertTrue(running.wait(timeout=2))
        self.manager.revoke_by_client(authorization["authorization_id"], self.client)
        self.manager._input_lock.release()
        worker.join(timeout=2)

        self.assertFalse(worker.is_alive())
        self.assertEqual([], self.input.calls)
        self.assertEqual("failed", completed[0]["status"])
        self.assertEqual("authorization_not_found", completed[0]["error"]["code"])
        self.assertTrue(self.identity.verify(completed[0]))

    def test_signed_receipts_survive_reload_without_screenshot_payloads(self):
        authorization = self.authorize()
        receipt = self.manager.execute_request(self.request(authorization), self.client)
        reloaded = DesktopControlManager(
            Path(self.temporary.name) / "control.json",
            now=self.clock,
            screenshot_provider=lambda: {},
            input_controller=self.input,
            identity_provider=self.identity.identity,
            receipt_signer=self.identity.sign,
            handle_registry=self.handles,
        )

        recent = reloaded.status(self.client["client_route_id"])["recent_receipts"]
        self.assertEqual(1, len(recent))
        self.assertEqual(receipt["receipt_id"], recent[0]["receipt_id"])
        self.assertTrue(self.identity.verify(recent[0]))
        self.assertNotIn("image_base64", recent[0]["output"]["screenshot"])
        self.assertEqual(
            receipt["evidence_sha256"],
            recent[0]["output"]["screenshot"]["image_sha256"],
        )
        self.assertIsNone(recent[0]["post_screenshot"])

    def test_failure_receipt_is_identity_signed_and_request_bound(self):
        authorization = self.authorize()
        request = self.request(authorization, TYPE_TEXT, {"text": "private"})
        receipt = self.manager.failure_receipt(
            request,
            self.client,
            DesktopControlError("desktop_control_busy", "Desktop control capacity is busy", retryable=True),
        )

        self.assertEqual("failed", receipt["status"])
        self.assertEqual("desktop_control_busy", receipt["error_code"])
        self.assertTrue(receipt["error_retryable"])
        self.assertTrue(self.identity.verify(receipt))
        self.assertEqual("Test Phone", receipt["controller_name"])
        self.assertEqual(
            hashlib.sha256(_canonical_json({"text": "private"})).hexdigest(),
            receipt["input_sha256"],
        )

    def test_controller_identity_and_result_are_tamper_evident(self):
        authorization = self.authorize()
        receipt = self.manager.execute_request(
            self.request(authorization),
            self.client,
        )

        for field, value in (
            ("controller_app_instance_id", "galaxyssi:other"),
            ("controller_name", "Other phone"),
            ("controller_platform", "ios"),
            ("tool_id", TYPE_TEXT),
            ("status", "failed"),
            ("completed_at", receipt["completed_at"] + 1),
        ):
            tampered = dict(receipt)
            tampered[field] = value
            self.assertFalse(self.identity.verify(tampered), field)

    def test_oversized_screenshot_is_rejected_before_transport(self):
        authorization = self.authorize()
        oversized = b"x" * 100_001
        self.manager._screenshot_provider = lambda: {
            "image_mime": "image/jpeg",
            "image_base64": base64.b64encode(oversized).decode("ascii"),
            "width": 960,
            "height": 540,
            "original_width": 1920,
            "original_height": 1080,
            "bytes": len(oversized),
            "captured_at": int(self.clock() * 1_000),
        }

        receipt = self.manager.execute_request(
            self.request(authorization),
            self.client,
        )

        self.assertEqual("failed", receipt["status"])
        self.assertEqual("screenshot_too_large", receipt["error_code"])
        self.assertTrue(self.identity.verify(receipt))
        self.assertNotIn("image_base64", str(receipt))

    def test_screenshot_byte_metadata_must_match_payload(self):
        authorization = self.authorize()
        self.manager._screenshot_provider = lambda: {
            "image_mime": "image/jpeg",
            "image_base64": "/9j/2Q==",
            "width": 1,
            "height": 1,
            "original_width": 1,
            "original_height": 1,
            "bytes": 5,
            "captured_at": int(self.clock() * 1_000),
        }

        receipt = self.manager.execute_request(
            self.request(authorization),
            self.client,
        )

        self.assertEqual("failed", receipt["status"])
        self.assertEqual("invalid_screenshot", receipt["error_code"])
        self.assertTrue(self.identity.verify(receipt))

    def test_request_digest_binds_task_action_and_controller_identity(self):
        authorization = self.authorize()
        original = self.request(authorization)
        first = self.manager.failure_receipt(
            original,
            self.client,
            DesktopControlError("test", "test"),
        )
        second = self.manager.failure_receipt(
            {**original, "task_id": "task-2"},
            self.client,
            DesktopControlError("test", "test"),
        )
        third = self.manager.failure_receipt(
            original,
            {**self.client, "client_route_id": "client-route-2"},
            DesktopControlError("test", "test"),
        )

        self.assertNotEqual(first["request_sha256"], second["request_sha256"])
        self.assertNotEqual(first["request_sha256"], third["request_sha256"])

    def test_route_scoped_status_only_contains_its_own_receipts(self):
        first_authorization = self.authorize()
        self.manager.execute_request(self.request(first_authorization), self.client)
        second_client = {
            **self.client,
            "client_route_id": "client-route-2",
            "identity_fingerprint": "b" * 64,
            "signal_name": "galaxyssi:" + "b" * 16,
            "display_name": "Second Phone",
        }
        offer = self.manager.create_offer("second-pair-token")
        second_pending = self.manager.accept_pairing_offer(
            offer["token"],
            "second-pair-token",
            second_client,
        )
        self.manager.execute_request(
            self.request(second_pending),
            second_client,
        )

        first_receipts = self.manager.status("client-route-1")["recent_receipts"]
        second_receipts = self.manager.status("client-route-2")["recent_receipts"]
        self.assertEqual(
            [first_authorization["authorization_id"]],
            [receipt["authorization_id"] for receipt in first_receipts],
        )
        self.assertEqual(
            [second_pending["authorization_id"]],
            [receipt["authorization_id"] for receipt in second_receipts],
        )


if __name__ == "__main__":
    unittest.main()

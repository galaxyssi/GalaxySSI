import json
import unittest
from unittest.mock import Mock, patch

from desktop_browser_tabs import BrowserTabs, TabUnavailable
from desktop_perception import DesktopPerceptionError
from desktop_surfaces import window_identity


class BrowserTabScopeTest(unittest.TestCase):
    def setUp(self):
        self.surfaces = Mock()
        self.surfaces.review_handle.return_value = 31
        self.tabs = BrowserTabs()
        self.row = {"window_id": window_identity(31, 73), "title": "Original page", "process_id": 73}
        self.item = {"index": 0, "runtime": [3, -7, 42], "browser": "msedge", "title": "Vendor orders"}
        run = patch("desktop_browser_tabs._run_powershell_json")
        self.run = run.start()
        self.addCleanup(run.stop)

    def locate(self, *items, terms=("vendor",)):
        self.run.return_value = {"inspected": True, "matches": list(items)}
        return self.tabs.locate(self.surfaces, [self.row], terms)

    def test_token_selection_carries_only_the_chosen_runtime_and_window(self):
        name = 'Vendor "notes" [11] $example'
        tab, = self.locate(dict(self.item, title=name), terms=(name.casefold(),))
        self.run.return_value = {"selected": True}
        self.tabs.select(self.surfaces, self.row, tab, 100)
        self.assertEqual(2, self.run.call_count)
        for call in self.run.call_args_list:
            self.assertNotIn(name, call.args[0])
            self.assertNotIn(name.casefold(), call.args[0])
            self.assertNotIn(self.row["title"], call.args[0])
            scope = json.loads(call.kwargs["environment"]["GALAXYSSI_TAB_SCOPE"])
            self.assertEqual([{"handle": 31, "process": 73, "title": "Original page"}], scope["windows"])
        self.assertEqual({"title": name, "browser": "msedge", "runtime": self.item["runtime"],
                          "until": 100000}, scope["select"])
        self.assertEqual([], scope["terms"])

    def test_invalid_header_is_not_a_partial_match_or_absence(self):
        for changes in ({"runtime": []}, {"runtime": [False]}, {"runtime": [2**31]}, {"index": -1},
                        {"index": 1}, {"index": False}, {"browser": "other"}, {"title": "Unrelated"},
                        {"title": "Vendor\norders"}, {"title": "Vendor\u202eorders"}, {"title": "Vendor "}):
            with self.subTest(changes=changes), self.assertRaises(TabUnavailable):
                self.locate(dict(self.item, **changes))
        with self.assertRaises(TabUnavailable):
            self.locate(self.item, dict(self.item, title="Vendor copy"))
        self.run.return_value = {"inspected": False, "matches": []}
        with self.assertRaises(TabUnavailable):
            self.tabs.locate(self.surfaces, [self.row], ["vendor"])

    def test_window_change_or_missing_selection_proof_fails_closed(self):
        tab, = self.locate(self.item)
        self.run.return_value = {"selected": 1}
        with self.assertRaises(TabUnavailable):
            self.tabs.select(self.surfaces, self.row, tab, 100)
        self.surfaces.review_handle.return_value = 32
        with self.assertRaises(TabUnavailable):
            self.tabs.select(self.surfaces, self.row, tab, 100)
        self.assertEqual(2, self.run.call_count)

    def test_page_identity_is_opaque_and_uses_the_selected_native_tab(self):
        def identify():
            return self.tabs.page_identity(self.surfaces, self.row, "msedge", "taobao", (3, -7, 42))
        for bad in (None, "https://example.org/", 1, "1" * 63, "x" * 64):
            self.run.return_value = {"page": bad}
            with self.assertRaises(TabUnavailable):
                identify()
        self.run.return_value = {"page": "a" * 64}
        self.assertEqual("a" * 64, identify())
        scope = json.loads(self.run.call_args.kwargs["environment"]["GALAXYSSI_TAB_SCOPE"])
        self.assertNotIn("select", scope)
        self.assertEqual([3, -7, 42], scope["page"]["runtime"])
        self.assertEqual("taobao", scope["page"]["source"])
        self.assertEqual("msedge", scope["page"]["browser"])

    def test_unavailable_ui_does_not_disclose_local_diagnostics(self):
        self.run.side_effect = DesktopPerceptionError("perception_timeout", "Private window", retryable=True)
        with self.assertRaises(TabUnavailable) as failure:
            self.locate()
        self.assertNotIn("Private window", str(failure.exception))

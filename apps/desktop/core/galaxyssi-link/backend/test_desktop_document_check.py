"""Reviewed text comparison: synthetic content only, no user document access."""
import hashlib
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import desktop_document_check as check
import desktop_file_return
import desktop_native_tools as native


class DocumentCheckTests(unittest.TestCase):
    def test_rank_is_only_applied_to_complete_text_matches_and_never_breaks_a_tie(self):
        def select(names, times, rule="highest_version", partial=False):
            items = [dict(root="documents", relative_path=name) for name in names]
            rows = [dict(candidate_id=str(i), modified_at=t) for i, t in enumerate(times)]
            return desktop_file_return.select_match(items, rows, rule, partial)

        names = ["quote-v2.9.pdf", "quote-v2.10.pdf"]
        self.assertEqual(-1, select(names, [7, 6], None))
        self.assertEqual(1, select(names, [7, 6]))
        self.assertEqual(0, select(names, [7, 6], "latest_modified"))
        self.assertEqual(-1, select(names, [7, 7], "latest_modified"))
        self.assertEqual(-1, select(names, [7, 0], "latest_modified"))
        self.assertEqual(-1, select(names, [7, 6], partial=True))
        self.assertEqual(1, select(["报价单 版本1.docx", "报价单 版本2.docx"], [1, 1]))
        for other in ("quote-v02.09.0.pdf", "quote-final.pdf", "other-v3.pdf", "quote-v3.xlsx",
                      "archive/quote-v3.pdf", "quote-2026.pdf", "quote-v3-draft.pdf", "quote-v2.10.9.8.7.pdf"):
            with self.subTest(other=other):
                self.assertEqual(-1, select([names[0], other], [1, 2]))

    def test_explicit_rule_keeps_only_the_winner_redeemable_and_excludes_drafts(self):
        selections = self.registry.file_selections
        for rule, expected in [("highest_version", 1), ("latest_modified", 0)]:
            files = []
            for i, version in enumerate(["2.9", "2.10", "3"]):
                path = self.docs / f"quote-v{version}.txt"
                path.write_text("Q-12 draft" if i == 2 else "Q-12 final", encoding="utf-8")
                t = [1700000010, 1700000000, 1700000020][i]
                os.utime(path, (t, t))
                meta = path.stat()
                selected = selections.offer("owner", "documents", self.docs, path, meta)
                files.append(dict(root="documents", relative_path=path.name, size_bytes=meta.st_size, **selected))
            selections.require_comparison(dict(files=files, truncated=False, unreadable=0))
            self.args.update(files=files, selection=rule)
            result = self.compare(rule)["output"]
            self.assertEqual((2, rule, expected), (result["matched"], result["selection"], result["selected_index"]))
            self.assertEqual("conflict", result["files"][2]["status"])
            if rule == "latest_modified":
                self.assertEqual(1700000010000, result["files"][0]["modified_at"])
            for i in (0, 1):
                fresh = dict(files[i], candidate_id=result["files"][i]["candidate_id"])
                if i == expected:
                    received = selections.prepare("owner", "task", fresh, self.registry.known_roots)
                    self.assertEqual(files[expected]["relative_path"], received.name)
                else:
                    with self.assertRaises(ValueError):
                        selections.prepare("owner", "task", fresh, self.registry.known_roots)

    def test_only_positions_leave_worker_and_only_complete_extractions_match(self):
        with patch.object(check, "_units", return_value=["private Q-120", "客户：ＡＣＭＥ，编号Ｑ-１２"]):
            row = check._match(".pdf", b"", ["Acme", "q-12"], ["草稿"])
        self.assertEqual({"status": "matches_text", "units": 2, "required_hits": [2, 2],
                          "excluded_hits": [0]}, row)
        self.assertEqual(row, check._evidence(json.dumps(dict(row, extra="private")), ["a", "b"], ["c"]))
        with self.assertRaises(ValueError):
            check._evidence(json.dumps(dict(row, excluded_hits=[1])), ["a", "b"], ["c"])
        for sections, status in ((["Q-12", "草稿"], "conflict"), (["Q-12", ""], "partial_text"),
                                 (["Q-120"], "missing_terms"), (["Q-12"] * 65, "partial_text")):
            with self.subTest(status=status), patch.object(check, "_units", return_value=sections):
                self.assertEqual(status, check._match(".pdf", b"", ["Q-12"], ["草稿"])["status"])

    def test_identifier_boundaries_are_stricter_than_ordinary_search_terms(self):
        for text in ("Q-1210", "Q-121-B", "Q-121.3", "Q-121.revA", "X_Q-121", "Q-121.pdf.exe"):
            with self.subTest(text=text):
                self.assertEqual("missing_terms", check._match(".txt", text.encode(), ["Q-121"], [])["status"])
        for text in ("编号 Q-121，合同", "q-121.PDF", "Q-121.", "Ｑ-１２１"):
            with self.subTest(text=text):
                self.assertEqual("matches_text", check._match(".txt", text.encode(), ["Q-121"], [])["status"])
        self.assertEqual("conflict", check._match(".txt", b"Q-121 draft-copy", ["Q-121"], ["draft"])["status"])

    def test_office_table_and_non_extractable_pdf(self):
        from docx import Document
        from pypdf import PdfWriter

        word = Document()
        word.add_table(rows=1, cols=1).cell(0, 0).text = "Contract 42"
        output = io.BytesIO()
        word.save(output)
        result = check.inspect_text(".docx", output.getvalue(), ["Contract 42"], [], lambda: False)
        self.assertEqual("matches_text", result["status"])
        pdf = PdfWriter()
        pdf.add_blank_page(width=200, height=100)
        output = io.BytesIO()
        pdf.write(output)
        result = check.inspect_text(".pdf", output.getvalue(), ["Contract 42"], [], lambda: False)
        self.assertEqual("partial_text", result["status"])
        self.assertEqual("unreadable", check.inspect_text(".pdf", b"broken", ["contract"], [], lambda: False)["status"])

    def test_header_draft_disqualifies_a_numbered_quote_even_with_matching_nested_table(self):
        from docx import Document
        doc = Document()
        doc.add_paragraph("Customer ACME")
        cell = doc.add_table(rows=1, cols=1).cell(0, 0)
        cell.add_table(rows=1, cols=1).cell(0, 0).text = "Q-121"
        doc.sections[0].header.paragraphs[0].text = "草稿"
        doc.sections[0].footer.paragraphs[0].text = "Internal only"
        data = io.BytesIO()
        doc.save(data)
        result = check._match(".docx", data.getvalue(), ["Q-121", "ACME"], ["草稿", "Internal only"])
        self.assertEqual("conflict", result["status"])
        self.assertEqual([1, 1], result["required_hits"])
        self.assertEqual([1, 1], result["excluded_hits"])
        with patch.object(check, "MAX_CHARACTERS", 10), self.assertRaises(ValueError):
            list(check._units(".docx", data.getvalue()))

    def test_slide_table_and_group_keep_the_original_slide_number(self):
        from pptx import Presentation
        from pptx.util import Inches
        deck = Presentation()
        blank = deck.slide_layouts[6]
        bounds = (Inches(1), Inches(1), Inches(3), Inches(1))
        first = deck.slides.add_slide(blank)
        first.shapes.add_textbox(*bounds).text = "Customer ACME"
        second = deck.slides.add_slide(blank)
        second.shapes.add_table(1, 1, *bounds).table.cell(0, 0).text = "Q-121"
        second.shapes.add_group_shape().shapes.add_textbox(*bounds).text = "Draft"
        data = io.BytesIO()
        deck.save(data)
        result = check._match(".pptx", data.getvalue(), ["ACME", "Q-121"], ["Draft"])
        self.assertEqual("conflict", result["status"])
        self.assertEqual([1, 2], result["required_hits"])
        self.assertEqual([2], result["excluded_hits"])

    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.docs = root / "documents"
        self.registry = native.DesktopNativeToolRegistry(state_root=root / "state", workspace_root=root / "work",
                                                         known_roots={"documents": self.docs})
        self.files = []
        self.data = [b"private Q-12 draft", b"private Q-120 final", b"private Q-12 final"]
        for i, contents in enumerate(self.data):
            path = self.docs / f"v{i}" / "quote.txt"
            path.parent.mkdir(parents=True)
            path.write_bytes(contents)
            selected = self.registry.file_selections.offer("owner", "documents", self.docs, path, path.stat())
            self.files.append(dict(root="documents", relative_path=f"v{i}/quote.txt",
                                   size_bytes=len(contents), **selected))
        self.args = dict(files=self.files, required_terms=["Q-12"], excluded_terms=["draft"])

    def compare(self, key="match", scope="owner", policy="foreground_compare_once", active=True, pick=False):
        tool = native.HOST_FILE_COMPARE
        review = dict(decision="approved", policy=policy, tool_id=tool, tool_version=native.TOOL_VERSION,
                      expires_at=9_999_999_999_999, arguments_sha256=native.canonical_input_sha256(self.args))
        if pick:
            review["pick_on_tie"] = True
        return self.registry.invoke(tool, self.args, dict(link_task_scope=scope, task_id="task", invocation_id=key,
            idempotency_key=key, confirmation=review, caller_id="phone", owner_active=lambda: active))

    def test_phone_tie_is_one_use_bound_to_the_owner_and_not_a_generic_transfer(self):
        self.args["required_terms"] = ["private"]
        result = self.compare(pick=True)
        output = result["output"]
        self.assertEqual(2, output["matched"])
        group = output["pick_group"]
        self.assertNotIn(group, str(result["verification"]))
        self.assertNotIn("candidate_id", output["files"][0])
        def send(index, key, scope="owner", token=group, policy="foreground_document_pick_once"):
            args = dict(self.files[index], candidate_id=output["files"][index]["candidate_id"])
            tool = native.HOST_FILE_RETURN
            review = dict(decision="approved", policy=policy, tool_id=tool, tool_version=native.TOOL_VERSION,
                          expires_at=9_999_999_999_999, arguments_sha256=native.canonical_input_sha256(args))
            if token:
                review["picked_group"] = token
            return self.registry.invoke(tool, args, dict(link_task_scope=scope, task_id="task", invocation_id=key,
                idempotency_key=key, confirmation=review, caller_id="phone",
                send_document=lambda doc, _: sent.append(doc.transport_bytes) is None))

        sent = []
        for key, options in (("guessed", dict(policy="foreground_document_once", token=None)),
                             ("wrong", dict(token="f" * 32)), ("owner", dict(scope="other")),
                             ("policy", dict(policy="foreground_document_once"))):
            self.assertNotEqual("succeeded", send(1, key, **options)["status"])
        self.assertFalse(sent)
        self.assertEqual("succeeded", send(2, "chosen")["status"])
        self.assertTrue(send(2, "chosen")["receipt"]["replayed"])
        self.assertNotEqual("succeeded", send(1, "sibling")["status"])
        self.assertEqual([self.data[2]], sent)

    def test_changed_choice_does_not_fall_back_to_a_sibling(self):
        self.args["required_terms"] = ["private"]
        output = self.compare(pick=True)["output"]
        (self.docs / self.files[1]["relative_path"]).write_bytes(b"changed")
        for i in (1, 2):
            item = dict(self.files[i], candidate_id=output["files"][i]["candidate_id"])
            with self.assertRaises(ValueError):
                self.registry.file_selections.prepare("owner", "task", item, self.registry.known_roots,
                                                     picked_group=output["pick_group"])

    def test_legacy_tie_cannot_be_redeemed(self):
        self.args["required_terms"] = ["private"]
        output = self.compare()["output"]
        self.assertNotIn("pick_group", output)
        for i in (1, 2):
            item = dict(self.files[i], candidate_id=output["files"][i]["candidate_id"])
            with self.assertRaises(ValueError):
                self.registry.file_selections.prepare("owner", "task", item, self.registry.known_roots)

    def test_leaders_do_not_relax_version_scope_or_partial_extraction(self):
        items = [dict(root="documents", relative_path=f"Quote-v{v}.pdf") for v in ("1", "2", "2.0")]
        rows = [dict(candidate_id=str(i), modified_at=t) for i, t in enumerate((4, 8, 8))]
        for rule in ("highest_version", "latest_modified"):
            self.assertEqual([1, 2], desktop_file_return.leading_matches(items, rows, rule, False))
            self.assertEqual([], desktop_file_return.leading_matches(items, rows, rule, True))
        items[-1]["relative_path"] = "Other-v2.pdf"
        self.assertEqual([], desktop_file_return.leading_matches(items, rows, "highest_version", False))

    def test_voice_versions_require_every_candidate_but_not_filename_in_document_text(self):
        selections = self.registry.file_selections
        selections.require_comparison(dict(files=self.files, truncated=False, unreadable=0))
        item = self.files[-1]
        with self.assertRaises(ValueError):
            selections.prepare("owner", "task", item, self.registry.known_roots)
        with self.assertRaises(ValueError):
            selections.compare("owner", item, self.registry.known_roots, lambda *_: self.fail(),
                               comparison=dict(self.args, files=[item]))
        checked = self.compare()
        self.assertEqual(1, checked["output"]["matched"])
        final = dict(item, candidate_id=checked["output"]["files"][-1]["candidate_id"])
        self.assertEqual(self.data[-1], selections.prepare("owner", "task", final,
                                                          self.registry.known_roots).transport_bytes)

    def test_voice_incomplete_scope_revokes_handles_but_unique_complete_search_can_return(self):
        selections = self.registry.file_selections
        for i, incomplete in enumerate((dict(unreadable=1), dict(truncated=True), {})):
            row = dict(self.files[i])
            output = dict(files=[row], truncated=False, unreadable=0)
            selections.require_comparison({**output, **incomplete})
            if incomplete:
                self.assertNotIn("candidate_id", row)
                with self.assertRaises(ValueError):
                    selections.prepare("owner", "task", self.files[i], self.registry.known_roots)
            else:
                prepared = selections.prepare("owner", "task", row, self.registry.known_roots)
                self.assertEqual(self.data[i], prepared.transport_bytes)

    def test_duplicates_do_not_reopen_files_or_cross_owners(self):
        self.assertEqual("comparison_review_required",
                         self.compare("denied", policy="galaxyssi_full_access")["error"]["code"])
        self.assertEqual("cancelled", self.compare("revoked", active=False)["status"])
        wrong = self.compare("foreign", scope="other")
        self.assertEqual(0, wrong["output"]["matched"])
        self.assertEqual("skipped", wrong["verification"]["status"])
        checked = self.compare()
        self.assertEqual("passed", checked["verification"]["status"])
        rows = checked["output"]["files"]
        self.assertNotIn("private", str(rows))
        self.assertEqual(["conflict", "missing_terms", "matches_text"], [r["status"] for r in rows])
        self.assertEqual(1, checked["output"]["matched"])
        self.assertTrue(self.compare()["receipt"]["replayed"])
        self.assertEqual(0, self.compare("other")["output"]["matched"])
        original = self.files[-1]
        fresh = dict(original, candidate_id=rows[-1]["candidate_id"])
        selections = self.registry.file_selections
        self.assertNotEqual(fresh, original)
        with self.assertRaises(ValueError):
            selections.prepare("owner", "task", original, self.registry.known_roots)
        received = selections.prepare("owner", "task", fresh, self.registry.known_roots)
        self.assertEqual(self.data[-1], received.transport_bytes)
        self.assertEqual(hashlib.sha256(self.data[-1]).hexdigest(), rows[-1]["sha256"])

    def test_same_size_substitution_despite_unchanged_metadata_is_blocked(self):
        match = self.compare()["output"]["files"][-1]
        selected = dict(self.files[-1], candidate_id=match["candidate_id"])
        path = self.docs / selected["relative_path"]
        identity = desktop_file_return._identity(path.stat())
        path.write_bytes(b"private Q-13 final")
        with patch.object(desktop_file_return, "_identity", return_value=identity), self.assertRaises(ValueError):
            self.registry.file_selections.prepare("owner", "task", selected, self.registry.known_roots)

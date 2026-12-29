"""Match user-reviewed text fragments locally. No filenames or document text in worker output."""
from __future__ import annotations

import io
import json
import os
import re
import subprocess
import sys
import time
import unicodedata
import zipfile
from pathlib import Path


MAX_UNITS = 64
MAX_CHARACTERS = 1_000_000
MEMORY = 512 * 1024 * 1024
SUPPORTED = {".txt", ".md", ".csv", ".pdf", ".docx", ".xlsx", ".pptx"}


def _plain(value):
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def _pattern(value):
    term = _plain(value)
    if not term:
        raise ValueError()
    # A reference is not a prefix. Preserve ordinary word matching for other
    # terms (e.g. "draft" in "draft-copy") while keeping Q-12 distinct from Q-12-B.
    if re.fullmatch(r"[a-z]{1,12}[-_]\d{2,16}(?:\.\d{1,8})*(?:[-_][a-z0-9]{1,12})*", term):
        return re.compile(r"(?<![a-z0-9_.-])" + re.escape(term) +
                          r"(?![a-z0-9_-]|\.(?!(?:pdf|docx|xlsx|pptx|txt|csv|md)(?![a-z0-9_.-]))[a-z0-9])")
    left = r"(?<![a-z0-9])" if term[0].isascii() and term[0].isalnum() else ""
    right = r"(?![a-z0-9])" if term[-1].isascii() and term[-1].isalnum() else ""
    return re.compile(left + re.escape(term) + right)


def _word_text(part, depth=0):
    if depth > 12:
        raise ValueError()
    for paragraph in part.paragraphs:
        yield paragraph.text
    for table in part.tables:
        for row in table.rows:
            for cell in row.cells:
                yield from _word_text(cell, depth + 1)


def _word_sections(document):
    yield from _word_text(document)
    for section in document.sections:
        # Skip inherited parts rather than creating empty definitions in the document.
        for part in (section.header, section.footer, section.first_page_header, section.first_page_footer,
                     section.even_page_header, section.even_page_footer):
            if not part.is_linked_to_previous:
                yield from _word_text(part)


def _slide_text(shapes, depth=0):
    if depth > 12:
        raise ValueError()
    for shape in shapes:
        if shape.has_text_frame:
            yield shape.text
        elif shape.has_table:
            for row in shape.table.rows:
                for cell in row.cells:
                    yield cell.text
        elif hasattr(shape, "shapes"):
            yield from _slide_text(shape.shapes, depth + 1)


def _bounded_text(blocks):
    # Force an incomplete result instead of accepting a prefix when a document exceeds the budget.
    total = 0
    parts = []
    for block in blocks:
        if not block:
            continue
        total += len(block) + bool(parts)
        if total > MAX_CHARACTERS:
            raise ValueError()
        parts.append(block)
    return "\n".join(parts)


def _units(ext, data):
    if ext in (".txt", ".md", ".csv"):
        text = data.decode("utf-8-sig")
        if "\0" in text:
            raise ValueError()
        yield text
        return
    if ext == ".pdf":
        from pypdf import PdfReader, __version__
        if not (7, 4) <= tuple(map(int, __version__.split(".")[:2])) < (8, 0):
            raise ValueError()
        reader = PdfReader(io.BytesIO(data), strict=True)
        if reader.is_encrypted:
            raise ValueError()
        for page in reader.pages:
            yield page.extract_text()
        return

    # Restrict compressed Office packages before handing them to their readers.
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        info = archive.infolist()
        if len(info) > 2048 or sum(part.file_size for part in info) > 32 * 1024 * 1024:
            raise ValueError()
    if ext == ".docx":
        from docx import Document
        document = Document(io.BytesIO(data))
        yield _bounded_text(_word_sections(document))
    elif ext == ".xlsx":
        from openpyxl import load_workbook
        workbook = load_workbook(io.BytesIO(data), read_only=True, data_only=True, keep_links=False)
        try:
            for sheet in workbook.worksheets:
                if sheet.sheet_state != "visible" or (sheet.max_row or 0) * (sheet.max_column or 0) > 100_000:
                    yield ""
                    continue
                yield _bounded_text(" ".join(str(v) for v in row if v is not None)
                                    for row in sheet.iter_rows(values_only=True))
        finally:
            workbook.close()
    elif ext == ".pptx":
        from pptx import Presentation
        for slide in Presentation(io.BytesIO(data)).slides:
            yield _bounded_text(_slide_text(slide.shapes))
    else:
        raise ValueError()


def _match(ext, data, required, excluded):
    terms = [_pattern(t) for t in required + excluded]
    hits = [0] * len(terms)
    count = total = 0
    partial = False
    for section in _units(ext, data):
        if count == MAX_UNITS or total + len(section) > MAX_CHARACTERS:
            partial = True
            break
        count += 1
        total += len(section)
        text = _plain(section)
        if not text:
            partial = True
        for i, term in enumerate(terms):
            if not hits[i] and term.search(text):
                hits[i] = count
    status = ("conflict" if any(hits[len(required):]) else
              "partial_text" if partial or not count else
              "matches_text" if all(hits[:len(required)]) else "missing_terms")
    return {"status": status, "units": count, "required_hits": hits[:len(required)],
            "excluded_hits": hits[len(required):]}


def _evidence(output, required, excluded):
    """Only integer positions from the parser may cross the process boundary."""
    row = json.loads(output)
    if not isinstance(row, dict):
        raise ValueError()
    if row.get("status") == "unreadable":
        return {"status": "unreadable"}
    count = row.get("units")
    if type(count) is not int or not 0 <= count <= MAX_UNITS:
        raise ValueError()
    hits, conflicts = row.get("required_hits"), row.get("excluded_hits")
    for values, terms in ((hits, required), (conflicts, excluded)):
        if (not isinstance(values, list) or len(values) != len(terms) or
                any(type(pos) is not int or not 0 <= pos <= count for pos in values)):
            raise ValueError()
    status = row.get("status")
    if status not in ("matches_text", "conflict", "missing_terms", "partial_text"):
        raise ValueError()
    if ((status == "conflict") != any(conflicts) or
            (status == "matches_text" and not all(hits)) or
            (status == "missing_terms" and (not count or all(hits)))):
        raise ValueError()
    return {"status": status, "units": count, "required_hits": hits, "excluded_hits": conflicts}


def inspect_text(ext, data, required, excluded, stopped):
    return _parse(ext, data, required, excluded, stopped, extract=False)


def private_document_text(ext, data, stopped):
    """Separate read-only path for documents explicitly sent to the meeting assistant."""
    result = _parse(ext, data, [], [], stopped, extract=True)
    if not isinstance(result, str) or not result.strip():
        raise ValueError("No complete text available for this document")
    return result


def _parse(ext, data, required, excluded, stopped, *, extract):
    if ext not in SUPPORTED:
        return {"status": "unsupported"}
    job = None
    child = None
    collected = False
    try:
        if os.name == "nt":
            from windows_process_job import WindowsProcessJob
            job = WindowsProcessJob(memory_limit=MEMORY)
        # The text reader does not need the Desktop agent's credentials or service settings.
        env = {key: os.environ[key] for key in ("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR", "LANG")
               if key in os.environ}
        command = [sys.executable, "-I", "-B", str(Path(__file__).resolve())]
        if extract:
            command.append("--private-document")
        child = subprocess.Popen(command, env=env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if job:
            job.assign(child)
        packet = json.dumps([ext, required, excluded]).encode() + b"\n" + data
        deadline = time.monotonic() + 8
        while not stopped() and time.monotonic() < deadline:
            try:
                output, _ = child.communicate(packet, timeout=0.25)
                collected = True
                if extract:
                    if child.returncode or len(output) > 1024 * 1024:
                        raise ValueError("Document could not be extracted")
                    return json.loads(output)
                if child.returncode or len(output) > 1024:
                    return {"status": "unreadable"}
                return _evidence(output, required, excluded)
            except subprocess.TimeoutExpired:
                packet = None
        return {"status": "interrupted"}
    finally:
        if job is not None:
            job.close()
        if child is not None and not collected:
            if child.poll() is None:
                child.kill()
            child.communicate()


if __name__ == "__main__":
    if sys.platform.startswith("linux"):
        import resource
        resource.setrlimit(resource.RLIMIT_AS, (MEMORY, MEMORY))
    try:
        extension, positive, negative = json.loads(sys.stdin.buffer.readline(16384))
        blob = sys.stdin.buffer.read(16 * 1024 * 1024 + 1)
        if sys.argv[1:] == ["--private-document"]:
            if extension not in SUPPORTED or len(blob) > 16 * 1024 * 1024:
                raise ValueError()
            parts = []
            for block in _units(extension, blob):
                if len(parts) >= MAX_UNITS or not block or not block.strip():
                    raise ValueError()
                parts.append(block)
            print(json.dumps(_bounded_text(parts)))
        else:
            print(json.dumps(_match(extension, blob, positive, negative)))
    except Exception:
        print('{"status":"unreadable"}')

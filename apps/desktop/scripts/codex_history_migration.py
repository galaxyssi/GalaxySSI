"""Explicit offline import of matched GalaxySSI rollouts. Native SQLite is read-only.

Use the installed Codex version to initialize the destination before importing.
Never run this utility as part of Desktop startup.
"""
from collections import Counter
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess


STATE = "state_5.sqlite"
HISTORY = "thread_history_1.sqlite"
TABLES = (("main", "threads", "id"), ("main", "thread_dynamic_tools", "thread_id"),
          ("main", "thread_read_receipts", "thread_id"), ("hist", "thread_turns", "thread_id"),
          ("hist", "thread_items", "thread_id"), ("hist", "thread_realtime_items", "thread_id"),
          ("hist", "thread_history_projection_state", "thread_id"))


def validate(condition, message):
    if not condition:
        raise RuntimeError(message)


def connect(source, destination=None):
    # Never create a database or issue a write in the user's native profile.
    validate(all((source / filename).is_file() for filename in (STATE, HISTORY)), "Missing source store")
    db = sqlite3.connect(":memory:", uri=True, timeout=30)
    for alias, filename in (("old", STATE), ("oldhist", HISTORY)):
        db.execute(f"ATTACH DATABASE ? AS {alias}", ((source / filename).as_uri() + "?mode=ro",))
    if destination is None:
        return db
    validate(source.resolve() != destination.resolve(), "Overlapping profiles")
    db.close()
    db = sqlite3.connect((destination / STATE).as_uri() + "?mode=rw", uri=True, timeout=30)
    for alias, root, filename, mode in (("hist", destination, HISTORY, "rw"), ("old", source, STATE, "ro"),
                                       ("oldhist", source, HISTORY, "ro")):
        path = root / filename
        validate(path.resolve() == path and path.stat().st_nlink == 1, "Unsafe store path")
        db.execute(f"ATTACH DATABASE ? AS {alias}", (path.as_uri() + "?mode=" + mode,))
    for schema, table, _ in TABLES:
        old = "old" if schema == "main" else "oldhist"
        info = db.execute(f"PRAGMA {schema}.table_info({table})").fetchall()
        validate(info and info == db.execute(f"PRAGMA {old}.table_info({table})").fetchall(),
                 "Incompatible Codex schema")
    return db


def source_files(db, source, bindings):
    result = {}
    exclusions = Counter()
    db.execute("CREATE TEMP TABLE IF NOT EXISTS selected(id TEXT PRIMARY KEY)")
    db.execute("DELETE FROM selected")
    db.executemany("INSERT INTO selected VALUES (?)", [(key,) for key in set(bindings.values())
                   if isinstance(key, str) and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", key)])
    db.commit()
    for key, path, cwd, archived, linked, busy in db.execute("""
        SELECT id,rollout_path,cwd,archived,
            (is_pinned OR project_id IS NOT NULL OR attached_thread_parent_id IS NOT NULL
             OR thread_section_id IS NOT NULL OR id IN (SELECT parent_thread_id FROM old.thread_spawn_edges)
             OR id IN (SELECT child_thread_id FROM old.thread_spawn_edges)
             OR id IN (SELECT thread_id FROM old.thread_attachments)),
            EXISTS(SELECT 1 FROM oldhist.thread_turns t WHERE t.thread_id=threads.id AND status='inProgress')
        FROM old.threads WHERE id IN selected"""):
        filename = Path(path.removeprefix("\\\\?\\"))
        root = source / ("archived_sessions" if archived else "sessions")
        if not filename.is_relative_to(root) or not filename.name.endswith(key + ".jsonl"):
            exclusions["path"] += 1
            continue
        if not filename.exists():
            filename = Path(str(filename) + ".zst")
        if not filename.is_file() or filename.resolve() != filename or filename.stat().st_nlink != 1:
            exclusions["missing"] += 1
            continue
        if "galaxyssi" not in cwd.lower() or "tasks" not in cwd.lower():
            exclusions["other_workspaces"] += 1
            continue
        result[key] = (filename, bool(linked), bool(busy), cwd)
    return result, exclusions


def classify(files, node):
    # Use the bundled Node zstd decoder. Only metadata checks and digests cross stdout.
    script = r"""
    const fs = require('node:fs'), z = require('node:zlib'), crypto = require('node:crypto');
    const result = {};
    const normalized = p => require('node:path').resolve(p.replace(/^\\\\\?\\/, '')).toLowerCase();
    for (const [id, filename, cwd] of JSON.parse(fs.readFileSync(0,'utf8'))) {
      try {
        const raw = fs.readFileSync(filename);
        const bytes = filename.endsWith('.zst') ? z.zstdDecompressSync(raw, {maxOutputLength: 268435456}) : raw;
        const first = JSON.parse(bytes.subarray(0,bytes.indexOf(10)).toString());
        const m = first.payload;
        const tools = new Set((m.dynamic_tools || m.dynamicTools || []).map(t=>t.name));
        if (first.type !== 'session_meta' || m.id !== id ||
            !/galaxyssi/i.test(normalized(m.cwd)) || !/tasks/i.test(normalized(m.cwd)) ||
            !tools.has('galaxyssi_parallel_web_search') || !tools.has('galaxyssi_fetch_public_pages')) continue;
        result[id] = crypto.createHash('sha256').update(raw).digest('hex');
      } catch {}
    }
    process.stdout.write(JSON.stringify(result));
    """
    data = [(key, str(row[0]), row[3]) for key, row in files.items()]
    return json.loads(subprocess.run([node, "-e", script], input=json.dumps(data).encode(),
                                     stdout=subprocess.PIPE, check=True).stdout)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def import_row(db, key, source, destination, filename, sha):
    dest = destination / filename.relative_to(source)
    validate(dest.resolve() == dest and dest.is_relative_to(destination), "Unsafe destination")
    dest.parent.mkdir(parents=True, exist_ok=True)
    if not dest.exists():
        with filename.open("rb") as src, dest.open("xb") as out:
            shutil.copyfileobj(src, out)
            out.flush()
            os.fsync(out.fileno())
    validate(dest.stat().st_nlink == 1 and digest(dest) == sha == digest(filename), "Rollout changed")
    rollout = str(dest.with_suffix("") if dest.suffix == ".zst" else dest)
    existing = db.execute("SELECT rollout_path FROM main.threads WHERE id=?", (key,)).fetchone()
    validate(not existing or Path(existing[0].removeprefix("\\\\?\\")) == Path(rollout), "ID conflict")
    for schema, table, field in TABLES:
        old = "old" if schema == "main" else "oldhist"
        if not existing:
            db.execute(f"INSERT INTO {schema}.{table} SELECT * FROM {old}.{table} WHERE {field}=? ORDER BY rowid",
                       (key,))
            if table == "threads":
                db.execute("UPDATE main.threads SET rollout_path=? WHERE id=?", (rollout, key))
        sql = f"SELECT * FROM {{}}.{table} WHERE {field}=? ORDER BY rowid"
        rows = db.execute(sql.format(old), (key,)).fetchall()
        if table == "threads":
            validate(len(rows) == 1 and rows[0][0] == key, "Missing thread")
            rows = [(key, rollout, *rows[0][2:])]
        if table == "thread_history_projection_state":
            validate(len(rows) == 1, "Missing message projection")
        checked = db.execute(sql.format(schema), (key,)).fetchall()
        if rows != checked:
            mismatch = [(i, sum(a != b for a, b in zip(col1, col2))) for i, (col1, col2)
                        in enumerate(zip(zip(*rows), zip(*checked))) if col1 != col2]
            raise RuntimeError(f"Incomplete import: {table}, sizes {len(rows)}/{len(checked)}, columns {mismatch}")


def inventory(source, mapping, node):
    with closing(connect(source)) as db:
        files, skipped = source_files(db, source, json.loads(mapping.read_text(encoding="utf-8")))
    hashes = classify(files, node)
    print("Matched:", len(files), "independent tool+ID checks:", len(hashes), "excluded:", dict(skipped),
          "related:", sum(row[1] for row in files.values()), "open marker:", sum(row[2] for row in files.values()),
          flush=True)
    return files, hashes


def verified_removals(source, target, backup, mapping, node, writer):
    """Select only backed up, byte-identical, still-idle imports. Never use title matching."""
    bindings = json.loads((backup / mapping.name).read_text())
    validate(bindings == json.loads(mapping.read_text()), "Bindings changed")
    with closing(connect(source)) as db:
        files, excluded = source_files(db, source, bindings)
        hashes = classify(files, node)
        for name, folder in (("saved", backup), ("private", target)):
            for suffix, filename in (("", STATE), ("hist", HISTORY)):
                db.execute(f"ATTACH DATABASE ? AS {name}{suffix}", ((folder / filename).as_uri() + "?mode=ro",))
        # Pin one read snapshot per store for the duration of the comparison.
        # Release before any native API request; writers are checked again at dispatch.
        db.execute("BEGIN")
        # Child tasks are eligible only when both copies preserve the same parent edge.
        children = {}
        for parent, child, status, path, origin, cwd in db.execute("""
                SELECT parent_thread_id,child_thread_id,status,rollout_path,source,cwd
                FROM old.thread_spawn_edges JOIN old.threads ON id=child_thread_id
                WHERE parent_thread_id IN selected AND NOT is_pinned AND project_id IS NULL
                AND thread_section_id IS NULL AND attached_thread_parent_id IS NULL"""):
            if (parent not in hashes or child in files or parent not in origin or "subagent" not in origin.lower()
                    or "galaxyssi" not in cwd.lower() or "tasks" not in cwd.lower()):
                continue
            if not all(db.execute(f"SELECT 1 FROM {s}.thread_spawn_edges WHERE parent_thread_id=? "
                                 "AND child_thread_id=? AND status=?", (parent, child, status)).fetchone()
                       for s in ("saved", "private")):
                continue
            file = Path(path.removeprefix("\\\\?\\"))
            if not file.is_relative_to(source / "sessions") or not file.name.endswith(child + ".jsonl"):
                continue
            if not file.exists():
                file = Path(str(file) + ".zst")
            children[child] = parent
            files[child] = (file, False, False, cwd)
        related = {}
        for parent, child in db.execute("SELECT parent_thread_id,child_thread_id FROM old.thread_spawn_edges"):
            related.setdefault(parent, set()).add(child)
        blocked = set()
        verified = {}
        for index, (key, (path, linked, _, _)) in enumerate(files.items(), 1):
            if index % 1000 == 0:
                print("Compared:", index, flush=True)
            if writer(source, key):
                blocked.add(key)
                excluded["writer"] += 1
                continue
            if key not in hashes and key not in children:
                excluded["owner"] += 1
                continue
            if linked and (not related.get(key) or not related[key].issubset(children)):
                excluded["other_dependencies"] += 1
                continue
            copies = [root / path.relative_to(source) for root in (source, backup, target)]
            if not all(p.resolve() == p and p.is_file() and p.stat().st_nlink == 1 for p in copies):
                excluded["unsafe_path"] += 1
                continue
            signature = digest(path)
            if hashes.get(key, signature) != signature or any(digest(p) != signature for p in copies[1:]):
                excluded["changed_file"] += 1
                continue
            for schema, table, field in TABLES:
                suffix = "hist" if schema == "hist" else ""
                rows = []
                for store in ("old", "saved", "private"):
                    rows.append(db.execute(f"SELECT * FROM {store}{suffix}.{table} WHERE {field}=? ORDER BY rowid",
                                           (key,)).fetchall())
                if table == "threads":
                    validate(all(len(group) == 1 for group in rows), "Missing import")
                    rows[0] = [(key, rows[1][0][1], *rows[0][0][2:])]
                if rows[0] != rows[1] or rows[1] != rows[2]:
                    excluded["changed_history"] += 1
                    break
            else:
                verified[key] = (path, signature)
        for child, parent in children.items():
            if parent not in verified or not related[parent].issubset(verified):
                verified.pop(parent, None)
                for other in related[parent]:
                    verified.pop(other, None)
        print("Validated for removal:", len(verified), "exclusions:", dict(excluded), flush=True)
        return verified, blocked, children


def remove_verified(server, source, verified, children, writer):
    """Explicit, per-ID official API calls only. Never retry an uncertain removal."""
    removed = set()
    failed = Counter()
    parents = set(children.values())
    with closing(connect(source)) as db:
        for key in sorted(verified, key=lambda k: (k in parents, k)):
            path, signature = verified[key]
            if (writer(source, key) or (key in children and writer(source, children[key]))
                    or not path.is_file() or path.resolve() != path or digest(path) != signature):
                failed["changed"] += 1
                continue
            if not db.execute("SELECT 1 FROM old.threads WHERE id=? AND NOT is_pinned AND project_id IS NULL "
                              "AND thread_section_id IS NULL AND attached_thread_parent_id IS NULL", (key,)).fetchone():
                failed["protected"] += 1
                continue
            if any(child not in removed for child, parent in children.items() if parent == key):
                failed["dependency"] += 1
                continue
            try:
                server._request("thread/delete", {"threadId": key}, 20)
            except RuntimeError:
                failed["refused"] += 1
                if failed["refused"] >= 3:
                    break
                continue
            validate(not db.execute("SELECT 1 FROM old.threads WHERE id=?", (key,)).fetchone(),
                     "Removal not confirmed")
            removed.add(key)
            if len(removed) % 500 == 0:
                print("Confirmed:", len(removed), flush=True)
    print("Removed from native store:", len(removed), "skipped:", dict(failed), flush=True)
    return removed

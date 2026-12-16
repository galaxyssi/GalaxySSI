"""Project only answer text from the mobile planner's cumulative JSON, never a plan."""
import json
import re
from urllib.parse import urlsplit

from research_checkpoint import CONTRACT


_PREFIX = re.compile(r'\s*\{\s*"disposition"\s*:\s*"respond"\s*,\s*"final_response"\s*:\s*')
_STRING = re.compile(r'"((?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[\da-fA-F]{4}))*)')


def supervised_answer_preview(raw):
    if not isinstance(raw, str) or len(raw) > 64_000:
        return ""
    value = raw.strip()
    if value.startswith("```json"):
        value = value[7:].strip().removesuffix("```").rstrip()
    prefix = _PREFIX.match(value)
    if not prefix:
        return ""
    part = _STRING.match(value, prefix.end())
    if not part:
        return ""
    tail = value[part.end():]
    if tail.startswith('"'):
        if tail[1:].lstrip()[:1] not in {"", ",", "}"}:
            return ""
    elif tail and not re.fullmatch(r'\\(?:u[\da-fA-F]{0,3})?', tail):
        return ""
    try:
        answer = json.loads('"' + part[1] + '"')
    except ValueError:
        return ""
    # A high surrogate may precede its low surrogate in the next delta.
    if answer and 0xD800 <= ord(answer[-1]) <= 0xDBFF:
        answer = answer[:-1]
    if any(0xD800 <= ord(char) <= 0xDFFF for char in answer):
        return ""
    return answer if tail.startswith('"') or len(answer.strip()) >= 24 else ""


def research_answer_preview(task, language, *, replacing_preview=False):
    """Project public, source-backed milestones, never planner JSON or raw page excerpts."""
    if task.get("status") != "running" or task.get("agent_id") != "codex" or task.get("partial_result"):
        return ""
    findings = {}
    for event in task.get("events") or ():
        if not isinstance(event, dict) or event.get("kind") != "research_checkpoint":
            continue
        meta = event.get("metadata") or {}
        if not isinstance(meta, dict) or any(not task.get(k) or meta.get(k) != task[k] for k in (
                "task_id", "client_route_id", "execution_generation", "turn_id")):
            continue
        packet = meta.get("research_checkpoint")
        if not isinstance(packet, dict) or packet.get("contract") != CONTRACT:
            continue
        entries = packet.get("entries")
        if not isinstance(entries, list) or len(entries) > 24:
            continue
        for row in entries:
            if not isinstance(row, dict) or row.get("kind") != "finding":
                continue
            key, revision = row.get("id"), row.get("revision")
            if isinstance(key, str) and key and type(revision) is int and revision > findings.get(key, {}).get("revision", 0):
                findings[key] = row

    lines = []
    for row in findings.values():
        if row.get("status") != "resolved" or row.get("provenance") not in (
                "quote_observed_not_semantically_verified", "source_observed_claim_unverified"):
            continue
        text, quote, url = (row.get(k) for k in ("text", "quote", "url"))
        if not all(isinstance(v, str) and v.strip() for v in (text, quote, url)):
            continue
        # Only plain model-written summaries; show a host, not a model-supplied link.
        if (len(text) > 240 or text.strip() == quote.strip() or len(quote.strip()) < 8
                or re.search(r"[\x00-\x1f{}\[\]<>\\\x60\u202a-\u202e\u2066-\u2069]|://", text)):
            continue
        try:
            parsed = urlsplit(url)
            host = parsed.hostname or ""
            if (parsed.scheme != "https" or parsed.username is not None or parsed.password is not None
                    or not re.fullmatch(r"[a-z0-9.-]{1,253}", host) or "." not in host):
                continue
        except ValueError:
            continue
        line = f"- {text.strip()} ({host})"
        if line not in lines:
            lines.append(line)
    if not lines and not replacing_preview:
        return ""
    tag = (language or "").lower()
    if tag in ("", "auto") and any(re.search(r"[\u4e00-\u9fff]", str(row.get("text"))) for row in findings.values()):
        tag = "zh"
    if not lines:
        if tag.startswith(("zh-hant", "zh-tw", "zh-hk")):
            return "\u6b63\u5728\u6838\u5c0d\u4f86\u6e90..."
        return "\u6b63\u5728\u6838\u5bf9\u6765\u6e90..." if tag.startswith("zh") else "Checking sources..."
    heading = "Preliminary results · Checking sources"
    if tag.startswith("zh"):
        heading = ("\u521d\u6b65\u7d50\u679c \u00b7 \u6b63\u5728\u6838\u5c0d" if tag.startswith(("zh-hant", "zh-tw", "zh-hk"))
                   else "\u521d\u6b65\u7ed3\u679c \u00b7 \u6b63\u5728\u6838\u5bf9")
    return heading + "\n\n" + "\n".join(lines[-5:])

"""Read-only, display-safe Codex quota windows. Never forward raw account RPCs."""
from __future__ import annotations

from datetime import datetime
import re
import time
import unicodedata


LIMITS_TOOL = {
    "type": "function", "name": "galaxyssi_codex_limits",
    "description": "Read the current signed-in Codex subscription usage, remaining percentages and reset times.",
    "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
}
LIMITS_PROMPT = (
    " For an explicit spoken request for Codex usage, allowance, remaining quota or reset time, "
    "use galaxyssi_codex_limits with no arguments (delegate this lookup to the backing agent for live voice). "
    "Never submit this as a task, send a chat message, search the web or infer a balance. "
    "Report the returned periods, used and remaining percentages and reset times in the caller's language. "
    "Use only the latest result. Do not invent missing periods or equate this with API credits or call tokens."
)
CALL_USAGE_PROMPT = (
    " For this voice call's duration or token usage only, use galaxyssi_desktop_task operation voice_usage "
    "with no other fields. The phone presents that separate result."
)


def quota_question(text):
    """Only intercept standalone account questions, never a document or an instruction about quotas."""
    if not isinstance(text, str) or not 0 < len(text) <= 160:
        return False
    query = unicodedata.normalize("NFKC", text).strip().casefold().rstrip("?!.,\u3002 ")
    if query in ("/usage", "/limits", "/quota"):
        return True
    if "\n" in query or "\r" in query:
        return False
    query = " ".join(query.split())
    zh = query.replace(" ", "")
    if ("codex" in zh or "\u989d\u5ea6" in zh or "\u914d\u989d" in zh) and re.fullmatch(
        r"(?:\u8bf7)?(?:\u5e2e\u6211|\u7ed9\u6211|\u4f60)?(?:\u67e5\u8be2|\u67e5|\u770b\u770b|\u67e5\u770b|\u663e\u793a|\u544a\u8bc9\u6211|\u770b)?(?:\u4e00\u4e0b|\u4e0b)?"
        r"(?:\u6211|\u6211\u7684)?(?:\u73b0\u5728|\u76ee\u524d|\u5f53\u524d|\u4eca\u5929|\u672c\u5468|\u8fd9\u5468|\u8fd8)?(?:\u7684)?(?:codex)?(?:\u7684)?"
        r"(?:\u76ee\u524d|\u73b0\u5728|\u5f53\u524d|\u672c\u5468|\u4eca\u5929|\u8fd9\u5468)?(?:\u7684)?(?:\u8ba2\u9605|\u8d26\u53f7|\u8d26\u6237)?(?:\u7684)?"
        r"(?:(?:\u8fd8)?(?:\u5269|\u5269\u4f59|\u5269\u4e0b|\u6709|\u7528\u4e86|\u7528\u6389\u4e86)\u591a\u5c11(?:\u4f7f\u7528\u989d\u5ea6|\u53ef\u7528\u989d\u5ea6|\u989d\u5ea6|\u914d\u989d)?|"
        r"(?:\u4f7f\u7528\u989d\u5ea6|\u5269\u4f59\u989d\u5ea6|\u53ef\u7528\u989d\u5ea6|\u4f7f\u7528\u91cf|\u7528\u91cf|\u9650\u989d|\u989d\u5ea6|\u914d\u989d|\u4f7f\u7528\u60c5\u51b5|\u989d\u5ea6\u4f7f\u7528\u60c5\u51b5|\u989d\u5ea6\u4f59\u989d|\u5269\u4f59\u7528\u91cf)"
        r"(?:\u73b0\u5728|\u76ee\u524d|\u4eca\u5929|\u672c\u5468)?(?:\u662f|\u6709|\u8fd8|\u8fd8\u6709|\u5df2\u7ecf)?"
        r"(?:\u67e5\u8be2|\u591a\u5c11|\u5269\u591a\u5c11|\u5269\u4e0b\u591a\u5c11|\u7528\u6389\u591a\u5c11|\u7528\u4e86\u591a\u5c11|\u5269\u4f59\u591a\u5c11|\u7528\u4e86\u767e\u5206\u4e4b\u591a\u5c11|\u4ec0\u4e48\u65f6\u5019\u91cd\u7f6e|\u4f55\u65f6\u91cd\u7f6e|\u591a\u4e45\u91cd\u7f6e|\u591f\u7528\u5417|\u600e\u4e48\u6837|\u5982\u4f55)?)"
        r"(?:\u4e86|\u5462|\u554a|\u5417)?", zh
    ):
        return True
    return ("codex" in query or "quota" in query) and bool(re.fullmatch(
        r"(?:(?:please )?(?:check|show|tell me|what(?:'s| is| are)|how much(?: of)?|when (?:do|does)) (?:me )?)?"
        r"(?:my |the )?(?:current )?(?:codex )?(?:subscription )?"
        r"(?:usage|quota|allowance|limits?|rate limits?|remaining quota|remaining usage)"
        r"(?: left| reset| remaining| do i have left| have i used| is left| is remaining)?", query))


def _positive(value, maximum):
    return value if type(value) is int and 0 < value <= maximum else None


def quota_windows(response):
    if not isinstance(response, dict):
        return []
    groups = response.get("rateLimitsByLimitId")
    buckets = dict(groups) if isinstance(groups, dict) else {}
    legacy = response.get("rateLimits")
    if isinstance(legacy, dict):
        key = legacy.get("limitId") or "codex"
        if isinstance(key, str) and not isinstance(buckets.get(key), dict):
            buckets[key] = legacy

    rows = []
    for key, bucket in buckets.items():
        if not isinstance(key, str) or not re.fullmatch(r"[a-zA-Z0-9._:-]{1,64}", key):
            continue
        if not isinstance(bucket, dict):
            continue
        for slot in ("primary", "secondary"):
            window = bucket.get(slot)
            if not isinstance(window, dict):
                continue
            used = window.get("usedPercent")
            if type(used) not in (int, float) or not 0 <= used <= 100:
                continue
            rows.append({
                "bucket": key, "slot": slot,
                "minutes": _positive(window.get("windowDurationMins"), 5256000),
                "used": used, "remaining": round(100 - used, 6),
                "reset": _positive(window.get("resetsAt"), 253402300799),
            })
    return rows


def quota_snapshot(server):
    try:
        if server is None or not server.is_ready():
            return {"state": "offline"}
        rows = quota_windows(server.read_rate_limits())
    except TimeoutError:
        return {"state": "timeout"}
    except Exception:
        # Errors can contain sensitive provider details.
        return {"state": "unavailable"}
    if not rows:
        return {"state": "empty"}
    return {"state": "ok", "observed": int(time.time()), "windows": rows}


def read_snapshot(reader):
    """Warm the selected profile on demand without creating or resuming a conversation."""
    try:
        with reader.open() as server:
            return quota_snapshot(server)
    except TimeoutError:
        return {"state": "timeout"}
    except Exception:
        return {"state": "unavailable"}


def desktop_snapshot():
    from mqtt_bridge import codex_app_server
    snapshot = quota_snapshot(codex_app_server)
    if snapshot["state"] != "offline":
        return snapshot
    from remote_codex import remote
    return read_snapshot(remote.private_reader)


def format_quota(snapshot, *, zh=False):
    """Use explicit local times; never describe an expired value as current."""
    def stamp(value):
        try:
            return datetime.fromtimestamp(value).astimezone().strftime("%Y-%m-%d %H:%M %z")
        except (ValueError, OverflowError, OSError, TypeError):
            return "\u672a\u77e5" if zh else "unknown"

    state = snapshot.get("state")
    if state != "ok":
        if state == "busy":
            return "\u521a\u521a\u5df2\u8bf7\u6c42 Codex \u989d\u5ea6\uff0c\u8bf7\u7a0d\u540e\u518d\u67e5\u3002" if zh else "Codex usage was just requested. Try again shortly."
        if state == "denied":
            return "\u5f53\u524d\u8bbe\u5907\u672a\u83b7\u51c6\u67e5\u8be2 Codex \u989d\u5ea6\u3002" if zh else "This device is not authorized to read Codex usage."
        if state == "timeout":
            return "Codex \u989d\u5ea6\u67e5\u8be2\u8d85\u65f6\u3002" if zh else "Codex usage lookup timed out."
        if state == "empty":
            return "\u5f53\u524d Codex \u8d26\u53f7\u672a\u8fd4\u56de\u989d\u5ea6\u5468\u671f\u3002" if zh else "Codex returned no quota windows for this account."
        return "\u6682\u65f6\u65e0\u6cd5\u8bfb\u53d6 Codex \u989d\u5ea6\uff0c\u8bf7\u68c0\u67e5\u7535\u8111\u7aef\u767b\u5f55\u72b6\u6001\u3002" if zh else "Codex quota unavailable. Check the desktop sign-in."
    lines = []
    for row in snapshot["windows"]:
        period = row["slot"]
        minutes = row["minutes"]
        if minutes:
            for scale, label in ((1440, "\u5929" if zh else "d"), (60, "\u5c0f\u65f6" if zh else "h"), (1, "\u5206\u949f" if zh else "min")):
                if minutes % scale == 0:
                    period = f"{minutes // scale} {label}"
                    break
        heading = f"{row['bucket']} ({period})"
        if row["reset"] and row["reset"] <= time.time():
            lines.append(heading + ("\uff1a\u5468\u671f\u5df2\u8fc7\uff0c\u7b49\u5f85\u66f4\u65b0\u3002" if zh else ": expired, awaiting refresh."))
            continue
        used, left, reset = row["used"], row["remaining"], stamp(row["reset"])
        lines.append(f"{heading}\uff1a\u5df2\u7528 {used}%\uff0c\u5269\u4f59 {left}%\uff0c\u91cd\u7f6e\u65f6\u95f4 {reset}" if zh else
                     f"{heading}: {used}% used, {left}% remaining, reset {reset}")
    lines.append(("\u67e5\u8be2\u65f6\u95f4 " if zh else "Checked ") + stamp(snapshot["observed"]))
    return "\n".join(lines)

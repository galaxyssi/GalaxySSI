"""Read-only, display-safe Codex quota windows. Never forward raw account RPCs."""
from __future__ import annotations

import re
import time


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

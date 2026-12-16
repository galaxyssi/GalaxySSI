package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Never clip a candidate ID or present part of a file list as an exhaustive search. */
internal object DesktopFileObservation {
    fun search(raw: String, limit: Int): String {
        val unavailable = """{"truncated":true,"files":[]}""".take(limit)
        val source = runCatching { JSONObject(raw) }.getOrNull() ?: return unavailable
        val rows = source.optJSONArray("files") ?: return unavailable
        val count = source.optInt("count", -1)
        if (count !in rows.length()..50) return unavailable
        val kept = JSONArray()
        val result = JSONObject().put("root", source.optString("root"))
            .put("count", count).put("truncated", true).put("omitted", count)
            .put("files", kept)
        for (field in listOf("filters", "max_depth", "depth_limited", "unreadable", "mail_source")) {
            if (source.has(field)) result.put(field, source.opt(field))
        }
        // Reserve space for false (one character longer than true).
        var remaining = limit - result.toString().length - 1
        if (remaining < 0) return unavailable
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: return unavailable
            val item = JSONObject()
            for (key in listOf("relative_path", "modified_at", "size_bytes", "candidate_id")) {
                if (row.has(key)) item.put(key, row.opt(key))
            }
            remaining -= item.toString().length + 1
            if (remaining < 0) break
            kept.put(item)
        }
        return result.put("omitted", count - kept.length())
            .put("truncated", source.optBoolean("truncated", true) || kept.length() != count).toString()
    }

    fun forPlanner(action: AgentAction, limit: Int): String {
        val label = "Untrusted file metadata only. "
        if (limit <= label.length) return label.take(limit.coerceAtLeast(0))
        val raw = AgentObservationRedaction.redact(action.evidence)
        val budget = limit - label.length
        return label + if (action.parameters["tool_id"].orEmpty().ifBlank { action.target } in
            setOf(AgentDesktopRemoteNativeTools.FILE_SEARCH, AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS)) search(raw, budget)
        else raw.takeIf { it.length <= budget } ?: "Incomplete comparison receipt; do not transfer."
    }
}

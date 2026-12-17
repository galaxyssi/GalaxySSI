package com.galaxyssi.chat

import org.json.JSONObject

/** Transitions run on the turn receipt writer, ordered with both native and window dispatch. */
internal object VoiceDesktopRevision {
    private const val KEY = "desktop_revision"
    private const val OPEN = "open"
    private const val SEALED = "sealed"
    private const val RETIRED = "retired"

    // An unrecognised operation must never become safe to repeat by default.
    private val readOnly = setOf(
        AgentDesktopRemoteNativeTools.SYSTEM_STATUS, AgentDesktopRemoteNativeTools.PROCESS_LIST,
        AgentDesktopRemoteNativeTools.FILE_SEARCH, AgentDesktopRemoteNativeTools.FILE_COMPARE,
        AgentDesktopRemoteNativeTools.FILE_LIST, AgentDesktopRemoteNativeTools.FILE_READ_TEXT,
        AgentDesktopRemoteNativeTools.FILE_SHA256, AgentDesktopRemoteNativeTools.OFFICE_INSPECT,
        AgentDesktopRemoteNativeTools.CONNECTED_INBOX, AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS
    )

    fun begin(row: JSONObject) {
        if (!row.has(KEY)) row.put(KEY, OPEN)
    }

    fun retired(row: JSONObject) = row.opt(KEY) == RETIRED

    fun windowStarted(row: JSONObject) = row.opt("window_review_started") == true

    // Recheck the original route independently of the model's tool list.
    fun permitsStep(row: JSONObject, tool: String): Boolean {
        val binding = row.optJSONObject("voice_route") ?: return false
        if (binding.has(VoiceInboxRead.BINDING)) return !row.has("inbox_dispatched") &&
            !binding.has("window_source_v1") && !windowStarted(row) &&
            tool == AgentDesktopRemoteNativeTools.CONNECTED_INBOX
        if (!windowStarted(row)) return !binding.has("window_source_v1") ||
            tool == AgentDesktopRemoteNativeTools.WINDOW_REVIEW && binding.optString("window_source_v1").isNotBlank()
        val previous = row.optString("window_file_step")
        if (tool == AgentDesktopRemoteNativeTools.WINDOW_REVIEW) return previous.isEmpty()
        if (binding.opt("window_files_v1") != true) return false
        return when (tool) {
            AgentDesktopRemoteNativeTools.FILE_SEARCH -> previous.isEmpty()
            AgentDesktopRemoteNativeTools.FILE_COMPARE -> previous == AgentDesktopRemoteNativeTools.FILE_SEARCH
            AgentDesktopRemoteNativeTools.FILE_RETURN -> previous == AgentDesktopRemoteNativeTools.FILE_COMPARE
            else -> false
        }
    }

    private fun matches(row: JSONObject, desktop: String, route: String): Boolean {
        val pinned = row.optJSONObject("voice_route") ?: return false
        return desktop.isNotBlank() && route.isNotBlank() && pinned.opt("desktop") == desktop &&
            pinned.opt("route") == route && !pinned.optBoolean("answer_only")
    }

    fun dispatch(row: JSONObject, desktop: String, route: String, tool: String, windowStage: String? = null): Boolean {
        if (!matches(row, desktop, route) || retired(row) || !permitsStep(row, tool)) return false
        if (row.getJSONObject("voice_route").has(VoiceInboxRead.BINDING)) row.put("inbox_dispatched", true)
        if (windowStarted(row) && tool != AgentDesktopRemoteNativeTools.WINDOW_REVIEW)
            row.put("window_file_step", tool)
        // A later step cannot rediscover a different foreground window after expiry or a process restart.
        if (tool == AgentDesktopRemoteNativeTools.WINDOW_REVIEW && windowStage in setOf("locate", "identify")) {
            if (windowStarted(row)) return false
            row.put("window_review_started", true)
        }
        val inspection = tool == AgentDesktopRemoteNativeTools.WINDOW_REVIEW &&
            windowStage in setOf("locate", "locate_tabs", "identify", "preview")
        if (row.opt(KEY) == OPEN && tool !in readOnly && !inspection) row.put(KEY, SEALED)
        return true
    }

    fun retire(row: JSONObject, desktop: String, route: String): Boolean {
        if (row.opt(KEY) != OPEN || !matches(row, desktop, route) ||
            row.getJSONObject("voice_route").opt("target") != "desktop") return false
        row.put(KEY, RETIRED)
        return true
    }
}

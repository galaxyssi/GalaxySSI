package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Only observation times, types and counts. Never put inputs, paths or result bodies in the receipt. */
internal object DesktopStepReceipt {
    enum class Event(val label: Int) {
        LOCATE_WINDOW(R.string.voice_desktop_window_lookup),
        LOCATE_TABS(R.string.voice_desktop_tab_lookup),
        PREVIEW_TAB(R.string.voice_desktop_tab_preview),
        PREVIEW_WINDOW(R.string.voice_desktop_window_preview),
        SCROLL_WINDOW(R.string.voice_desktop_window_scroll),
        ATTACHED_WINDOW(R.string.voice_desktop_window_attached),
        DISPATCH(R.string.voice_desktop_dispatch),
        SEND_FAILED(R.string.voice_desktop_send_failed),
        QUEUED(R.string.voice_desktop_queued),
        SENT(R.string.voice_desktop_sent),
        RECEIVED(R.string.voice_desktop_received),
        EXECUTING(R.string.voice_desktop_running),
        RETURNED(R.string.voice_desktop_returned),
        REPLAYED(R.string.voice_desktop_replayed),
        VERIFYING(R.string.agent_status_verifying),
        FAILED(R.string.voice_desktop_failed),
        UNKNOWN(R.string.voice_desktop_unknown),
        STORED(R.string.voice_desktop_stored),
        TIMEOUT(R.string.voice_desktop_timeout),
        STOP_REQUESTED(R.string.voice_desktop_stop_requested),
        STOP_RECEIVED(R.string.voice_desktop_stop_received),
        NOT_STARTED(R.string.voice_desktop_not_started),
        EXPIRED(R.string.voice_desktop_expired),
        INTERRUPTED(R.string.voice_desktop_interrupted)
    }

    enum class Choice(val label: Int) {
        VERSION(R.string.voice_step_by_version),
        MODIFIED(R.string.voice_step_by_modified),
        PHONE(R.string.voice_step_by_phone),
        UNRESOLVED(R.string.voice_step_ambiguous)
    }

    data class Documents(val count: Int, val matched: Int?, val incomplete: Boolean, val choice: Choice? = null)

    data class Step(val tool: String, val times: List<Pair<Event, Long>>, val replyMs: Long?,
                    val documents: Documents? = null, val timing: DesktopStepTiming? = null) {
        val label: Int get() = when (tool) {
            VoiceProjectTask.TOOL -> R.string.voice_project_step
            AgentDesktopRemoteNativeTools.WINDOW_REVIEW -> R.string.voice_step_window
            AgentDesktopRemoteNativeTools.SYSTEM_STATUS -> R.string.voice_step_system
            AgentDesktopRemoteNativeTools.PROCESS_LIST -> R.string.voice_step_process
            AgentDesktopRemoteNativeTools.CONNECTED_INBOX -> R.string.voice_step_inbox
            AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS -> R.string.voice_step_mail_files
            AgentDesktopRemoteNativeTools.FILE_SEARCH -> R.string.voice_step_search
            AgentDesktopRemoteNativeTools.FILE_COMPARE -> R.string.voice_step_compare
            AgentDesktopRemoteNativeTools.FILE_RETURN -> R.string.voice_step_return
            AgentDesktopRemoteNativeTools.FILE_LIST -> R.string.voice_step_list
            AgentDesktopRemoteNativeTools.FILE_READ_TEXT -> R.string.voice_step_read
            AgentDesktopRemoteNativeTools.FILE_WRITE_TEXT -> R.string.voice_step_write
            AgentDesktopRemoteNativeTools.FILE_SHA256 -> R.string.voice_step_hash
            AgentDesktopRemoteNativeTools.TERMINAL_RUN -> R.string.voice_step_terminal
            AgentDesktopRemoteNativeTools.ARCHIVE_CREATE -> R.string.voice_step_archive
            AgentDesktopRemoteNativeTools.OFFICE_INSPECT -> R.string.voice_step_inspect
            AgentDesktopRemoteNativeTools.OFFICE_CONVERT -> R.string.voice_step_convert
            else -> R.string.agent_execution_runtime_desktop_tool
        }
    }

    private const val KEY = "desktop_steps"
    private const val LIMIT = 64
    private val windowRequests = setOf(Event.LOCATE_WINDOW, Event.LOCATE_TABS, Event.PREVIEW_TAB,
        Event.PREVIEW_WINDOW, Event.SCROLL_WINDOW)
    private val terminal = setOf(Event.RETURNED, Event.REPLAYED, Event.FAILED, Event.EXPIRED,
        Event.NOT_STARTED, Event.INTERRUPTED)

    private fun number(value: Any?): Int? = when (value) {
        is Long -> value.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
        is Int -> value.takeIf { it >= 0 }
        else -> null
    }

    // The comparison branch is called only after validating each checked_id and extraction result.
    fun documents(tool: String, output: AgentNativeJsonObject): Documents? {
        val files = output["files"] as? List<*> ?: return null
        if (files.any { it !is Map<*, *> }) return null
        return when (tool) {
            AgentDesktopRemoteNativeTools.FILE_SEARCH, AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS -> {
                if (number(output["count"]) != files.size) return null
                Documents(files.size, null, output["truncated"] != false || output["depth_limited"] != false ||
                    number(output["unreadable"]) != 0 || "omitted" in output && number(output["omitted"]) != 0)
            }
            AgentDesktopRemoteNativeTools.FILE_COMPARE -> {
                if (number(output["checked"]) != files.size || files.size !in 1..4) return null
                val matched = number(output["matched"])?.takeIf { it <= files.size } ?: return null
                val incomplete = output["partial"] != false
                val choice = when {
                    incomplete || matched == 0 -> null
                    output["return_eligible"] == false -> Choice.UNRESOLVED
                    output["return_eligible"] != true -> null
                    output["phone_picked"] == true -> Choice.PHONE
                    output["selection"] == "highest_version" -> Choice.VERSION
                    output["selection"] == "latest_modified" -> Choice.MODIFIED
                    else -> null
                }
                Documents(files.size, matched, incomplete, choice)
            }
            else -> null
        }
    }

    fun attach(row: JSONObject, key: String, tool: String, binding: String, docs: Documents) {
        val steps = row.optJSONArray(KEY) ?: return
        val step = (0 until steps.length()).mapNotNull { steps.optJSONObject(it) }.singleOrNull {
            it.opt("key") == key && it.opt("tool") == tool && binding.isNotBlank() && it.opt("binding") == binding
        } ?: return
        if (step.has("documents") || !step.has(Event.VERIFYING.name)) return
        step.put("documents", JSONObject().put("count", docs.count).put("incomplete", docs.incomplete)
            .apply {
                docs.matched?.let { put("matched", it) }
                docs.choice?.let { put("choice", it.name) }
            })
    }

    private fun readDocuments(tool: String, data: JSONObject): Documents? {
        val count = number(data.opt("count")) ?: return null
        val matched = number(data.opt("matched"))
        if (tool == AgentDesktopRemoteNativeTools.FILE_COMPARE) {
            if (count !in 1..4 || matched == null || matched > count) return null
        } else if (tool !in setOf(AgentDesktopRemoteNativeTools.FILE_SEARCH, AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS)
            || matched != null) return null
        val incomplete = data.opt("incomplete") != false
        val choice = if (matched == null || matched == 0 || incomplete) null else
            Choice.values().firstOrNull { it.name == data.opt("choice") }
        return Documents(count, matched, incomplete, choice)
    }

    fun add(row: JSONObject, key: String, tool: String, event: Event, at: Long, binding: String = "",
            replyMs: Long? = null, timing: DesktopStepTiming? = null) {
        if (!supported(tool) || key.isBlank() || at <= 0L) return
        val steps = row.optJSONArray(KEY) ?: JSONArray().also { row.put(KEY, it) }
        val step = (steps.length() - 1 downTo 0).asSequence().mapNotNull { steps.optJSONObject(it) }
            .firstOrNull { it.optString("key") == key } ?: run {
                // A late attachment or cancel ACK cannot recreate a step evicted from this turn.
                if (binding.isEmpty() && !(tool == AgentDesktopRemoteNativeTools.WINDOW_REVIEW && event in windowRequests))
                    return
                if (steps.length() >= LIMIT) {
                    steps.remove(0)
                    row.put("desktop_omitted_count", row.optInt("desktop_omitted_count") + 1)
                }
                JSONObject().put("key", key).put("tool", tool).also { steps.put(it) }
            }
        if (step.optString("tool") != tool) return
        if (binding.isNotEmpty() && !step.has("binding"))
            step.put("binding", binding).put("until", at + 86_400_000L)
        if (step.has(event.name) || (event in terminal && terminal.any { step.has(it.name) })) return
        step.put(event.name, at)
        if (replyMs != null && replyMs >= 0 && !step.has("reply_ms")) {
            step.put("reply_ms", replyMs)
            timing?.let { step.put("timing", it.encode()) }
        }
    }

    private fun find(row: JSONObject, key: String): JSONObject? {
        val steps = row.optJSONArray(KEY) ?: return null
        return (0 until steps.length()).mapNotNull { steps.optJSONObject(it) }
            .singleOrNull { it.opt("key") == key }
    }

    fun recovering(row: JSONObject, key: String): Boolean {
        val step = find(row, key) ?: return false
        return step.opt("recovering") == true && terminal.none { step.has(it.name) }
    }

    fun settled(row: JSONObject, key: String) = find(row, key)?.let { step ->
        terminal.any { step.has(it.name) }
    } == true

    fun recoveryLabel(row: JSONObject, key: String): Int? {
        val step = find(row, key) ?: return null
        return terminal.firstOrNull { step.has(it.name) }?.label ?: Event.UNKNOWN.label
    }

    fun markRecovering(row: JSONObject, key: String) {
        find(row, key)?.put("recovering", true)
    }

    fun pendingTool(row: JSONObject, key: String, binding: String, at: Long): String? {
        val step = find(row, key) ?: return null
        if (binding.isBlank() || step.opt("binding") != binding || step.optLong(Event.DISPATCH.name) != at ||
            terminal.any { step.has(it.name) } || step.has(Event.STOP_REQUESTED.name) ||
            step.has(Event.STOP_RECEIVED.name) || step.has(Event.TIMEOUT.name) ||
            step.has(Event.SEND_FAILED.name)) return null
        return step.optString("tool").takeIf { supported(it) &&
            it != AgentDesktopRemoteNativeTools.WINDOW_REVIEW && it != AgentDesktopRemoteNativeTools.CONNECTED_INBOX &&
            it != AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS }
    }

    // A restarted phone has no waiter. Only update an existing bound step; never replay its output.
    fun reconcile(row: JSONObject, desktop: String, route: String, payload: JSONObject, at: Long) {
        val owner = row.optJSONObject("voice_route") ?: return
        val call = payload.optString("call_id")
        if (desktop.isBlank() || route.isBlank() || call.isBlank() ||
            owner.opt("desktop") != desktop || owner.opt("route") != route ||
            payload.opt("desktop_id") != desktop || payload.optString("client_route_id", route) != route ||
            payload.opt("invocation_id") != call || payload.opt("type") != "desktop_tool_call_result") return
        val key = AgentNativeJsonCodec.sha256(call)
        val step = find(row, key) ?: return
        if (step.opt("tool") == AgentDesktopRemoteNativeTools.WINDOW_REVIEW ||
            step.optLong("until") <= at || terminal.any { step.has(it.name) }) return
        val result = payload.optJSONObject("result") ?: return
        val event = when (DesktopToolReply.classifyBound(payload, call, step.optString("tool"), step.optString("binding"))) {
            DesktopToolReply.Kind.RESULT -> Event.RETURNED
            DesktopToolReply.Kind.REPLAY -> Event.REPLAYED
            DesktopToolReply.Kind.FAILED -> failureEvent(call, result)
            else -> return
        }
        if (!step.has(event.name)) step.put(event.name, at)
    }

    fun failureEvent(call: String, result: JSONObject) = when (VoiceDesktopStop.outcome(call, result)) {
        VoiceDesktopStop.State.EXPIRED -> Event.EXPIRED
        VoiceDesktopStop.State.NOT_STARTED -> Event.NOT_STARTED
        VoiceDesktopStop.State.INTERRUPTED -> Event.INTERRUPTED
        else -> if (uncertain(result.optJSONObject("error")?.optString("code"))) Event.UNKNOWN else Event.FAILED
    }

    private fun supported(tool: String) = tool == VoiceProjectTask.TOOL || tool in AgentDesktopRemoteNativeTools.toolIds

    fun uncertain(code: String?) = code in setOf("project_unconfirmed", "project_receipt_pending",
        "ambiguous_previous_execution", "receipt_store_unavailable",
        "desktop_tool_in_progress", "tool_timeout")

    fun read(row: JSONObject): List<Step> {
        val steps = row.optJSONArray(KEY) ?: return emptyList()
        return (0 until minOf(steps.length(), LIMIT)).mapNotNull { i ->
            val step = steps.optJSONObject(i) ?: return@mapNotNull null
            val tool = step.optString("tool")
            if (!supported(tool)) return@mapNotNull null
            val times = Event.values().mapNotNull { e -> step.optLong(e.name).takeIf { it > 0 }?.let { e to it } }
            val reply = step.optLong("reply_ms", -1L)
            Step(tool, times.sortedBy { it.second }, reply.takeIf { it >= 0L },
                step.optJSONObject("documents")?.let { readDocuments(tool, it) },
                DesktopStepTiming.read(step.optJSONObject("timing"), reply))
                .takeIf { times.isNotEmpty() }
        }
    }
}

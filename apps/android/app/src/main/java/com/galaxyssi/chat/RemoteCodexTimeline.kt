package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

internal const val DOT = "@dot"

internal object RemoteCodexPolling {
    const val ACTIVE_MS = 1000L
    const val SIDEBAR_MS = 4000L
    const val IDLE_MS = 8000L

    fun active(state: String) = when (state) {
        "sent", "received", "queued", "running", "input", "approval" -> true
        else -> false
    }

    fun historyDelay(busy: Boolean, state: String) =
        if (busy || active(state)) ACTIVE_MS else 2000L

    fun threads(visible: List<String>, full: Boolean, state: (String) -> String) =
        visible.distinct().filter { full || active(state(it)) }.take(24)
}

internal data class CodexEntry(val key: String, val role: String, val text: String)

// Compatibility with older Desktop versions which send the native envelope verbatim.
private fun publicCodexReply(text: String): String {
    val start = "<send_user_message_question_reply>"
    val end = "</send_user_message_question_reply>"
    val value = text.trim()
    if (!value.startsWith(start)) return text
    if (!value.endsWith(end)) return ""
    return runCatching {
        val replies = JSONArray(value.removePrefix(start).removeSuffix(end))
        (0 until replies.length()).mapNotNull { replies.optJSONObject(it)?.opt("answer") as? String }
            .filter { it.isNotBlank() }.joinToString("\n\n")
    }.getOrDefault("")
}

/** An outstanding mobile request must not hide a prompt on the owning computer. */
internal fun remoteCodexState(observed: String, phase: String?): String = when {
    observed == "input" || observed == "approval" -> observed
    phase == "sent" -> "sent"
    phase == "received" -> "received"
    phase == "queued" -> "queued"
    phase == "running" || phase == "stream" -> "running"
    else -> observed
}

internal class RemoteCodexTimeline {
    private var headRevision = ""
    private var missedReads = 0
    fun readFailed(): Boolean = ++missedReads >= 2 || revision.isEmpty()
    val retryDelay get() = if (missedReads == 1) 1500L else RemoteCodexPolling.IDLE_MS
    fun availableHint(empty: Boolean, pending: Boolean): String =
        if (empty && !pending && promptHint.isNotBlank()) promptHint else ""
    var promptHint = ""
        private set
    var items: List<CodexEntry> = emptyList()
        private set
    var revision = ""
        private set
    private var cursor = ""
    private var before = ""
    val hasOlder get() = cursor.isNotEmpty() || before.isNotEmpty()
    var busy = false
        private set
    var state = ""
        private set

    private fun position(older: Boolean): JSONObject = JSONObject().apply {
        if (older) put("cursor", cursor).put("before", before)
        else put("revision", revision)
    }

    fun query(older: Boolean, wantHint: Boolean = true) = position(older).put("page_size", 30).apply {
        if (!older) {
            if (wantHint) put("prompt_hint", true)
            if (headRevision.isNotEmpty()) put("head_rev", headRevision)
        }
    }

    fun dotQuery(older: Boolean, activate: Boolean = false) =
        position(older).put("activate", activate && !older)

    /** A Dot snapshot is not an append-only project thread. Never join two different snapshots. */
    fun mergeDot(event: JSONObject, older: Boolean): Boolean {
        if (event.optBoolean("unchanged")) return false
        val next = event.getString("revision")
        if (older && revision != next) return false
        if (!older) items = emptyList()
        merge(event, older)
        return true
    }

    fun merge(event: JSONObject, older: Boolean) {
        missedReads = 0
        if (!older && (event.has("prompt_hint") || !event.optBoolean("unchanged"))) {
            promptHint = (event.opt("prompt_hint") as? String)?.takeIf { it.length <= 16000 }.orEmpty()
        }
        if (event.optBoolean("unchanged")) return
        val data = event.getJSONArray("items")
        val page = (0 until data.length()).mapNotNull { i ->
            val item = data.getJSONObject(i)
            val role = item.getString("role")
            val raw = item.getString("text")
            val text = if (role == "user") publicCodexReply(raw) else raw
            if (text.isEmpty() && raw.isNotEmpty()) null else CodexEntry(item.getString("key"), role, text)
        }
        if (!older) {
            revision = event.getString("revision")
            headRevision = event.optString("head_rev")
            busy = event.optBoolean("busy")
            state = event.optString("state")
        }
        // Keep previously fetched history only when the new page has a common anchor.
        val overlap = items.indexOfFirst { old -> page.any { it.key == old.key } }
        if (older || overlap <= 0) {
            cursor = event.optString("cursor")
            before = event.optString("before")
        }
        items = when {
            older -> (page + items).distinctBy { it.key }
            overlap > 0 -> items.take(overlap) + page
            else -> page
        }
    }
}

internal class RemoteCodexTurn(val request: String, val prompt: String) {
    var phase = "sent"
        private set
    var reply = ""
        private set
    private var version = 0
    private var turnId = ""
    var progress = 0L
        private set
    var restoreDraft = false
        private set
    var failureCode: String? = null
        private set
    fun owns(item: CodexEntry) = turnId.isNotEmpty() && item.key.startsWith("$turnId:")
    val pending get() = phase !in setOf("done", "error", "unknown")
    fun accept(event: JSONObject): Boolean {
        val op = event.optString("op")
        if (event.optString("request_id") != request || phase in setOf("done", "error")) return false
        val id = event.optString("turn_id")
        if (id.isNotEmpty() && turnId.isNotEmpty() && turnId != id) return false
        when (op) {
            "stream" -> {
                val next = event.optInt("version")
                if (next <= version) return false
                version = next
                reply = event.optString("text")
            }
            "done" -> reply = event.optString("text")
            "running" -> if (version > 0) return false
            "received" -> if (phase != "sent") return false
            "queued" -> if (phase !in setOf("sent", "received", "queued")) return false
            "error" -> {
                failureCode = event.optString("code")
                restoreDraft = turnId.isEmpty() && failureCode !in setOf(
                    "project_unconfirmed", "project_incomplete", "project_interrupted", "native_verify"
                )
            }
            "unknown" -> Unit
            else -> return false
        }
        if (id.isNotEmpty()) turnId = id
        if (op != "error") failureCode = if (op == "unknown") "project_unconfirmed" else null
        progress++
        phase = op
        return true
    }
}

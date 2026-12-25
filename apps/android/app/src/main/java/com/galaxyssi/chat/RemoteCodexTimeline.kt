package com.galaxyssi.chat

import org.json.JSONObject

internal const val DOT = "@dot"

internal data class CodexEntry(val key: String, val role: String, val text: String)

/** An outstanding mobile request must not hide a prompt on the owning computer. */
internal fun remoteCodexState(observed: String, phase: String?): String = when {
    observed == "input" || observed == "approval" -> observed
    phase == "sent" -> "sent"
    phase == "queued" -> "queued"
    phase == "running" || phase == "stream" -> "running"
    else -> observed
}

internal class RemoteCodexTimeline {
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

    fun query(older: Boolean): JSONObject = JSONObject().apply {
        if (older) put("cursor", cursor).put("before", before)
        else put("revision", revision)
    }

    fun dotQuery(older: Boolean, activate: Boolean = false) =
        query(older).put("activate", activate && !older)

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
        if (event.optBoolean("unchanged")) return
        val data = event.getJSONArray("items")
        val page = List(data.length()) { i ->
            val item = data.getJSONObject(i)
            CodexEntry(item.getString("key"), item.getString("role"), item.getString("text"))
        }
        if (!older) {
            revision = event.getString("revision")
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
            "queued" -> if (phase !in setOf("sent", "queued")) return false
            "error", "unknown" -> Unit
            else -> return false
        }
        if (id.isNotEmpty()) turnId = id
        phase = op
        return true
    }
}

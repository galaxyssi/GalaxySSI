package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Mirror VoiceServer's history contract. Never include images, tool output, hints or unsent drafts. */
internal fun remoteVoiceHistory(rows: List<CodexEntry>): JSONArray {
    var left = 6000
    val items = mutableListOf<JSONObject>()
    for (row in rows.asReversed()) {
        if (items.size == 16 || left <= 0) break
        if (row.role !in setOf("user", "assistant") || row.text.isBlank()) continue
        val text = row.text.trim().takeLast(minOf(1200, left)).trimStart { it.isLowSurrogate() }
        if (text.isBlank()) continue
        items.add(JSONObject().put("role", row.role).put("text", text))
        left -= text.length
    }
    return JSONArray(items.asReversed())
}

/** A model tool request and an AEC-qualified utterance arrive on two separate transports.
 * Only the phone's transcript can become a prompt. Neither event is a send by itself. */
internal class RemoteVoiceIntent {
    private var spoken = ""
    private var at = 0L
    private var consumed = true
    private val ids = linkedSetOf<String>()

    fun beginSpeech() {
        spoken = ""
        consumed = false
    }

    fun clear() {
        spoken = ""
        consumed = true
    }

    fun caption(text: String, now: Long) {
        if (consumed || text.length > 16000) return
        spoken = text.trim()
        at = now
    }

    fun register(token: String): Boolean {
        if (!token.matches(Regex("[a-f0-9]{32}")) || !ids.add(token)) return false
        if (ids.size > 128) ids.remove(ids.first())
        return true
    }

    fun take(quote: String, now: Long): String? {
        if (consumed || spoken.isBlank() || now - at !in 0L..45000L) return null
        val key = normalized(spoken)
        if (key.isBlank() || normalized(quote) != key) return null
        return spoken.also { clear() }
    }

    private fun normalized(text: String) = text.lowercase().filterNot { it.isWhitespace() }
        .trimEnd('.', '!', '?', '\u3002', '\uff01', '\uff1f')
}

/** Dot acknowledges a send before the answer, then publishes snapshots, not turn events. */
internal class RemoteVoiceDotReply(private val prompt: String, before: List<CodexEntry>) {
    private val oldKeys = before.mapTo(hashSetOf()) { it.key }
    private var anchor: String? = null
    private var previous = ""
    private var changedAt = 0L

    fun observe(rows: List<CodexEntry>, now: Long): String? {
        if (anchor == null) {
            anchor = rows.singleOrNull { it.role == "user" && it.key !in oldKeys &&
                it.text.trim() == prompt.trim() }?.key ?: return null
        }
        val start = rows.indexOfFirst { it.key == anchor && it.text.trim() == prompt.trim() }
        if (start < 0) return null
        val result = rows.drop(start + 1).takeWhile { it.role != "user" }
            .filter { it.role == "assistant" && it.key !in oldKeys }
            .joinToString("\n") { it.text }.trim()
        if (result != previous) {
            previous = result
            changedAt = now
            return null
        }
        return result.takeIf { it.isNotBlank() && now - changedAt >= 1800L }
    }
}

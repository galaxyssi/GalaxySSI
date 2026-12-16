package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Only the current chat's recent dialogue, never a meeting recording or a tool transcript. */
internal object VoiceConversationHistory {
    private val spoken = Regex("""^(You|\u4f60|GalaxySSI) \u00b7 [0-9]{2,}:[0-9]{2}  (.+)$""")
    private val omitted = listOf("approval:", "remote-approval:", "delivery-failed:", "desktop-return:")
    data class Turn(val role: String, val text: String)

    fun recent(chat: AgentConversation, entries: List<AgentTranscriptEntry>): List<Turn> {
        if (chat.status != AgentConversationStatus.ACTIVE || chat.privateMode || chat.trackingPaused) return emptyList()
        val result = mutableListOf<Turn>()
        var remaining = 6000
        fun add(role: String, original: String) {
            if (result.size >= 16 || remaining == 0) return
            val clean = AgentObservationRedaction.redact(original.trim()).take(minOf(1200, remaining))
                .trimEnd { it.isHighSurrogate() }
            if (clean.isBlank()) return
            result.add(Turn(role, clean))
            remaining -= clean.length
        }
        for (entry in entries.asReversed()) {
            if (result.size >= 16 || remaining == 0) break
            // The spoken request already has a caption. Reviewed task results and file excerpts
            // do not become dialogue context just because the user reconnects later.
            if (VoiceTaskRoute.owns(entry.turnId)) continue
            if (entry.conversationId != chat.id || entry.sourceConversationId.isNotBlank() ||
                entry.collaborationJson.isNotBlank() || entry.id.startsWith("agent-stream-") ||
                omitted.any { entry.dedupeKey.startsWith(it) } || AgentReplyWaitingIndicatorPolicy.isIndicator(entry) ||
                AgentVoiceTranscriptPolicy.isPending(entry)) continue
            when (entry.role) {
                AgentTranscriptRole.USER -> add("user", entry.text)
                AgentTranscriptRole.ASSISTANT -> add("assistant", entry.text)
                AgentTranscriptRole.PROCESS -> {
                    if (!entry.dedupeKey.startsWith("meeting-caption:chat:")) continue
                    // The second line is the local translation. Meeting-only rows have no speaker.
                    for (section in entry.text.split("\n\n").asReversed()) {
                        val match = spoken.matchEntire(section.substringBefore('\n')) ?: continue
                        add(if (match.groupValues[1] == "GalaxySSI") "assistant" else "user", match.groupValues[2])
                    }
                }
            }
        }
        return result.asReversed()
    }

    fun snapshot(store: AgentTranscriptStore, conversation: String): JSONArray? {
        val chat = store.conversation(conversation) ?: return null
        if (chat.id != conversation || chat.privateMode || chat.trackingPaused) return null
        val turns = recent(chat, store.page(conversation, pageSize = 48).entries)
        if (turns.isEmpty()) return null
        return JSONArray().apply {
            turns.forEach { put(JSONObject().put("role", it.role).put("text", it.text)) }
        }
    }
}

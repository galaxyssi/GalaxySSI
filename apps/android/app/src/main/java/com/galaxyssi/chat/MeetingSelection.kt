package com.galaxyssi.chat

/** Frozen original captions, split into selectable ranges. Never include conversation or output rows. */
internal class MeetingSelection(lines: List<MeetingTranscript.Line>, start: Int = 0) {
    class Section(val first: String, val last: String, val text: String)
    val sections = buildList<Section> {
        var first = ""
        var last = ""
        val text = StringBuilder()
        fun finish() {
            if (text.isNotEmpty()) add(Section(first, last, text.toString()))
            text.clear()
        }
        for (index in start.coerceAtLeast(0) until lines.size) {
            val line = lines[index]
            if (line.speaker.isNotBlank() || line.written || line.original.isBlank()) continue
            if (line.time.substringBefore(':') != last.substringBefore(':') || text.length >= 2048) finish()
            if (text.isEmpty()) first = line.time else text.append('\n')
            last = line.time
            text.append(line.time).append("  ").append(line.original.trim())
        }
        finish()
    }

    /** Reject a reversed or oversized range instead of silently dropping part of the record. */
    fun selected(first: Int, last: Int): String? {
        if (first !in sections.indices || last !in first..sections.lastIndex) return null
        val result = StringBuilder()
        var bytes = 0
        for (index in first..last) {
            val section = sections[index].text
            bytes += section.toByteArray(Charsets.UTF_8).size + if (index == first) 0 else 1
            if (bytes > VoiceInlineInput.MAX_BYTES) return null
            if (index != first) result.append('\n')
            result.append(section)
        }
        return result.toString()
    }

    /** Never split a caption or silently omit an oversized section. */
    fun minuteRanges(): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var next = 0
        while (next < sections.size) {
            val range = segment(next) ?: return emptyList()
            ranges.add(range)
            next = range.last + 1
        }
        return ranges
    }

    fun segment(first: Int): IntRange? {
        if (first !in sections.indices) return null
        var bytes = 0
        var last = first - 1
        for (index in first..sections.lastIndex) {
            bytes += sections[index].text.toByteArray().size + if (index == first) 0 else 1
            if (bytes > VoiceInlineInput.MAX_BYTES) break
            last = index
        }
        return if (last < first) null else first..last
    }
}

/** Call-local only. Corrections at the same timestamp must no longer show the old decisions. */
internal class MeetingResults {
    data class Key(val minutes: Boolean, val digest: String)
    data class Result(val text: String, val answered: Boolean)
    private val answers = linkedMapOf<Key, Result>()

    fun key(minutes: Boolean, original: String) = Key(minutes, AgentNativeJsonCodec.sha256(original))
    operator fun get(key: Key?) = if (key == null) null else answers[key]
    fun put(key: Key, text: String, answered: Boolean) {
        answers.remove(key)
        answers[key] = Result(text, answered)
        if (answers.size > 24) answers.remove(answers.keys.first())
    }
    fun clear() = answers.clear()
}

/** Only an exact private question or a registered Agent attachment turn can fill this answer. */
internal class MeetingAnswer(val conversation: String, val turn: String) {
    fun reply(entries: List<AgentTranscriptEntry>, submitted: VoiceMessageContext.Message? = null): String? =
        entry(entries, submitted)?.text?.trim()

    fun entry(entries: List<AgentTranscriptEntry>, submitted: VoiceMessageContext.Message? = null): AgentTranscriptEntry? {
        if (conversation.isBlank()) return null
        if (submitted != null && submitted.turn != turn) return null
        if (!VoiceTaskRoute.isQuestion(turn) && submitted?.agentAttachment != true) return null
        return entries.firstOrNull { entry ->
            entry.conversationId == conversation && entry.sourceConversationId.isBlank() &&
                entry.turnId == turn && entry.role == AgentTranscriptRole.ASSISTANT &&
                !entry.id.startsWith("agent-stream-") &&
                !entry.dedupeKey.startsWith("delivery-failed:") &&
                !entry.dedupeKey.startsWith("approval:") && !entry.dedupeKey.startsWith("remote-approval:") &&
                !AgentTranscriptLifecyclePolicy.isRecoverableFailureDedupeKey(entry.dedupeKey) &&
                !AgentReplyWaitingIndicatorPolicy.isIndicator(entry) && AgentTurnReceipt.isReplyText(entry)
        }
    }
}

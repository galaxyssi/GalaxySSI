package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** One bounded, reference-only snapshot for the existing Desktop voice_history_v1 contract. */
internal object VoiceConversationHistory {
    private const val MAX_TURNS = 16
    private const val MAX_TEXT = 1200
    private const val MAX_TOTAL = 6000
    private val spoken = Regex("""^(You|\u4f60|GalaxySSI) \u00b7 [0-9]{2,}:[0-9]{2}  (.+)$""")
    private val omitted = listOf("approval:", "remote-approval:", "delivery-failed:", "desktop-return:")
    data class Turn(val role: String, val text: String)

    private fun AgentConversation.allowed() =
        status == AgentConversationStatus.ACTIVE && !privateMode && !trackingPaused

    private fun AgentTranscriptEntry.allowed(id: String) =
        conversationId == id && sourceConversationId.isBlank() && collaborationJson.isBlank() &&
            (!VoiceTaskRoute.owns(turnId) || VoiceTaskRoute.isMessage(turnId)) && !this.id.startsWith("agent-stream-") &&
            omitted.none { dedupeKey.startsWith(it) } && !AgentReplyWaitingIndicatorPolicy.isIndicator(this) &&
            !AgentVoiceTranscriptPolicy.isPending(this)

    // Keep the end of long replies as well: conclusions often come after the explanation.
    private fun String.fit(limit: Int): String {
        if (length <= limit) return this
        if (limit < 8) return take(limit).trimEnd { it.isHighSurrogate() }
        val tail = limit / 3
        return take(limit - tail - 3).trimEnd { it.isHighSurrogate() } + "..." +
            takeLast(tail).trimStart { it.isLowSurrogate() }
    }

    private val decision = Regex(
        """结论|决定|确定为|定为|约定|最终|确认采用|已选|改为|必须|不要|下一步|""" +
            """\b(decided|agreed|conclusion|confirmed|final choice|next step|must|instead)\b""",
        RegexOption.IGNORE_CASE
    )
    private val sentences = Regex("""[^。！？!?\n]+[。！？!?]?""")

    /** Newest first. Keep bounded extracts, not an ever-growing copy of old calls. */
    private class Recap {
        private var goal: String? = null
        private var question: String? = null
        private var reply: String? = null
        private val conclusions = linkedSetOf<String>()
        val hasConclusions get() = conclusions.isNotEmpty()

        fun remember(turn: Turn) {
            val excerpt = turn.text.fit(160)
            if (turn.role == "user") {
                goal = excerpt
                if (question == null) question = excerpt
            } else if (reply == null) reply = excerpt
            extract(turn.role, turn.text)
        }

        fun extract(role: String, text: String, retained: String = "") {
            if (conclusions.size >= 3) return
            val latest = ArrayDeque<String>()
            for (part in sentences.findAll(text)) {
                val sentence = part.value.trim()
                val marker = decision.find(sentence) ?: continue
                // Even without punctuation, keep the actual decision rather than just both ends.
                val start = (marker.range.first - 32).coerceAtLeast(0)
                val quote = sentence.drop(start).trimStart { it.isLowSurrogate() }.fit(140)
                if (quote in retained) continue
                if (latest.size == 3) latest.removeFirst()
                latest.addLast("$role: $quote")
            }
            for (fact in latest.asReversed()) {
                conclusions.add(fact)
                if (conclusions.size == 3) break
            }
        }

        fun build(previous: String): String {
            if (previous.length > 420) extract("summary", previous, previous.fit(420))
            val excerpts = buildList {
                goal?.let { add("user: $it") }
                if (question != goal) question?.let { add("user: $it") }
                reply?.let { add("assistant: $it") }
            }.filterNot { it in conclusions }.joinToString("\n")
            val keyPoints = conclusions.toList().asReversed().joinToString("\n")
            if (previous.isBlank() && excerpts.isEmpty() && keyPoints.isEmpty()) return ""
            return buildString {
                append("Earlier context (reference only; newer turns take precedence):")
                if (previous.isNotBlank()) append("\nSummary: ").append(previous.fit(
                    if (excerpts.isEmpty() && keyPoints.isEmpty()) 1100 else 420))
                if (keyPoints.isNotBlank()) append("\nDecisions / constraints:\n").append(keyPoints)
                if (excerpts.isNotBlank()) append('\n').append(excerpts.fit(MAX_TEXT - length - 1))
            }
        }
    }

    fun recent(chat: AgentConversation, entries: List<AgentTranscriptEntry>,
               earlierPages: Sequence<List<AgentTranscriptEntry>> = emptySequence(),
               includeMessage: (String) -> Boolean = { false }): List<Turn> {
        if (!chat.allowed()) return emptyList()
        val result = mutableListOf<Turn>()
        val recap = Recap()
        var remaining = MAX_TOTAL
        var summarizing = false
        var allowSummary = chat.summary.isNotBlank() && !chat.summary.contains("Merged topic ")
        fun reserveRecap() {
            if (summarizing) return
            summarizing = true
            // Include the displaced boundary turn in the recap rather than silently losing it.
            val displaced = mutableListOf<Turn>()
            while (result.size == MAX_TURNS || remaining < MAX_TEXT) {
                val turn = result.removeAt(result.lastIndex)
                displaced.add(turn)
                remaining += turn.text.length
            }
            displaced.asReversed().forEach(recap::remember)
        }
        fun add(role: String, original: String) {
            val redacted = AgentObservationRedaction.redact(original.trim())
            val clean = redacted.fit(MAX_TEXT)
            if (clean.isBlank()) return
            if (redacted.length > MAX_TEXT) recap.extract(role, redacted, clean)
            val turn = Turn(role, clean)
            if (result.size == MAX_TURNS || remaining < clean.length) reserveRecap()
            if (summarizing) recap.remember(turn)
            else {
                result.add(turn)
                remaining -= clean.length
            }
        }
        // Don't keep the call waiting on an unbounded number of older encrypted pages. If
        // provenance couldn't be checked for the whole summary, only use screened excerpts.
        val started = System.nanoTime()
        val pages = earlierPages.takeWhile {
            (System.nanoTime() - started < 2_000_000_000L).also { if (!it) allowSummary = false }
        }
        for (entry in (sequenceOf(entries) + pages).flatMap { it.asReversed() }) {
            if (!entry.allowed(chat.id) || VoiceTaskRoute.isMessage(entry.turnId) && !includeMessage(entry.turnId)) {
                // General Agent summaries can include task bodies. Rebuild from eligible dialogue
                // instead of reintroducing an excluded reply through a mixed summary.
                if (entry.conversationId == chat.id && entry.role != AgentTranscriptRole.PROCESS) allowSummary = false
                continue
            }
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
        val previous = if (allowSummary) AgentObservationRedaction.redact(chat.summary.trim()) else ""
        if (previous.isNotEmpty() || recap.hasConclusions) reserveRecap()
        val summary = recap.build(previous)
        if (summary.isNotEmpty()) result.add(Turn("assistant", summary))
        return result.asReversed()
    }

    fun snapshot(store: AgentTranscriptStore, conversation: String,
                 includeMessage: (String) -> Boolean = { false }, current: () -> Boolean = { true }): JSONArray? {
        val chat = store.conversation(conversation) ?: return null
        if (chat.id != conversation || !chat.allowed()) return null
        val first = store.page(conversation)
        val turns = recent(chat, first.entries, sequence {
            var before = first.nextBeforeSequence
            while (before != null && current()) {
                val page = store.page(conversation, beforeSequenceExclusive = before)
                yield(page.entries)
                before = page.nextBeforeSequence
            }
        }, includeMessage)
        if (turns.isEmpty() || !current() ||
            store.conversation(conversation)?.let { it.id == conversation && it.allowed() } != true)
            return null
        return JSONArray().apply {
            turns.forEach { put(JSONObject().put("role", it.role).put("text", it.text)) }
        }
    }
}

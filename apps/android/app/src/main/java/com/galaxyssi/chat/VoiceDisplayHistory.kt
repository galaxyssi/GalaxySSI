package com.galaxyssi.chat

/** Local display only. These rows never join the live journal, handoff or playback queues. */
internal object VoiceDisplayHistory {
    enum class Speaker { USER, ASSISTANT, CODEX }
    data class Row(val speaker: Speaker, val timestamp: Long, val text: String,
                   val blocks: List<AgentRichBlock> = emptyList(), val offset: String = "")
    data class Page(val rows: List<Row>, val before: Long?)
    private val spoken = Regex("""(?:\A|\n\n)(You|你|GalaxySSI) · ([0-9]{2,}:[0-9]{2})  """)
    private val hidden = listOf("delivery-failed:", "approval:", "remote-approval:", "desktop-return:")

    fun allowed(chat: AgentConversation?, id: String): Boolean =
        chat != null && chat.id == id && chat.status == AgentConversationStatus.ACTIVE &&
            !chat.privateMode && !chat.trackingPaused

    fun eligible(entry: AgentTranscriptEntry, id: String, opened: Long): Boolean =
        entry.conversationId == id && entry.timestampMillis < opened &&
            entry.sourceConversationId.isBlank() && entry.collaborationJson.isBlank() &&
            !entry.id.startsWith("agent-stream-") && hidden.none { entry.dedupeKey.startsWith(it) } &&
            !AgentTranscriptLifecyclePolicy.isRecoverableFailureDedupeKey(entry.dedupeKey) &&
            !AgentReplyWaitingIndicatorPolicy.isIndicator(entry) && !AgentVoiceTranscriptPolicy.isPending(entry) &&
            (entry.role != AgentTranscriptRole.PROCESS || entry.dedupeKey.startsWith("meeting-caption:chat:"))

    fun rows(entry: AgentTranscriptEntry, id: String, opened: Long): List<Row> {
        if (!eligible(entry, id, opened)) return emptyList()
        if (entry.isMeetingCaption) {
            if (!entry.dedupeKey.startsWith("meeting-caption:chat:")) return emptyList()
            // The journal stores multiple turns per block. Blank lines inside Markdown are not turns.
            val starts = spoken.findAll(entry.text).toList()
            return starts.mapIndexedNotNull { index, match ->
                val body = entry.text.substring(match.range.last + 1,
                    starts.getOrNull(index + 1)?.range?.first ?: entry.text.length).trim()
                if (body.isEmpty()) return@mapIndexedNotNull null
                val who = if (match.groupValues[1] == "GalaxySSI") Speaker.ASSISTANT else Speaker.USER
                val blocks = if (who == Speaker.USER) emptyList() else VoiceAnswerBlocks.presentation(body, emptyList())
                Row(who, entry.timestampMillis, body, blocks, match.groupValues[2])
            }
        }
        val who = when {
            entry.role == AgentTranscriptRole.USER -> Speaker.USER
            VoiceTaskRoute.isDirect(entry.turnId) -> Speaker.CODEX
            else -> Speaker.ASSISTANT
        }
        val raw = AgentRichContentCodec.decode(entry.richOutputJson)
        if (raw.any { it.type == AgentRichBlockType.APPROVAL }) return emptyList()
        val blocks = if (who == Speaker.USER) emptyList() else
            VoiceAnswerBlocks.presentation(entry.text, VoiceAnswerBlocks.readOnly(raw))
        if (entry.text.isBlank() && blocks.isEmpty()) return emptyList()
        return listOf(Row(who, entry.timestampMillis, entry.text, blocks))
    }
}

/** Use the Agent's native renderers, without reactivating old actions, forms or media. */
internal object VoiceAnswerBlocks {
    private val supported = setOf(
        AgentRichBlockType.TEXT, AgentRichBlockType.HEADING, AgentRichBlockType.QUOTE,
        AgentRichBlockType.LIST, AgentRichBlockType.DIVIDER, AgentRichBlockType.CODE,
        AgentRichBlockType.JSON, AgentRichBlockType.KEY_VALUE, AgentRichBlockType.TABLE,
        AgentRichBlockType.DIFF, AgentRichBlockType.MERMAID, AgentRichBlockType.CHART,
        AgentRichBlockType.TIMELINE, AgentRichBlockType.METRIC, AgentRichBlockType.NOTICE
    )

    fun forEntry(entry: AgentTranscriptEntry, raw: List<AgentRichBlock> = AgentRichContentCodec.decode(entry.richOutputJson)) =
        presentation(entry.text, readOnly(raw))

    fun readOnly(blocks: List<AgentRichBlock>): List<AgentRichBlock> = blocks
        .filter { it.type in supported }
        .map { it.copy(actions = emptyList(), fields = emptyList(), uri = "", dataB64 = "",
            metadata = it.metadata.filterKeys { key -> key == "level" || key == "style" }) }

    fun hasResult(blocks: List<AgentRichBlock>) = blocks.any {
        when (it.type) {
            AgentRichBlockType.TABLE, AgentRichBlockType.CHART -> it.rows.isNotEmpty()
            AgentRichBlockType.MERMAID, AgentRichBlockType.METRIC -> it.text.isNotBlank() || it.title.isNotBlank()
            else -> false
        }
    }

    fun presentation(text: String, explicit: List<AgentRichBlock>): List<AgentRichBlock> {
        if (text.isBlank()) return explicit
        if (explicit.any { it.type != AgentRichBlockType.TEXT }) {
            // Some tools return an independent narrative alongside a chart.
            if (explicit.all { it.type == AgentRichBlockType.CHART || it.type == AgentRichBlockType.METRIC } &&
                explicit.none { it.text == text || it.fallbackText == text || it.title == text })
                return listOf(AgentRichBlock("narrative", AgentRichBlockType.TEXT, text = text)) + explicit
            return explicit
        }
        val parsed = AgentRichContentCodec.fromText(text)
        // Fall back to the full selectable source if the normal renderer hit its block limit.
        if (parsed.size >= AgentRichContentCodec.MAX_BLOCKS || parsed.any { it.type !in supported }) return emptyList()
        if (parsed.all { it.type == AgentRichBlockType.TEXT } &&
            !text.contains("**") && !text.contains('`') && !text.contains("](")) return emptyList()
        return readOnly(parsed)
    }
}

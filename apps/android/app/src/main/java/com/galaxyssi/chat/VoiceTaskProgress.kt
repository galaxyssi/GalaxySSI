package com.galaxyssi.chat

/** Per-call, main-thread state. While muted only the last change for each turn is kept. */
internal class VoiceTaskProgress(private val conversation: String) {
    data class Change(val token: String, val label: Int, val text: String,
                      val attachments: List<AgentRichBlock> = emptyList(), val notice: String? = null)

    private val active = mutableMapOf<String, VoiceProposal>()
    private val pending = linkedMapOf<String, Change>()
    private val replies = mutableMapOf<String, Change>()

    fun admit(turn: String, item: VoiceProposal) {
        active[turn] = item
        replies.remove(turn)
    }

    fun localResult(turn: String, item: VoiceProposal, message: String, saved: Boolean, card: String = "") {
        record(turn, Change(item.token, if (saved) R.string.voice_task_reply else R.string.agent_status_failed,
            message, AgentRichContentCodec.decode(card).filter { it.type in CONTEXT_ARTIFACT_TYPES },
            notice = if (saved) "answered" else "stopped"))
    }

    private fun record(turn: String, change: Change) {
        pending.remove(turn)
        pending[turn] = change
    }

    fun phase(turn: String, phase: AgentPhase) {
        val item = active[turn] ?: return
        val label = when (phase) {
            AgentPhase.OBSERVING -> R.string.agent_status_observing
            AgentPhase.PLANNING -> R.string.agent_status_planning
            AgentPhase.EXECUTING -> R.string.agent_status_executing
            AgentPhase.VERIFYING -> R.string.agent_status_verifying
            AgentPhase.WAITING_RESPONSE -> R.string.agent_status_waiting_response
            AgentPhase.WAITING_CONFIRMATION -> R.string.agent_task_status_waiting_approval
            AgentPhase.PAUSED -> R.string.agent_status_paused
            AgentPhase.COMPLETED -> R.string.agent_task_status_completed
            AgentPhase.CANCELLED -> R.string.agent_status_cancelled
            AgentPhase.BLOCKED -> R.string.agent_status_blocked
            AgentPhase.FAILED -> R.string.agent_status_failed
        }
        val notice = when (phase) {
            AgentPhase.WAITING_CONFIRMATION -> "waiting"
            AgentPhase.CANCELLED, AgentPhase.FAILED, AgentPhase.BLOCKED -> {
                active.remove(turn)
                "stopped"
            }
            else -> null
        }
        record(turn, Change(item.token, label, item.goal, notice = notice))
    }

    fun entries(entries: List<AgentTranscriptEntry>) {
        if (active.isEmpty() && replies.isEmpty()) return
        for (entry in entries) {
            val turn = entry.turnId
            val previous = replies[turn]
            if (turn !in active && previous == null || entry.conversationId != conversation ||
                entry.sourceConversationId.isNotBlank() || entry.role != AgentTranscriptRole.ASSISTANT ||
                entry.id.startsWith("agent-stream-") || entry.dedupeKey.startsWith("delivery-failed:") ||
                entry.dedupeKey.startsWith("approval:") || entry.dedupeKey.startsWith("remote-approval:") ||
                AgentReplyWaitingIndicatorPolicy.isIndicator(entry)) continue
            val blocks = AgentRichContentCodec.decode(entry.richOutputJson)
            if (blocks.any { it.type == AgentRichBlockType.APPROVAL }) continue
            val files = blocks.filter { it.type in CONTEXT_ARTIFACT_TYPES }
            if (files.isEmpty() && !AgentTurnReceipt.isReplyText(entry)) continue
            // File cards and body text can arrive in separate transcript snapshots, in either order.
            val attachments = (previous?.attachments.orEmpty() + files).distinctBy {
                it.id.ifBlank { it.uri.ifBlank { it.title } }
            }
            val body = previous?.text?.takeIf { it.isNotBlank() } ?: entry.text.trim()
            if (previous != null && previous.attachments == attachments && previous.text == body) continue
            val item = active.remove(turn)
            val change = Change(item?.token ?: previous!!.token, R.string.voice_task_reply, body, attachments,
                if (item != null) "answered" else pending[turn]?.notice)
            replies[turn] = change
            record(turn, change)
        }
    }

    val hasPending get() = pending.isNotEmpty()
    fun drain(): List<Change> = pending.values.toList().also { pending.clear() }

    fun clear() {
        active.clear()
        pending.clear()
        replies.clear()
    }
}

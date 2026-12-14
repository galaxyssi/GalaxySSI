package com.galaxyssi.chat

/** Per-call, main-thread state. While muted only the last change for each turn is kept. */
internal class VoiceTaskProgress(private val conversation: String) {
    data class Change(val token: String, val label: Int, val text: String,
                      val files: List<String> = emptyList(), val notice: String? = null)

    private val active = mutableMapOf<String, VoiceProposal>()
    private val pending = linkedMapOf<String, Change>()
    private var latest: Pair<String, Change>? = null

    fun admit(turn: String, item: VoiceProposal) {
        active[turn] = item
        latest = null
    }

    fun localResult(turn: String, item: VoiceProposal, message: String, saved: Boolean) {
        record(turn, Change(item.token, if (saved) R.string.voice_task_reply else R.string.agent_status_failed,
            message, notice = if (saved) "answered" else "stopped"))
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
        if (active.isEmpty() && latest == null && pending.isEmpty()) return
        for (entry in entries) {
            val turn = entry.turnId
            val previous = (pending[turn] ?: latest?.takeIf { it.first == turn }?.second)
                ?.takeIf { it.label == R.string.voice_task_reply }
            if (turn !in active && previous == null || entry.conversationId != conversation ||
                entry.sourceConversationId.isNotBlank() || entry.role != AgentTranscriptRole.ASSISTANT ||
                entry.id.startsWith("agent-stream-") || entry.dedupeKey.startsWith("delivery-failed:") ||
                entry.dedupeKey.startsWith("approval:") || entry.dedupeKey.startsWith("remote-approval:") ||
                AgentReplyWaitingIndicatorPolicy.isIndicator(entry)) continue
            if (entry.richOutputJson.isNotBlank() && AgentRichContentCodec.decode(entry.richOutputJson)
                    .any { it.type == AgentRichBlockType.APPROVAL }) continue
            val files = if (entry.richOutputJson.isBlank()) emptyList() else entry.contextArtifacts().map { it.name }
            if (files.isEmpty() && !AgentTurnReceipt.isReplyText(entry)) continue
            // File cards and body text can arrive in separate transcript snapshots, in either order.
            val names = (previous?.files.orEmpty() + files).distinct().take(10)
            val preview = previous?.text?.takeIf { it.isNotBlank() }
                ?: entry.text.take(240).trim().replace(Regex("\\s+"), " ")
            if (previous != null && previous.files == names && previous.text == preview) continue
            val item = active.remove(turn)
            val change = Change(item?.token ?: previous!!.token, R.string.voice_task_reply, preview, names,
                if (item != null) "answered" else pending[turn]?.notice)
            latest = turn to change
            record(turn, change)
        }
    }

    val hasPending get() = pending.isNotEmpty()
    fun drain(): List<Change> = pending.values.toList().also { pending.clear() }

    fun clear() {
        active.clear()
        pending.clear()
        latest = null
    }
}

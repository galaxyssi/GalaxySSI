package com.galaxyssi.chat

import android.content.Context
import com.galaxyssi.chat.DesktopStepReceipt.Event
import org.json.JSONObject

/** An ordinal is valid only against the exact list just presented on this phone. */
internal class VoicePriorStopChoices {
    private var offered = emptyList<VoicePriorTask>()
    private var until = 0L

    fun present(rows: List<VoicePriorTask>, now: Long) {
        offered = rows.toList()
        until = now + 30_000
    }

    fun clear() { offered = emptyList() }

    fun select(speech: String, now: Long): VoicePriorTask? {
        val rows = offered
        clear()
        if (now >= until) return null
        return rows.getOrNull(VoiceMessageDraft.explicitChoice(speech) - 1)
    }

    // Never collapse a partially visible history to one apparently unambiguous target.
    fun automatic(ids: List<String>, rows: List<VoicePriorTask>, hasCurrent: Boolean, speech: String): VoicePriorTask? =
        rows.singleOrNull()?.takeIf { !hasCurrent && it.turn == ids.singleOrNull() && it.stopCandidate() &&
            withdrawal.containsMatchIn(speech) && !uncertain.containsMatchIn(speech) }

    // Independent caller evidence for an unreferenced, cross-call mutation. Otherwise offer a choice.
    private val withdrawal = Regex("""停[下止掉一了]|取消|撤回|终止|中止|\b(stop|cancel|abort|withdraw)\b""", RegexOption.IGNORE_CASE)
    private val uncertain = Regex("""[?？]|不|别|吗|没|为何|为什么|怎么|是否|\b(not|never|don['’]t|why|how|did|has|was|is)\b""",
        RegexOption.IGNORE_CASE)
}

/** Local read-only view. Only the fixed state code may cross the voice control channel. */
internal data class VoicePriorTask(
    val turn: String,
    val goal: String,
    val at: Long,
    val state: State,
    val stored: Boolean,
    val hasReply: Boolean = false,
    val delivery: VoiceFileDelivery? = null,
    val checked: Boolean = false,
    val observation: VoiceDirectObservation? = null
) {
    enum class State(val wire: String, val label: Int) {
        REQUESTED("prior_requested", R.string.voice_prior_requested),
        SENT("prior_sent", R.string.voice_desktop_sent),
        RECEIVED("prior_received", R.string.voice_desktop_received),
        QUEUED("prior_queued", R.string.voice_desktop_in_queue),
        WAITING("prior_input", R.string.voice_desktop_needs_input),
        EXECUTING("prior_executing", R.string.voice_prior_started),
        RETURNED("prior_returned", R.string.voice_desktop_returned),
        PARTIAL("prior_partial", R.string.voice_step_partial),
        AMBIGUOUS("prior_ambiguous", R.string.voice_step_ambiguous),
        NO_MATCH("prior_no_match", R.string.voice_step_no_match),
        FAILED("prior_failed", R.string.voice_desktop_failed),
        TIMEOUT("prior_timeout", R.string.voice_desktop_timeout),
        STOP("prior_stop", R.string.voice_desktop_stop_requested),
        INTERRUPTED("prior_interrupted", R.string.voice_desktop_interrupted),
        NOT_STARTED("prior_not_started", R.string.voice_desktop_not_started),
        UNKNOWN("prior_unknown", R.string.voice_desktop_unknown),
        APPROVAL("prior_approval", R.string.agent_task_status_waiting_approval),
        BLOCKED("prior_blocked", R.string.agent_status_blocked),
        CANCELLED("prior_cancelled", R.string.voice_prior_cancelled),
        PAUSED("prior_paused", R.string.agent_status_paused),
        AGENT_FAILED("prior_agent_failed", R.string.voice_prior_failed),
        ENDED("prior_ended", R.string.voice_prior_ended),
        REPLY("prior_reply", R.string.voice_task_reply)
    }

    val wire get() = state.wire + if (stored) "_stored" else ""
    fun statusWire(fileStatus: Boolean, probe: Boolean = false) = when {
        fileStatus && state == State.REPLY && delivery != null -> state.wire + delivery.suffix
        probe && checked && state == State.EXECUTING -> "prior_running"
        !probe && state == State.QUEUED -> State.RECEIVED.wire
        !probe && state == State.WAITING -> State.UNKNOWN.wire
        else -> wire
    }

    fun needsProgress() = VoiceTaskRoute.isDirect(turn) && !hasReply && state !in setOf(
        State.NOT_STARTED, State.INTERRUPTED, State.REPLY, State.CANCELLED)

    fun verifiedBy(probe: VoiceDirectObservation?) = copy(checked =
        probe != null && probe == observation && probe.state == state)

    fun stopCandidate() = needsProgress() && observation?.terminal != true &&
        state !in setOf(State.ENDED, State.STOP, State.AGENT_FAILED, State.TIMEOUT)

    // The selected row and authenticated probe must still describe the same run, not its retry.
    fun stopProofFor(selected: VoicePriorTask): VoiceDirectObservation? {
        val proof = observation ?: return null
        if (!checked || !stopCandidate() || !selected.stopCandidate() || turn != selected.turn ||
            goal != selected.goal || at != selected.at || proof.state != state ||
            state !in setOf(State.RECEIVED, State.QUEUED, State.EXECUTING, State.WAITING, State.APPROVAL, State.PAUSED))
            return null
        val old = selected.observation?.version
        if (old == null && proof.version.generation != 1L || old != null &&
            (old.generation != proof.version.generation || !old.accepts(proof.version))) return null
        return proof
    }

    fun summary(context: Context): String = buildString {
        val label = if (checked && state == State.EXECUTING) R.string.voice_desktop_running else state.label
        append(context.getString(if (checked) R.string.voice_prior_checked else R.string.voice_prior_last,
            context.getString(label)))
        if (hasReply && state != State.REPLY) append(" · ").append(context.getString(R.string.voice_task_reply))
        if (delivery != null) append(" · ").append(delivery.label(context))
        else if (stored) append(" · ").append(context.getString(R.string.voice_desktop_stored))
    }

    companion object {
        fun allowed(chat: AgentConversation) = chat.status == AgentConversationStatus.ACTIVE &&
            !chat.privateMode && !chat.trackingPaused && chat.globalTopicKey.isBlank()

        fun matches(row: JSONObject, destination: InboxDestination): Boolean {
            val binding = row.optJSONObject("voice_route") ?: return false
            return destination.desktop.isNotBlank() && destination.route.isNotBlank() &&
                row.opt("voice_recall") == true && row.opt("voice_input") == true &&
                row.optLong("sent") > 0 && !VoiceDesktopRevision.retired(row) &&
                binding.opt("target") == "desktop" && binding.opt("answer_only") == false &&
                binding.opt("desktop") == destination.desktop && binding.opt("route") == destination.route &&
                binding.has("peer_digest") && VoiceTaskRoute.samePeer(binding, destination.fingerprint)
        }

        fun status(steps: List<DesktopStepReceipt.Step>, reply: Boolean, phase: String = ""): State {
            // A refusal, cancellation or error may itself have an assistant reply.
            when (phase) {
                AgentPhase.WAITING_CONFIRMATION.name -> return State.APPROVAL
                AgentPhase.BLOCKED.name -> return State.BLOCKED
                AgentPhase.CANCELLED.name -> return State.CANCELLED
                AgentPhase.PAUSED.name -> return State.PAUSED
                AgentPhase.FAILED.name -> return State.AGENT_FAILED
            }
            val events = steps.lastOrNull()?.times?.map { it.first }.orEmpty()
            val documents = steps.lastOrNull()?.documents
            // Transport ACKs and verification attempts can arrive out of order. Neither proves success.
            return when {
                Event.NOT_STARTED in events || Event.EXPIRED in events -> State.NOT_STARTED
                Event.INTERRUPTED in events -> State.INTERRUPTED
                Event.FAILED in events -> State.FAILED
                documents?.incomplete == true -> State.PARTIAL
                documents?.choice == DesktopStepReceipt.Choice.UNRESOLVED -> State.AMBIGUOUS
                documents?.matched == 0 || documents?.count == 0 -> State.NO_MATCH
                Event.RETURNED in events || Event.REPLAYED in events -> if (reply) State.REPLY else State.RETURNED
                Event.TIMEOUT in events -> State.TIMEOUT
                Event.STOP_RECEIVED in events || Event.STOP_REQUESTED in events -> State.STOP
                Event.UNKNOWN in events || Event.SEND_FAILED in events -> State.UNKNOWN
                reply -> State.REPLY
                phase == AgentPhase.COMPLETED.name -> State.ENDED
                Event.EXECUTING in events -> State.EXECUTING
                Event.RECEIVED in events -> State.RECEIVED
                Event.SENT in events -> State.SENT
                else -> State.REQUESTED
            }
        }

        fun validReply(entry: AgentTranscriptEntry, chat: String, turn: String): Boolean =
            entry.conversationId == chat && entry.turnId == turn && entry.sourceConversationId.isBlank() &&
                entry.collaborationJson.isBlank() && entry.dedupeKey == AgentFinalResponseIdentity.dedupeKey(turn) &&
                !entry.id.startsWith("agent-stream-") && AgentTurnReceipt.isReplyText(entry)

        fun load(context: Context, store: AgentTranscriptStore, chat: String, turn: String,
                 destination: InboxDestination, read: Boolean, inspectFiles: Boolean = read): Pair<VoicePriorTask, String?>? {
            if (!VoiceTaskRoute.owns(turn) || VoiceTaskRoute.isQuestion(turn)) return null
            val row = AgentTurnReceipt.fileRow(context, chat, turn)
            if (!matches(row, destination)) return null
            val request = store.firstEntryForTurn(chat, turn)?.takeIf {
                it.conversationId == chat && it.sourceConversationId.isBlank() && it.turnId == turn &&
                    it.collaborationJson.isBlank() && it.role == AgentTranscriptRole.USER &&
                    it.taskId == turn && it.text.isNotBlank()
            } ?: return null
            val key = AgentFinalResponseIdentity.dedupeKey(turn)
            // The status picker must not hydrate up to 32 chunked answers and their rich attachments.
            val inspect = inspectFiles && VoiceTaskRoute.isDirect(turn)
            val entry = if (read || inspect) store.entryByKey(chat, key) else store.previewByKey(chat, key)
            val reply = entry?.takeIf { validReply(it, chat, turn) }
            val steps = DesktopStepReceipt.read(row)
            val stored = !VoiceTaskRoute.isDirect(turn) && steps.any { step -> step.tool == AgentDesktopRemoteNativeTools.FILE_RETURN &&
                step.times.any { it.first == Event.STORED } }
            val goal = request.text.trim().take(480).trimEnd { it.isHighSurrogate() }
            val observed = if (VoiceTaskRoute.isDirect(turn)) VoiceDirectObservation.read(row) else null
            val state = observed?.history(reply != null, row.optString("voice_phase"))
                ?: when (VoiceDesktopStop.direct(turn, "cancelled", row.optString("voice_withdrawal"))) {
                VoiceDesktopStop.State.NOT_STARTED -> State.NOT_STARTED
                VoiceDesktopStop.State.INTERRUPTED -> State.INTERRUPTED
                else -> status(steps, reply != null, row.optString("voice_phase"))
            }
            val delivery = if (inspect && reply != null && state == State.REPLY) {
                val contact = row.getJSONObject("voice_route").optString("contact")
                val files = VoiceFileDelivery.from(turn, AgentRichContentCodec.decode(reply.richOutputJson))
                if (contact.isBlank()) files else files?.check(context, VoiceTaskRoute.delivery(chat, turn, contact))
            } else null
            return VoicePriorTask(turn, goal, row.getLong("sent"), state, stored, reply != null, delivery,
                observation = observed) to
                reply?.text?.takeIf { read }
        }
    }
}

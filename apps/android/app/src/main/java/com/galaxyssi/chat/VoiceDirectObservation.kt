package com.galaxyssi.chat

import com.galaxyssi.chat.VoicePriorTask.State
import org.json.JSONObject

/** Metadata from one authenticated Codex task. No goal, output, account or file names. */
internal data class VoiceDirectObservation(val version: AgentRemoteExecutionVersion, val state: State) {
    val terminal get() = state in setOf(State.ENDED, State.AGENT_FAILED, State.TIMEOUT, State.CANCELLED,
        State.NOT_STARTED, State.INTERRUPTED)

    fun record(row: JSONObject): Boolean {
        val prior = read(row)
        if (prior != null) {
            if (!prior.version.accepts(version)) return false
            if (prior.version.generation == version.generation) {
                val detail = prior.state == State.CANCELLED && state in setOf(State.NOT_STARTED, State.INTERRUPTED)
                if (!detail && (prior.terminal || prior.version == version)) return false
            }
        }
        row.put(KEY, JSONObject().put("execution_generation", version.generation)
            .put("status_sequence", version.sequence).put("state", state.wire))
        row.remove("voice_withdrawal")
        return true
    }

    fun history(reply: Boolean, phase: String): State = when {
        state == State.ENDED && reply -> VoicePriorTask.status(emptyList(), true, phase)
        terminal -> state
        reply || phase == AgentPhase.COMPLETED.name -> VoicePriorTask.status(emptyList(), reply, phase)
        else -> state
    }

    // This is a status answer, never the result body or confirmation of an external effect.
    fun liveWire(): String = when (state) {
        State.QUEUED -> "desktop_queued"
        State.RECEIVED -> "received"
        State.EXECUTING -> "executing"
        State.WAITING -> "desktop_input"
        State.APPROVAL -> "approval"
        State.PAUSED -> "paused"
        State.STOP -> "stop_received"
        State.AGENT_FAILED -> "failed"
        State.TIMEOUT -> "timeout"
        State.CANCELLED -> "cancelled"
        State.NOT_STARTED -> "not_started"
        State.INTERRUPTED -> "interrupted"
        State.ENDED -> "verifying"
        else -> "unknown"
    }

    companion object {
        private const val KEY = "voice_desktop_observation"

        fun read(row: JSONObject): VoiceDirectObservation? {
            val value = row.optJSONObject(KEY) ?: return null
            val version = AgentRemoteOutcomeCodec.version(value)?.takeIf { it.sequence >= 0 } ?: return null
            val state = State.values().firstOrNull { it.wire == value.optString("state") } ?: return null
            return VoiceDirectObservation(version, state)
        }

        fun from(response: AgentConnectorResponse, disposition: String = response.taskDisposition): VoiceDirectObservation? {
            if (!VoiceTaskRoute.isDirect(response.turnId) || response.statusSequence < 0 ||
                response.executionGeneration !in 1..9_007_199_254_740_991L) return null
            val stage = when (response.taskStatus) {
                "accepted", "starting", "recovering" -> State.RECEIVED
                "queued" -> State.QUEUED
                "running" -> State.EXECUTING
                "waiting_input" -> State.WAITING
                "waiting_approval" -> State.APPROVAL
                "paused", "takeover" -> State.PAUSED
                "pausing", "interrupted" -> State.UNKNOWN
                "completed" -> State.ENDED
                "failed" -> State.AGENT_FAILED
                "timed_out" -> State.TIMEOUT
                "cancelled" -> when (VoiceDesktopStop.direct(response.turnId, response.taskStatus, disposition)) {
                    VoiceDesktopStop.State.NOT_STARTED -> State.NOT_STARTED
                    VoiceDesktopStop.State.INTERRUPTED -> State.INTERRUPTED
                    else -> State.CANCELLED
                }
                else -> return null
            }
            val stopping = disposition == "stop_requested" && response.taskStatus !in AgentRemoteOutcomeCodec.TERMINAL
            return VoiceDirectObservation(response.executionVersion, if (stopping) State.STOP else stage)
        }
    }
}

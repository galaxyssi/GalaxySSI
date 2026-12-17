package com.galaxyssi.chat

/** Reject guessed/stale IDs without turning an invalid invocation into a new external effect. */
internal object AgentTimerIdentity {
    fun active(timers: List<AgentDeviceOperation>) = timers.filter {
        it.kind == "timer" && it.status != "cancelled" && it.status != "finished"
    }

    fun canStartVoice(timers: List<AgentDeviceOperation>, seconds: Int, turn: String,
                      replacingId: String? = null): Boolean {
        if (!VoiceTaskRoute.owns(turn) || VoiceTaskRoute.isQuestion(turn) || seconds <= 0 ||
            timers.any { it.sourceTurnId == turn }) return false
        return active(timers).filterNot { it.id == replacingId }.all {
            it.seconds != seconds && it.dispatched && it.durationVerified &&
                it.status in setOf("running", "paused") && VoiceTaskRoute.owns(it.sourceTurnId) &&
                !VoiceTaskRoute.isQuestion(it.sourceTurnId)
        }
    }

    fun newVoiceSlot(timers: List<AgentDeviceOperation>, seconds: Int, turn: String,
                     restarting: AgentDeviceOperation? = null): Int? {
        if (!canStartVoice(timers, seconds, turn)) return null
        val active = active(timers)
        // Only a verified removal or an actual Clock expiry permits replacement in place.
        if (restarting != null) return timers.singleOrNull {
            it.id == restarting.id && it.timerSlot == restarting.timerSlot && it.seconds == seconds &&
                it.status in setOf("cancelled", "finished")
        }?.timerSlot
        val free = AgentDeviceOperationCheckpoint.timerSlots.filter { slot -> active.none { it.timerSlot == slot } }
        return free.firstOrNull { slot -> timers.any { it.timerSlot == slot && it.seconds == seconds } }
            ?: free.firstOrNull { slot -> timers.none { it.timerSlot == slot && it.status == "finished" } }
            ?: free.minByOrNull { slot -> timers.first { it.timerSlot == slot }.updatedAt }
    }

    fun rejection(explicitId: String, current: AgentDeviceOperation?): Map<String, String>? {
        val timer = current?.takeIf { it.kind == "timer" }
        if (explicitId.isNotEmpty() && timer?.status == "cancelled") {
            return mapOf("error_code" to "timer_already_cancelled", "timer_state" to "cancelled",
                "dispatch_accepted" to "false",
                "next_action" to "Do not retry or recreate the cancelled timer. Only a new user request can start a new timer without an operation_id.")
        }
        if (explicitId.isEmpty() || timer?.id == explicitId) return null
        return mapOf(
            "error_code" to "timer_operation_id_mismatch",
            "dispatch_accepted" to "false",
            "next_action" to if (timer == null)
                "No timer exists in this conversation. For a new start omit operation_id and provide timer_seconds; Android generates the ID. Do not inspect or retry the invented ID."
            else "Inspect the current timer using the returned operation_id before deciding whether to change it; do not retry the stale ID."
        ) + (timer?.let { mapOf("operation_id" to it.id, "timer_state" to it.status) } ?: emptyMap())
    }

    fun belongsToTurn(operation: AgentDeviceOperation?, turnId: String): Boolean =
        operation?.kind == "timer" && turnId.isNotBlank() && operation.sourceTurnId == turnId
}

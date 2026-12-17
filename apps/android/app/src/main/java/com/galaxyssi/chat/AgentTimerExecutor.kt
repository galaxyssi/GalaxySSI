package com.galaxyssi.chat

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.AlarmClock
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Native dispatch first; observations and grounded controls never replay an uncertain creation. */
internal class AgentTimerExecutor(private val context: Context) {
    private val store = AgentDeviceOperationStore(context)

    fun execute(action: AgentAction): AgentActionResult {
        if (!lock.tryLock()) return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
            context.getString(R.string.device_operation_busy), extra = mapOf("error_code" to "device_resource_busy"))
        return try { executeLocked(action) } finally { lock.unlock() }
    }

    private fun executeLocked(action: AgentAction, restarting: AgentDeviceOperation? = null): AgentActionResult {
        val conversation = action.parameters[INTERNAL_CONVERSATION_ID].orEmpty()
        if (conversation.isBlank()) return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
            context.getString(R.string.device_operation_scope_missing), extra = mapOf("error_code" to "missing_operation_scope"))
        val command = action.parameters["timer_operation"].orEmpty().ifBlank { "start" }
        if (command !in setOf("start", "pause", "resume", "cancel", "replace", "inspect"))
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.FAILED, context.getString(R.string.device_operation_invalid))
        val rawSeconds = action.parameters["timer_seconds"]
        val seconds = rawSeconds?.toIntOrNull()
        if (rawSeconds != null && (seconds == null || seconds <= 0))
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.FAILED, context.getString(R.string.device_operation_duration_invalid))
        val voice = VoiceTimerIntent.owns(action)
        val scopedControl = voice || VoiceTimerIntent.textControl(action)
        val turn = action.parameters[INTERNAL_TURN_ID].orEmpty()
        val checkpoint = store.get(conversation)
        val timers = store.timers(conversation)
        val active = AgentTimerIdentity.active(timers)
        val explicitId = action.parameters["operation_id"].orEmpty()
        fun blocked(reason: Int) = AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
            context.getString(reason), extra = mapOf("dispatch_accepted" to "false", "timer_selection" to "blocked"))
        var slot = 0
        val previous = if (scopedControl && command == "start") {
            if (explicitId.isNotBlank() || seconds == null) return blocked(R.string.device_operation_invalid)
            slot = if (voice) AgentTimerIdentity.newVoiceSlot(timers, seconds, turn, restarting)
                ?: return blocked(R.string.voice_timer_existing)
            else timers.singleOrNull { it.id == restarting?.id && it.seconds == seconds &&
                it.status in setOf("cancelled", "finished") }?.timerSlot ?: return blocked(R.string.device_operation_stale)
            null
        } else if (scopedControl) {
            // Re-evaluate under the execution lock. A late event cannot silently retarget an
            // earlier unqualified "cancel" after a different timer starts or finishes.
            val rawTarget = action.parameters[VoiceTimerIntent.TARGET_DURATION]
            val target = rawTarget?.toIntOrNull()
            if (rawTarget != null && target == null) return blocked(R.string.device_operation_invalid)
            val selection = VoiceTimerIntent(if (command == "replace") "restart" else command, target)
            val current = selection.select(timers)
            if (target == null && (active.size > 1 || (active.isEmpty() && timers.count { it.status == "finished" } > 1)))
                return blocked(R.string.voice_timer_choose)
            if (explicitId.isBlank() || current == null)
                return blocked(if (target != null) R.string.voice_timer_no_match else R.string.device_operation_missing)
            if (current.id != explicitId || (command == "replace" && current.seconds != seconds))
                return blocked(R.string.device_operation_stale)
            if (voice && command == "replace" && !AgentTimerIdentity.canStartVoice(timers, current.seconds, turn, current.id))
                return blocked(R.string.voice_timer_existing)
            current
        } else {
            if (active.any { it.timerSlot != 0 } && (explicitId.isBlank() || command in setOf("start", "replace")))
                return blocked(R.string.voice_timer_choose)
            if (explicitId.isNotBlank()) timers.singleOrNull { it.id == explicitId }
            else checkpoint?.takeIf { it.kind == "timer" } ?: active.singleOrNull()
        }
        if (command == "replace" && seconds == null)
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.FAILED, context.getString(R.string.device_operation_replace_duration))
        AgentTimerIdentity.rejection(explicitId, previous)?.let { repair ->
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
                context.getString(R.string.device_operation_stale), extra = repair)
        }
        if (previous?.status == "finished" && explicitId.isNotBlank()) {
            if (command == "inspect") return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.VERIFIED,
                context.getString(R.string.voice_timer_finished, previous.seconds), previous.evidence,
                mapOf("operation_id" to previous.id, "timer_state" to "finished",
                    "elapsed_seconds" to previous.seconds.toString(), "remaining_seconds" to "0"))
            if (command == "replace" && scopedControl && seconds == previous.seconds)
                return executeLocked(action.copy(parameters = action.parameters - "operation_id" +
                    ("timer_operation" to "start")), previous)
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
                context.getString(R.string.device_operation_stale))
        }
        var operation = previous?.takeUnless { it.status == "finished" }
        fun describe(message: String) = if (scopedControl && active.size > 1 && previous != null)
            context.getString(R.string.voice_timer_identified, previous.seconds, message) else message
        if (operation == null || operation.status == "cancelled") {
            if (command != "start" || seconds == null) return AgentGoalEvidence.result(action,
                AgentGoalEvidenceStatus.BLOCKED, context.getString(R.string.device_operation_missing),
                extra = mapOf("error_code" to "timer_not_found", "dispatch_accepted" to "false",
                    "next_action" to "No active timer exists in this conversation. A new timer requires timer_operation=start and timer_seconds; omit operation_id."))
            operation = store.save(AgentDeviceOperation(conversation, seconds = seconds, timerSlot = slot,
                sourceTurnId = turn,
                sourceSessionId = checkpoint?.sourceSessionId.orEmpty()))
        } else if (seconds != null && seconds != operation.seconds && command != "replace") {
            return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED,
                context.getString(R.string.device_operation_replacement_required),
                extra = mapOf("error_code" to "timer_replacement_required", "operation_id" to operation.id))
        }
        // A failed read must not revoke the last verified Clock alert subscription.
        val readOnly = scopedControl && command == "inspect"
        if (!readOnly) operation = store.save(operation.copy(desired = command,
            replacementSeconds = if (command == "replace") seconds else null))
        var justDispatched = false
        if (!operation.dispatched && command == "start") {
            // Claim before the external effect. A crash in startActivity becomes UNKNOWN, never a duplicate.
            operation = store.save(operation.copy(dispatched = true, status = "dispatching", dispatchedAt = System.currentTimeMillis()))
            try {
                context.startActivity(Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, operation.seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, operation.label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, !GalaxySSIAccessibilityService.isActive())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                justDispatched = true
            } catch (error: Exception) {
                store.save(operation.copy(status = "unknown", evidence = error.javaClass.simpleName))
                return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.UNKNOWN,
                    context.getString(R.string.device_operation_unknown), error.javaClass.simpleName)
            }
        }
        if (!GalaxySSIAccessibilityService.isActive()) {
            // A voice permission grant must never replay a delayed control (especially cancel/replace).
            if (!readOnly) store.save(operation.copy(status = "waiting_accessibility",
                desired = if (scopedControl) "inspect" else command))
            val receipt = AgentGoalEvidence.result(action,
                if (command == "start") AgentGoalEvidenceStatus.DISPATCHED else AgentGoalEvidenceStatus.BLOCKED,
                if (command == "start") context.getString(R.string.device_operation_dispatched, operation.seconds) else context.getString(R.string.device_operation_access_needed),
                extra = mapOf("required_capability" to "accessibility", "operation_id" to operation.id))
            return if (VoiceTimerIntent.owns(action)) receipt.copy(success = false) else receipt
        }
        // Samsung handles SET_TIMER and SHOW_TIMERS in the same Activity. Let creation
        // finish before another intent can replace it; never resend SET_TIMER here.
        var frame = if (justDispatched) awaitFrame(operation.label) else GalaxySSIAccessibilityService.readTargetUi()
        if (AgentTimerObservation.read(frame, operation.label) == null) {
            context.startActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            frame = awaitFrame(operation.label)
        }
        var sample = AgentTimerObservation.read(frame, operation.label)
        if (sample == null || frame == null) return unverified(action, operation, context.getString(R.string.device_operation_not_found))
        val needsControl = when (command) {
            "start", "resume" -> sample.paused
            "pause" -> !sample.paused
            "cancel", "replace" -> true
            else -> false
        }
        if (needsControl) {
            val node = AgentTimerObservation.control(frame, operation.label, command)
                ?: return unverified(action, operation, context.getString(R.string.device_operation_control_missing))
            val observedFrame = frame
            val result = runCatching { GalaxySSIAccessibilityService.actOnTargetUi(
                observedFrame.windowId, observedFrame.revision, node.path, "click", "") }.getOrNull()
            if (result?.get("accepted") != true) return unverified(action, operation, context.getString(R.string.device_operation_ui_changed))
            if (command in setOf("cancel", "replace")) {
                if (!awaitRemoval(operation.label, observedFrame))
                    return unverified(action, operation, context.getString(R.string.device_operation_cancel_unknown))
                store.save(operation.copy(status = "cancelled", evidence = "label-bound cancel accepted; timer removed"))
                VoiceTimerAlerts.remove(operation)
                if (command == "replace") {
                    if (seconds == null) return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.BLOCKED, context.getString(R.string.device_operation_replace_duration))
                    val restarted = executeLocked(action.copy(parameters = action.parameters - "operation_id" +
                        mapOf("timer_operation" to "start", "timer_seconds" to seconds.toString())), operation)
                    // Removal is verified even when the replacement could not be started.
                    return restarted.copy(metadata = restarted.metadata + ("removed_timer_id" to operation.id))
                }
                return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.VERIFIED,
                    describe(context.getString(R.string.device_operation_cancelled)), "label-bound timer removed",
                    mapOf("operation_id" to operation.id, "timer_state" to "cancelled"))
            }
            frame = awaitFrame(operation.label, paused = command == "pause")
            sample = AgentTimerObservation.read(frame, operation.label)
        }
        val first = sample
        val minimumRemaining = if (operation.durationVerified || operation.dispatchedAt <= 0) 0 else
            (operation.seconds.toLong() - ((System.currentTimeMillis() - operation.dispatchedAt).coerceAtLeast(0) / 1000) - 2)
                .coerceAtLeast(0).toInt()
        val deadline = SystemClock.elapsedRealtime() + 2500
        while (SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(250)
            val next = AgentTimerObservation.read(GalaxySSIAccessibilityService.readTargetUi(), operation.label)
            val timing = AgentTimerObservation.verifiedTiming(first, next, operation.seconds, minimumRemaining) ?: continue
            val paused = requireNotNull(next).paused
            if ((command == "pause" && paused) || (command in setOf("start", "resume") && !paused) ||
                command == "inspect") {
                val evidence = "label=${operation.label}; remaining=${first?.remaining}->${next?.remaining}; paused=$paused"
                val verified = store.save(operation.copy(status = if (paused) "paused" else "running", desired = command,
                    evidence = evidence, durationVerified = true,
                    timerBoot = if (paused) -1 else VoiceTimerAlerts.boot(context),
                    timerEarliestElapsed = if (paused) 0L else
                        SystemClock.elapsedRealtime() + (timing.remaining - 1).coerceAtLeast(0) * 1000L))
                VoiceTimerAlerts.observe(verified, timing.remaining)
                val message = when {
                    command == "inspect" -> context.getString(
                        if (paused) R.string.device_operation_inspect_paused else R.string.device_operation_running,
                        timing.elapsed, timing.remaining)
                    paused -> context.getString(R.string.device_operation_paused)
                    command == "resume" -> context.getString(R.string.device_operation_resumed)
                    else -> context.getString(R.string.device_operation_started, operation.seconds)
                }
                return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.VERIFIED, describe(message), evidence,
                    mapOf("operation_id" to operation.id, "timer_state" to if (paused) "paused" else "running",
                        "elapsed_seconds" to timing.elapsed.toString(), "remaining_seconds" to timing.remaining.toString(),
                        "duration_seconds" to operation.seconds.toString(), "timer_owner" to (operation.sourceTurnId == turn).toString()))
            }
        }
        return unverified(action, operation, context.getString(R.string.device_operation_unverified))
    }

    private fun awaitFrame(label: String, paused: Boolean? = null): PhoneUiSnapshot? {
        val deadline = SystemClock.elapsedRealtime() + 2500
        do {
            val frame = GalaxySSIAccessibilityService.readTargetUi()
            val sample = AgentTimerObservation.read(frame, label)
            if (sample != null && (paused == null || sample.paused == paused)) return frame
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < deadline)
        return null
    }

    private fun awaitRemoval(label: String, before: PhoneUiSnapshot): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2500
        var previous: PhoneUiSnapshot? = null
        do {
            val frame = GalaxySSIAccessibilityService.readTargetUi()
            if (AgentTimerObservation.provesRemoved(frame, label, before)) {
                if (previous != null && frame != null && frame.observedAt > previous.observedAt) return true
                previous = frame
            } else previous = null
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    private fun unverified(action: AgentAction, op: AgentDeviceOperation, message: String): AgentActionResult {
        if (!(VoiceTimerIntent.owns(action) || VoiceTimerIntent.textControl(action)) || action.parameters["timer_operation"] != "inspect")
            store.save(op.copy(status = "unknown", evidence = message))
        return AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.UNKNOWN, message,
            extra = mapOf("operation_id" to op.id, "next_action" to "inspect_phone_ui_before_recovery"))
    }

    companion object {
        private val lock = ReentrantLock()

        internal fun finishTimer(context: Context, operation: AgentDeviceOperation): Boolean = lock.withLock {
            AgentDeviceOperationStore(context).finishTimer(operation)
        }
    }
}

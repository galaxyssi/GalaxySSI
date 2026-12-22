package com.galaxyssi.chat

/** Per-call, main-thread state. While muted only the last change for each turn is kept. */
internal class VoiceTaskProgress(private val conversation: String, private val retireSpeech: (String) -> Unit = {}) {
    data class Change(val token: String, val label: Int, val text: String,
                      val attachments: List<AgentRichBlock> = emptyList(), val notice: String? = null,
                      val speechKey: String = token, val mailIssue: VoiceMailReview.Issue? = null,
                      val partial: Boolean = false, val projectFailure: Boolean = false,
                      val timerSelectionBlocked: Boolean = false, val windowIssue: Int? = null,
                      val delivery: VoiceFileDelivery? = null, val desktopRequest: String? = null,
                      val failureReason: String? = null, val visuals: List<AgentRichBlock> = emptyList()) {
        val readFailure get() = projectFailure || timerSelectionBlocked || windowIssue != null
    }

    private val active = mutableMapOf<String, VoiceProposal>()
    // Track admitted computer and routed Agent tasks, never unrelated or phone-only operations.
    private val desktopChanges = mutableMapOf<String, Change>()
    private val failures = mutableMapOf<String, String>()
    private val storedFiles = mutableSetOf<String>()
    private val incompleteCoverage = mutableSetOf<String>()
    private val pending = linkedMapOf<String, Change>()
    private val replies = mutableMapOf<String, Change>()
    private val answerBodies = mutableMapOf<String, String>()
    private val received = mutableMapOf<String, List<AgentRichBlock>>()
    private val stopped = mutableMapOf<String, Change>()
    private val unresolved = mutableMapOf<String, Int>()
    private val dispatched = mutableSetOf<String>()
    private val completed = mutableSetOf<String>()
    private var mailTurn: String? = null
    private val promptedMail = mutableSetOf<String>()
    private val mailIssues = mutableMapOf<String, VoiceMailReview.Issue>()
    private val timers = mutableMapOf<String, Pair<String, String>>()
    private val resumedAlerts = mutableSetOf<String>()
    private val latestTimerSpeech = mutableMapOf<String, String>()
    private val obsoleteReadouts = mutableSetOf<String>()
    private val clockDispatches = mutableSetOf<String>()
    private val phoneReceipts = mutableMapOf<String, Change>()
    private val scheduled = mutableMapOf<String, Pair<Int, String>>()

    fun scheduled(task: AgentProactiveTask, token: String) {
        if (VoiceScheduleBinding.owns(task) && task.action.conversationId == conversation)
            scheduled[task.taskId] = task.revision to token
    }

    fun scheduledResult(task: AgentProactiveTask, run: AgentProactiveRun, message: String) {
        val (revision, token) = scheduled[task.taskId] ?: return
        if (revision != task.revision || task.action.conversationId != conversation ||
            !VoiceScheduleBinding.owns(task) || !VoiceScheduleBinding.matches(task, run)) return
        val label = when (run.status) {
            AgentProactiveRunStatus.COMPLETED -> R.string.voice_task_reply
            AgentProactiveRunStatus.UNVERIFIED -> R.string.schedule_unverified
            AgentProactiveRunStatus.FAILED -> R.string.automation_run_status_failed
            else -> return
        }
        // Coalesce a backlog while another window has focus. All occurrences remain in the transcript.
        record("schedule:" + task.taskId, Change(token, label, message, speechKey = "occurrence:" + run.runId))
    }

    fun phoneReceipt(token: String): Change? = phoneReceipts[token]
    fun phonePending(token: String) = active.any { (turn, item) ->
        item.target == "phone" && item.token == token && turn !in completed
    }

    // Clock can take focus after dispatch, before the phone gets an observation. Do not
    // wait for the countdown to expire, only for the operation that can open Clock.
    fun awaitingClockWindow() = clockDispatches.any { it in active && it !in completed }

    fun admit(turn: String, item: VoiceProposal) {
        clockDispatches.remove(turn)
        if (item.target == "phone" && item.resultOf == null && !item.needsDisplay &&
            (VoiceTimerIntent.parse("phone", item.goal, false) != null ||
                VoiceClockIntent.parse("phone", item.goal, false)?.alarm == true))
            clockDispatches.add(turn)
        phoneReceipts.remove(item.token)
        mailIssues.remove(turn)
        desktopChanges.remove(turn)
        storedFiles.remove(turn)
        incompleteCoverage.remove(turn)
        if (item.target == "desktop" || item.target == "agent") {
            desktopChanges[turn] = Change(item.token, R.string.agent_task_status_accepted, item.goal)
        }
        active[turn] = item
        replies.remove(turn)
        answerBodies.remove(turn)
        stopped.remove(turn)
        unresolved.remove(turn)
        dispatched.remove(turn)
        completed.remove(turn)
        received.remove(turn)
    }

    private val pendingProjectGoals = mutableMapOf<String, String>()

    fun projectResult(turn: String, result: VoiceProjectTask.Result) {
        val owner = if (result.recovering) active[turn] else active.remove(turn)
        val token = owner?.token ?: desktopChanges[turn]?.takeIf {
            result.answered && turn.startsWith(VoiceProjectTask.PREFIX) && turn !in stopped &&
                it.label == R.string.voice_desktop_unknown
        }?.token ?: return
        if (owner != null && result.label == R.string.voice_desktop_unknown) pendingProjectGoals[turn] = owner.goal
        val change = Change(token, result.label, result.text, notice = when (result.label) {
            R.string.voice_task_reply -> "answered"
            R.string.voice_desktop_unknown -> "unconfirmed"
            else -> "stopped"
        }, projectFailure = result.label == R.string.agent_status_failed,
            desktopRequest = if (result.answered) owner?.goal ?: pendingProjectGoals[turn] else null)
        if (result.answered) {
            pendingProjectGoals.remove(turn)
            answerBodies[turn] = result.text
            replies[turn] = change
        }
        record(turn, change)
    }

    fun localResult(turn: String, item: VoiceProposal, message: String, saved: Boolean, card: String = "") {
        record(turn, Change(item.token, if (saved) R.string.voice_task_reply else R.string.agent_status_failed,
            message, AgentRichContentCodec.decode(card).filter { it.type in CONTEXT_ARTIFACT_TYPES },
            notice = if (saved) "answered" else "stopped"))
    }

    fun failure(turn: String, reason: String) {
        val previous = desktopChanges[turn] ?: return
        if (turn in replies || reason.isBlank() || !VoiceTaskRoute.isDirect(turn)) return
        failures[turn] = reason
        if (previous.label in failureLabels) record(turn, previous.copy(notice = pending[turn]?.notice))
    }

    private val failureLabels = setOf(R.string.voice_desktop_failed, R.string.agent_status_failed,
        R.string.agent_status_blocked, R.string.voice_desktop_timeout)

    private fun record(turn: String, event: Change) {
        val change = if (event.label in failureLabels) event.copy(failureReason = failures[turn]) else event
        if (change.label != R.string.desktop_document_received && desktopChanges[turn]?.token == change.token)
            desktopChanges[turn] = change
        pending.remove(turn)
        pending[turn] = change
    }

    private fun timerSpeech(operation: String, next: String? = null) {
        val prior = latestTimerSpeech.remove(operation)
        if (prior != null && prior != next && obsoleteReadouts.add(prior)) retireSpeech(prior)
        if (next != null) latestTimerSpeech[operation] = next
    }

    fun superseded(change: Change) = change.speechKey in obsoleteReadouts

    fun timerResult(turn: String, result: AgentActionResult) {
        clockDispatches.remove(turn)
        val item = active.remove(turn) ?: return
        val label = when (result.metadata["goal_status"]) {
            "verified" -> if (result.success && result.metadata["business_success_verified"] == "true")
                R.string.voice_task_reply else R.string.voice_timer_unconfirmed
            "blocked" -> R.string.agent_status_blocked
            "failed" -> R.string.agent_status_failed
            else -> if (result.metadata["voice_clock"] == "true") R.string.voice_clock_unconfirmed
                else R.string.voice_timer_unconfirmed
        }
        // Consume before the transcript snapshot: an unverified handoff is not a successful answer.
        val id = result.metadata["operation_id"].orEmpty()
        result.metadata["removed_timer_id"]?.let {
            timers.remove(it)
            timerSpeech(it)
        }
        if (label == R.string.voice_task_reply && id.isNotBlank()) {
            if (result.metadata["timer_state"] in setOf("running", "paused", "cancelled", "finished"))
                timerSpeech(id, item.token)
            when (result.metadata["timer_state"]) {
                "running" -> if (result.metadata["timer_owner"] != "false")
                    timers.putIfAbsent(id, turn to item.token)
                "cancelled", "finished" -> timers.remove(id)
            }
        }
        val receipt = Change(item.token, label, result.message,
            timerSelectionBlocked = item.target == "phone" && label == R.string.agent_status_blocked &&
                result.metadata["timer_selection"] == "blocked",
            notice = when (label) {
                R.string.voice_task_reply -> "answered"
                R.string.voice_clock_unconfirmed -> "unconfirmed"
                else -> "stopped"
            })
        if (item.target == "phone") phoneReceipts[item.token] = receipt
        record(turn, receipt)
    }

    fun timerFinished(operation: AgentDeviceOperation, message: String) {
        if (operation.conversationId != conversation) return
        val (turn, token) = timers[operation.id] ?: return
        if (turn != operation.sourceTurnId) return
        timers.remove(operation.id)
        val receipt = Change(token, R.string.voice_task_reply, message, notice = pending[turn]?.notice,
            speechKey = "timer-finished:" + operation.id)
        timerSpeech(operation.id, receipt.speechKey)
        if (token in phoneReceipts) phoneReceipts[token] = receipt
        record(turn, receipt)
    }

    // Local only. A new peer did not issue the old proposal and must not receive a task receipt.
    fun resumedTimerFinished(operation: AgentDeviceOperation, message: String) {
        if (operation.conversationId != conversation || operation.id in timers ||
            operation.sourceTurnId in active || !resumedAlerts.add(operation.id)) return
        val key = "timer-finished:" + operation.id
        timerSpeech(operation.id, key)
        record(key, Change(key, R.string.voice_task_reply, message))
    }

    fun desktopTurn(token: String): String? = active.entries.singleOrNull {
        it.value.token == token && it.value.target == "desktop" &&
            (it.key !in unresolved || (it.key.startsWith(VoiceProjectTask.PREFIX) || VoiceTaskRoute.isDirect(it.key)) &&
                unresolved[it.key] == R.string.voice_desktop_unknown)
    }?.key

    fun desktopGoal(token: String): String? = desktopTurn(token)?.let { active[it]?.goal }

    fun probeTurn(token: String): String? = active.entries.singleOrNull { (turn, item) ->
        item.token == token && item.target == "desktop" && VoiceTaskRoute.isDirect(turn) &&
            turn !in completed && turn !in replies && desktopChanges[turn]?.label != R.string.voice_caller_waiting
    }?.key

    fun checkedStatus(token: String, turn: String, local: String, observation: VoiceDirectObservation?): String {
        if (probeTurn(token) != turn) return local
        if (local in setOf("stop_requested", "stop_received") && observation?.terminal != true &&
            observation?.state != VoicePriorTask.State.STOP) return local
        if (observation != null) return observation.liveWire()
        return when (local) {
            "executing" -> "last_running"
            "approval", "paused", "planning", "agent_processing", "waiting" -> "last_unverified"
            else -> local
        }
    }

    fun canClarify(token: String, turn: String) = VoiceTaskRoute.isDirect(turn) && desktopTurn(token) == turn &&
        turn !in completed && turn !in unresolved && awaitingBody(turn) &&
        desktopChanges[turn]?.label !in setOf(R.string.voice_desktop_failed, R.string.agent_status_paused,
            R.string.agent_task_status_waiting_approval)

    fun canAskMail(turn: String) = !VoiceTaskRoute.isDirect(turn) && active[turn]?.target in setOf("desktop", "agent") &&
        turn !in completed && turn !in unresolved && turn !in stopped && turn !in mailIssues &&
        (turn !in promptedMail || mailTurn == turn)

    fun mailReview(turn: String, waiting: Boolean) {
        if (waiting && canAskMail(turn)) {
            promptedMail.add(turn)
            mailTurn = turn
        } else if (mailTurn == turn) mailTurn = null
    }

    fun mailIssue(turn: String, issue: VoiceMailReview.Issue) {
        if (active[turn]?.target !in setOf("desktop", "agent") || turn in stopped || turn in replies) return
        if (mailTurn == turn) mailTurn = null
        mailIssues.putIfAbsent(turn, issue)
    }

    fun revisable(token: String, turn: String): Boolean = !VoiceTaskRoute.isDirect(turn) && desktopTurn(token) == turn &&
        !turn.startsWith(VoiceProjectTask.PREFIX) && turn !in storedFiles && turn !in replies && turn !in completed

    // Reuse the call's proposal reference, never the retired planner's turn or reply buffer.
    fun detachForRevision(token: String, turn: String): Boolean {
        if (!revisable(token, turn)) return false
        active.remove(turn)
        desktopChanges.remove(turn)
        mailIssues.remove(turn)
        pending.remove(turn)
        dispatched.remove(turn)
        received.remove(turn)
        return true
    }

    fun answerTurn(token: String): String? = desktopChanges.entries.singleOrNull {
        it.value.token == token && it.value.label == R.string.voice_task_reply && it.key in answerBodies
    }?.key

    fun answerBody(token: String): String? = answerTurn(token)?.let(answerBodies::get)

    // Spoken ordinals follow the arrival of answers, not the submission order of concurrent tasks.
    fun answerNumber(turn: String) = answerBodies.keys.indexOf(turn) + 1

    fun desktopReply(token: String): Change? = desktopChanges.values.singleOrNull {
        it.token == token && it.label == R.string.voice_task_reply && it.text.isNotBlank()
    }

    fun desktopStatus(token: String, mailStatus: Boolean = false, projectStatus: Boolean = false,
                      partialStatus: Boolean = false, fileStatus: Boolean = false): String {
        val (turn, change) = desktopChanges.entries.singleOrNull { it.value.token == token } ?: return "unknown"
        if (mailTurn == turn && canAskMail(turn)) return if (mailStatus) "mail_confirming" else "approval"
        if (mailStatus && (turn !in unresolved || unresolved[turn] == R.string.voice_desktop_unknown) &&
            change.label != R.string.agent_status_cancelled)
            mailIssues[turn]?.let { return it.wire }
        val state = when (change.label) {
            R.string.agent_task_status_accepted -> "submitted"
            R.string.agent_status_observing, R.string.agent_status_planning -> "planning"
            R.string.agent_status_executing -> "agent_processing"
            R.string.agent_task_status_completed -> "agent_ended"
            R.string.voice_desktop_waiting -> "dispatching"
            R.string.voice_desktop_sent -> "sent"
            R.string.voice_delivery_pending -> "last_unverified"
            R.string.voice_desktop_received, R.string.voice_project_waiting -> "received"
            R.string.voice_project_queued -> if (projectStatus) "project_queued" else "received"
            R.string.voice_project_active -> if (projectStatus) "project_active" else "received"
            R.string.voice_project_occupied -> if (projectStatus) "project_occupied" else "received"
            R.string.voice_desktop_running -> "executing"
            R.string.voice_caller_waiting -> "caller_waiting"
            R.string.voice_caller_replied -> "waiting"
            R.string.agent_status_verifying -> "verifying"
            R.string.agent_task_status_waiting_approval -> "approval"
            R.string.agent_status_waiting_response -> "waiting"
            R.string.agent_status_paused -> "paused"
            R.string.agent_status_blocked -> "blocked"
            R.string.agent_status_failed, R.string.voice_desktop_failed -> "failed"
            R.string.agent_status_cancelled -> "cancelled"
            R.string.voice_task_reply -> if (partialStatus && change.partial) "partial_reply" else "reply"
            R.string.voice_desktop_stop_requested -> "stop_requested"
            R.string.voice_desktop_stop_received -> "stop_received"
            R.string.voice_desktop_timeout -> "timeout"
            R.string.voice_desktop_not_started, R.string.voice_desktop_expired -> "not_started"
            R.string.voice_desktop_interrupted -> "interrupted"
            R.string.voice_desktop_late_result -> "late_result"
            else -> "unknown"
        }
        if (fileStatus && change.delivery != null) return state + change.delivery.suffix
        return if (turn in storedFiles) "${state}_stored" else state
    }

    fun stopDesktop(turn: String) {
        val item = active[turn]?.takeIf { it.target == "desktop" } ?: return
        if (VoiceTaskRoute.isDirect(turn)) {
            unresolved[turn] = R.string.voice_desktop_stop_requested
            record(turn, Change(item.token, R.string.voice_desktop_stop_requested, item.goal))
            return
        }
        active.remove(turn)
        val change = Change(item.token, R.string.voice_desktop_stop_requested, item.goal,
            received[turn].orEmpty(), "unconfirmed")
        stopped[turn] = change
        record(turn, change)
    }

    fun desktop(turn: String, label: Int) {
        if (VoiceTaskRoute.isDirect(turn) && label in setOf(R.string.voice_desktop_waiting, R.string.voice_desktop_sent)) {
            val previous = desktopChanges[turn]?.label
            if (previous != R.string.agent_task_status_accepted &&
                !(previous == R.string.voice_desktop_waiting && label == R.string.voice_desktop_sent)) return
        }
        if (VoiceTaskRoute.isDirect(turn) && label == R.string.voice_desktop_stop_requested &&
            unresolved[turn] == R.string.voice_desktop_stop_received) return
        if (label == R.string.voice_delivery_pending &&
            (!VoiceTaskRoute.isDirect(turn) || desktopChanges[turn]?.label !in setOf(
                R.string.agent_task_status_accepted, R.string.voice_desktop_waiting,
                R.string.voice_desktop_sent, R.string.agent_status_waiting_response))) return
        if (VoiceTaskRoute.isDirect(turn) && (label == R.string.voice_desktop_not_started ||
                label == R.string.voice_desktop_interrupted)) {
            // The authenticated outcome and local cancellation phase may arrive in either order.
            val prior = desktopChanges[turn] ?: return
            if (turn in replies || turn in completed || prior.label == R.string.voice_desktop_not_started ||
                prior.label == R.string.voice_desktop_interrupted) return
            active.remove(turn)
            dispatched.remove(turn)
            unresolved.remove(turn)
            val result = prior.copy(label = label, notice = "stopped", speechKey = "withdrawal:" + prior.token)
            stopped[turn] = result
            record(turn, result)
            return
        }
        if (desktopChanges[turn]?.label == R.string.voice_caller_waiting &&
            label in setOf(R.string.voice_desktop_received, R.string.voice_desktop_running)) return
        if (VoiceTaskRoute.isDirect(turn) && label == R.string.voice_desktop_unknown &&
            unresolved[turn] in setOf(R.string.voice_desktop_not_started, R.string.voice_desktop_interrupted,
                R.string.voice_desktop_stop_received)) return
        if (VoiceTaskRoute.isDirect(turn) && label == R.string.voice_desktop_received &&
            desktopChanges[turn]?.label in setOf(R.string.voice_desktop_running, R.string.agent_status_verifying)) return
        if (label in VoiceWindowGate.notices) {
            val item = active[turn] ?: return
            if (turn !in desktopChanges || turn in unresolved || turn in completed ||
                turn in replies || turn in stopped || turn in storedFiles ||
                VoiceDelegationLexicon.recordSource(item.goal).isNullOrBlank()) return
            active.remove(turn)
            val change = Change(item.token, R.string.agent_status_blocked, "", notice = "stopped",
                windowIssue = label)
            stopped[turn] = change
            record(turn, change)
            return
        }
        // Coverage is evidence about a source, not an answer or a terminal phase.
        if (label == R.string.voice_task_partial_reply) {
            if (turn in active && turn in desktopChanges) incompleteCoverage.add(turn)
            return
        }
        // Only local storage verification emits this signal. A file card alone proves nothing.
        if (label == R.string.desktop_document_received) {
            if (!VoiceTaskRoute.isDirect(turn) && turn in desktopChanges) storedFiles.add(turn)
            return
        }
        val stop = VoiceDesktopStop.State.values().any { it.label == label }
        if (stop) {
            stopped[turn]?.let { prior ->
                val previous = VoiceDesktopStop.State.values().firstOrNull { it.label == prior.label }
                val next = VoiceDesktopStop.State.values().first { it.label == label }
                if (previous != null && !VoiceDesktopStop.accepts(previous, next) &&
                    !(previous == VoiceDesktopStop.State.UNCONFIRMED && next == VoiceDesktopStop.State.RECEIVED)) return
                val updated = prior.copy(label = label, attachments = received[turn].orEmpty(),
                    notice = pending[turn]?.notice?.let { "unconfirmed" })
                stopped[turn] = updated
                record(turn, updated)
                return
            }
        }
        val item = active[turn] ?: return
        if (item.target == "phone") return
        if (stop) unresolved[turn] = label
        else if (VoiceTaskRoute.isDirect(turn) && label == R.string.voice_desktop_failed) {
            unresolved.remove(turn)
            dispatched.remove(turn)
        }
        else if (turn in unresolved) return
        else if (label == R.string.agent_status_verifying || label == R.string.voice_desktop_failed) dispatched.remove(turn)
        else dispatched.add(turn)
        record(turn, Change(item.token, label, item.goal, received[turn].orEmpty()))
    }

    fun phase(turn: String, phase: AgentPhase) {
        val item = active[turn] ?: return
        // Local planning and waiting are not evidence of remote execution or completion.
        if (VoiceTaskRoute.isDirect(turn) && phase == AgentPhase.COMPLETED) {
            completed.add(turn) // Close clarification, but wait for the correlated final reply.
            return
        }
        if (VoiceTaskRoute.isDirect(turn) && phase in setOf(AgentPhase.OBSERVING, AgentPhase.PLANNING,
                AgentPhase.EXECUTING, AgentPhase.WAITING_RESPONSE, AgentPhase.VERIFYING)) return
        if (desktopChanges[turn]?.label == R.string.voice_caller_waiting &&
            phase in setOf(AgentPhase.WAITING_RESPONSE, AgentPhase.PLANNING, AgentPhase.EXECUTING)) return
        if (phase in setOf(AgentPhase.COMPLETED, AgentPhase.FAILED, AgentPhase.BLOCKED, AgentPhase.CANCELLED))
            clockDispatches.remove(turn)
        if (phase == AgentPhase.COMPLETED) completed.add(turn)
        if (turn in dispatched && (phase == AgentPhase.WAITING_RESPONSE || phase == AgentPhase.EXECUTING)) return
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
        val unresolvedLabel = unresolved[turn] ?: R.string.voice_desktop_unknown.takeIf {
            turn in dispatched && notice == "stopped"
        }
        val shown = unresolvedLabel ?: label
        val issue = mailIssues[turn]?.takeIf {
            (phase == AgentPhase.FAILED || phase == AgentPhase.BLOCKED) &&
                (unresolvedLabel == null || unresolvedLabel == R.string.voice_desktop_unknown)
        }
        val status = Change(item.token, shown, item.goal, received[turn].orEmpty(),
            if (notice == "stopped" && unresolvedLabel != null) "unconfirmed" else notice, mailIssue = issue)
        if (notice == "stopped") stopped[turn] = status
        record(turn, status)
    }

    fun awaitingBody(turn: String): Boolean = turn in active && turn !in stopped &&
        turn !in mailIssues && !turn.startsWith(VoiceProjectTask.PREFIX)

    fun delivery(turn: String) = replies[turn]?.delivery

    fun filesChecked(turn: String, before: VoiceFileDelivery, after: VoiceFileDelivery) {
        val reply = replies[turn] ?: return
        if (before === after || reply.delivery !== before || desktopChanges[turn] !== reply) return
        val updated = reply.copy(delivery = after, notice = pending[turn]?.notice)
        replies[turn] = updated
        record(turn, updated)
    }

    fun entries(entries: List<AgentTranscriptEntry>): Set<String> {
        if (active.isEmpty() && replies.isEmpty() && stopped.isEmpty()) return emptySet()
        val inspect = mutableSetOf<String>()
        for (entry in entries) {
            val turn = entry.turnId
            if (turn.startsWith(VoiceProjectTask.PREFIX)) continue // Only the matched receipt may finish it.
            val previous = replies[turn]
            val storageReceipt = entry.isDesktopStorageReceipt
            if (storageReceipt && VoiceTaskRoute.isDirect(turn)) continue
            if (turn !in active && previous == null && !(storageReceipt && turn in stopped) ||
                entry.conversationId != conversation ||
                entry.sourceConversationId.isNotBlank() || entry.role != AgentTranscriptRole.ASSISTANT ||
                VoiceTaskRoute.owns(turn) && !storageReceipt &&
                    (entry.dedupeKey != AgentFinalResponseIdentity.dedupeKey(turn) || entry.collaborationJson.isNotBlank()) ||
                entry.id.startsWith("agent-stream-") || entry.dedupeKey.startsWith("delivery-failed:") ||
                entry.dedupeKey.startsWith("approval:") || entry.dedupeKey.startsWith("remote-approval:") ||
                AgentReplyWaitingIndicatorPolicy.isIndicator(entry)) continue
            // A recovery card can disappear when the original invocation resumes. It cannot
            // close that invocation, take its reply slot or become the body of a follow-up.
            if (AgentTranscriptLifecyclePolicy.isRecoverableFailureDedupeKey(entry.dedupeKey)) continue
            val blocks = AgentRichContentCodec.decode(entry.richOutputJson)
            if (blocks.any { it.type == AgentRichBlockType.APPROVAL }) continue
            val files = blocks.filter { it.type in CONTEXT_ARTIFACT_TYPES }
            val visuals = VoiceAnswerBlocks.readOnly(blocks)
            if (files.isEmpty() && !VoiceAnswerBlocks.hasResult(visuals) && !AgentTurnReceipt.isReplyText(entry)) continue
            // File cards and body text can arrive in separate transcript snapshots, in either order.
            val attachments = (previous?.attachments.orEmpty() + received[turn].orEmpty() + files).distinctBy {
                AgentDesktopArtifactStore.sourceUri(it).ifBlank { it.id.ifBlank { it.uri.ifBlank { it.title } } }
            }
            // A delayed receipt proves file storage only; it cannot answer or reopen a task.
            if (storageReceipt) {
                if (files.isEmpty() || attachments == received[turn] || attachments == previous?.attachments) continue
                received[turn] = attachments
                val current = previous ?: stopped[turn] ?: desktopChanges[turn]?.takeIf {
                    turn in unresolved || it.label == R.string.agent_task_status_waiting_approval ||
                        it.label == R.string.agent_status_paused || it.label == R.string.voice_desktop_failed
                } ?: Change(active.getValue(turn).token, R.string.desktop_document_received, files.first().title,
                    speechKey = "file:" + entry.dedupeKey)
                val updated = current.copy(attachments = attachments, notice = pending[turn]?.notice)
                if (previous != null) replies[turn] = updated
                record(turn, updated)
                continue
            }
            // The failure transcript can reach the UI before the planner's terminal phase.
            // It isn't a successful answer and must not be read aloud as arbitrary text.
            if (turn in mailIssues) {
                phase(turn, AgentPhase.FAILED)
                continue
            }
            if (turn in desktopChanges && AgentTurnReceipt.isReplyText(entry))
                answerBodies.putIfAbsent(turn, entry.text)
            val body = answerBodies[turn] ?: previous?.text?.takeIf { it.isNotBlank() } ?: entry.text.trim()
            val presentation = visuals.ifEmpty { previous?.visuals.orEmpty() }
            if (previous != null && previous.attachments == attachments && previous.text == body &&
                previous.visuals == presentation) continue
            val item = active.remove(turn)
            val delivery = VoiceFileDelivery.from(turn, attachments, previous?.delivery)
            if (delivery != null && delivery !== previous?.delivery) inspect.add(turn)
            val change = Change(item?.token ?: previous!!.token, R.string.voice_task_reply, body, attachments,
                if (item != null) "answered" else pending[turn]?.notice,
                partial = turn in incompleteCoverage && body.isNotBlank(), delivery = delivery,
                desktopRequest = previous?.desktopRequest ?: item?.goal?.takeIf { turn in desktopChanges },
                visuals = presentation)
            replies[turn] = change
            record(turn, change)
        }
        return inspect
    }

    val hasPending get() = pending.isNotEmpty()
    fun pendingReplies() = pending.values.filter { it.desktopRequest != null && it.text.isNotBlank() }
    fun drain(): List<Change> = pending.values.toList().also { pending.clear() }

    fun clear() {
        failures.clear()
        incompleteCoverage.clear()
        scheduled.clear()
        mailTurn = null
        promptedMail.clear()
        mailIssues.clear()
        desktopChanges.clear()
        storedFiles.clear()
        active.clear()
        pending.clear()
        replies.clear()
        answerBodies.clear()
        received.clear()
        stopped.clear()
        unresolved.clear()
        dispatched.clear()
        completed.clear()
        timers.clear()
        resumedAlerts.clear()
        latestTimerSpeech.clear()
        obsoleteReadouts.clear()
        clockDispatches.clear()
        phoneReceipts.clear()
    }
}

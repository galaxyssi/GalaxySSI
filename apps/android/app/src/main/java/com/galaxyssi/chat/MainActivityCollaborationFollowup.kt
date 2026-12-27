package com.galaxyssi.chat

import kotlinx.coroutines.runBlocking

/** Runs on the submission worker, before normal planners, attachment staging or history projection. */
internal fun MainActivity.routePinnedDesktopFollowup(submitted: CollaborationGroup, turnId: String, text: String,
    cancelled: () -> Boolean) {
    val chat = submitted.conversationId
    val turn = submitted.confirmedDesktopTurn
    val team = PinnedDesktopTeam.teamId(chat)
    val run = AgentTeamDispatchIds.supervisorRunId(team)
    val receipt = runCatching {
        check(!cancelled() && !runtimePlaintextCleared && !isDestroyed && !isFinishing &&
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false &&
            PinnedDesktopTeam.ordinary(agentTranscriptStore.conversation(chat)) &&
            AgentTurnAttachmentRegistry.current(turnId).isEmpty())
        val group = CollaborationGroupStore(this).load(chat)
        check(group == submitted && turn.isNotBlank())
        val checkpoint = AgentTeamExecutionLocations(this).state(run, chat, turn, turn).first
        val (snapshot, hasLiveHandle) = requireNotNull(globalSuperAgentRuntime.pinnedFollowupState(run))
        val intent = PinnedDesktopFollowup.intent(text)
        val control = AgentTeamDurableControl(this).get(run)
        val admission = PinnedDesktopTeam.inspectFollowup(this, chat, checkpoint.request.context[PinnedDesktopTeam.PIN] as? String,
            requestPresence = intent == AgentTeamUserControl.RUN || intent == null, cancelled = cancelled)
        val action = PinnedDesktopFollowup.decide(submitted, checkpoint, snapshot, admission.route, control, intent, hasLiveHandle)
        check(!cancelled())
        when (action) {
            PinnedDesktopFollowup.Action.UNAVAILABLE -> getString(if (admission.notice == R.string.desktop_followup_offline)
                admission.notice else R.string.desktop_followup_unmatched)
            PinnedDesktopFollowup.Action.FINISHED -> if (control == AgentTeamUserControl.STOP)
                getString(R.string.collaboration_cancelled) else agentTeamStateText(snapshot.state)
            PinnedDesktopFollowup.Action.RUNNING -> agentTeamStateText(snapshot.state)
            PinnedDesktopFollowup.Action.RESUME -> {
                check(globalSuperAgentRuntime.resumePinnedFollowup(checkpoint))
                getString(R.string.collaboration_resume_requested)
            }
            PinnedDesktopFollowup.Action.PAUSE -> {
                check(globalSuperAgentRuntime.pauseAgentTeam(run))
                getString(R.string.collaboration_team_paused)
            }
            PinnedDesktopFollowup.Action.STOP -> {
                check(globalSuperAgentRuntime.cancelAgentTeam(run))
                getString(R.string.collaboration_cancelled)
            }
            PinnedDesktopFollowup.Action.QUEUE -> {
                check(PinnedDesktopTeam.eligibleObjective(text))
                val people = CollaborationMentionPolicy.resolve(text, submitted.members).map { it.id }
                    .ifEmpty { listOf(submitted.coordinatorId) }
                // Address stable people across rounds. Do not use live adapter.sendMessage: it is not a pinned dispatch.
                val mailbox = EncryptedAgentTeamMailbox(this)
                mailbox.appendAll(people.map { person -> AgentTeamMessageEnvelope(
                    messageId = "desktop-update:$turnId:$person", teamId = team, supervisorRunId = run, conversationId = chat,
                    fromInstanceId = "user", toInstanceId = person, kind = AgentTeamMessageKind.USER_DIRECTIVE, text = text)
                })
                getString(R.string.collaboration_update_receipt, 0, people.size)
            }
        }
    }.getOrElse { getString(R.string.collaboration_update_failed) }
    agentContextBeforeTurn.remove(turnId)
    AgentTurnMentionRegistry.remove(turnId)
    AgentTurnAttachmentRegistry.remove(turnId)
    if (!cancelled()) agentTranscriptStore.append(AgentTranscriptRole.ASSISTANT, receipt,
        dedupeKey = "collaboration-update:$turnId", conversationId = chat, turnId = turnId, taskId = turnId)
    runOnUiThread {
        pendingAgentReplyIndicators.remove(turnId)
        if (!isFinishing && !isDestroyed) refreshAgentTranscriptWindow(chat)
    }
}

internal fun MainActivity.routeCollaborationFollowup(
    conversationId: String,
    turnId: String,
    goal: String,
    cancelled: () -> Boolean,
    continueNewTask: () -> Unit
) {
    agentRoutingExecutor.execute {
        if (cancelled()) return@execute
        val outcome = runCatching {
            // A group can change after ordinary submission; a prepared history projection has no Desktop pin.
            val group = CollaborationGroupStore(this).load(conversationId)
            if (!group?.confirmedDesktopTurn.isNullOrBlank()) return@runCatching getString(R.string.collaboration_update_failed)
            val active = globalSuperAgentRuntime.agentTeamSnapshots().filter { snapshot ->
                snapshot.conversationId == conversationId && (!snapshot.state.isTerminal || snapshot.paused ||
                    snapshot.state == AgentTeamExecutionState.INTERRUPTED) &&
                    snapshot.members.any { it.collaborationGroupId == conversationId }
            }.maxWithOrNull(compareBy<AgentTeamExecutionSnapshot> {
                it.members.any { member -> member.researchStage.isNotBlank() }
            }.thenBy { it.createdAtMillis }) ?: return@runCatching null
            when (AgentTeamControlIntent.parse(goal)) {
                AgentTeamUserControl.PAUSE -> {
                    globalSuperAgentRuntime.pauseAgentTeam(active.supervisorRunId)
                    return@runCatching getString(R.string.collaboration_team_paused)
                }
                AgentTeamUserControl.STOP -> {
                    globalSuperAgentRuntime.cancelAgentTeam(active.supervisorRunId)
                    return@runCatching getString(R.string.collaboration_cancelled)
                }
                AgentTeamUserControl.RUN -> if (active.paused || active.goalDisposition == "blocked") {
                    check(globalSuperAgentRuntime.resumeAgentTeam(active.supervisorRunId))
                    return@runCatching getString(R.string.collaboration_resume_requested)
                }
                null -> Unit
            }
            val requested = AgentTurnMentionRegistry.peek(turnId)
            val respondents = CollaborationFollowupPolicy.respondents(requireNotNull(group), goal, requested)
            val directive = requested.firstOrNull()?.collaborationGoalInput?.reviewText(goal) ?: goal
            val selected = respondents.mapTo(hashSetOf()) { it.instanceId }
            val recipients = active.members.filter {
                (it.memberId in selected || it.personId in selected) && it.canReceiveTeamMessage(active.state)
            }.groupBy { it.personId }.values.map { stages ->
                stages.firstOrNull { it.status == AgentSubagentStatus.RUNNING } ?: stages.first()
            }.ifEmpty { if (active.goalDisposition in setOf("continue", "blocked"))
                active.members.filter { it.memberId == active.primaryMemberId } else emptyList() }
            runBlocking {
                recipients.forEach { recipient ->
                    if (cancelled()) return@forEach
                    globalSuperAgentRuntime.sendAgentTeamMessage(active.supervisorRunId, recipient.memberId, directive)
                }
            }
            if (active.goalDisposition == "blocked" && recipients.isNotEmpty())
                globalSuperAgentRuntime.resumeAgentTeam(active.supervisorRunId)
            if (cancelled()) return@execute
            val base = agentContextBeforeTurn[turnId]
                ?: agentTranscriptStore.context(conversationId, excludeTurnId = turnId)
            agentContextBeforeTurn[turnId] = CollaborationFollowupPolicy.context(base, active)
            AgentTurnMentionRegistry.put(turnId, respondents)
            null
        }
        val receipt = outcome.getOrElse { it.message?.takeIf(String::isNotBlank)
            ?: getString(R.string.collaboration_update_failed) }
        if (receipt == null) {
            runOnUiThread { if (!isFinishing && !isDestroyed && !cancelled()) continueNewTask() }
            return@execute
        }
        agentTranscriptStore.append(AgentTranscriptRole.ASSISTANT, receipt,
            dedupeKey = "collaboration-update:$turnId", conversationId = conversationId, turnId = turnId, taskId = turnId)
        AgentTurnMentionRegistry.remove(turnId)
        AgentTurnAttachmentRegistry.remove(turnId)
        runOnUiThread {
            pendingAgentReplyIndicators.remove(turnId)
            if (!isFinishing && !isDestroyed) refreshAgentTranscriptWindow(conversationId)
        }
    }
}

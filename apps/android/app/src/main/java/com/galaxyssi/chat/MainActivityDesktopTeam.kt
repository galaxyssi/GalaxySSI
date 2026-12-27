package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.widget.Toast
import com.galaxyssi.chat.PinnedDesktopTeam.Destination
import java.util.UUID

internal fun MainActivity.reviewDesktopTeam(source: AgentConversation, text: String, objective: String, hasExtras: Boolean,
    goalInput: CollaborationGoalInput? = null) {
    val review = conversationWindow.teamReview
    val revision = review.revision
    val selected = AgentModelSelectionSettings.selection(this, source.id)
    fun ownsDraft() = !isFinishing && !isDestroyed && !runtimePlaintextCleared && conversationWindow.visible &&
        activeMainTab == PAGE_AGENT && this !is ScreenAssistantChatActivity && !conversationWindow.openingWindow &&
        conversationWindow.conversationId == source.id &&
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        review.revision == revision && agentTranscriptStore.activeConversation().id == source.id &&
        agentGoalInput.text.toString().trim() == text && !initialAgentHydrationPending
    fun notice(id: Int) {
        if (!ownsDraft()) return
        if (id != R.string.desktop_team_update) {
            Toast.makeText(this, id, Toast.LENGTH_LONG).show()
            return
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.auto_goal_team_title).setMessage(id)
            .setPositiveButton(android.R.string.ok, null).create()
        review.dialog = dialog
        dialog.setOnDismissListener { if (review.dialog === dialog) review.dialog = null }
        dialog.show()
    }
    fun eligible(): Boolean {
        if (!ownsDraft()) return false
        if (hasExtras || agentInputAttachments.isNotEmpty() || AgentMentionText.selections(agentGoalInput.text).isNotEmpty()) {
            notice(R.string.auto_goal_team_extras); return false
        }
        if (!PinnedDesktopTeam.ordinary(agentTranscriptStore.conversation(source.id))) {
            notice(R.string.auto_goal_team_chat); return false
        }
        if (AgentModelSelectionSettings.selection(this, source.id) != selected) {
            notice(R.string.auto_goal_team_route_changed); return false
        }
        return true
    }
    if (!eligible()) return
    if (!PinnedDesktopTeam.eligibleObjective(objective)) {
        notice(R.string.auto_goal_team_health); return
    }
    fun inspect(done: (PinnedDesktopTeam.Admission, Destination) -> Unit) {
        agentSubmissionExecutor.execute {
            val admission = runCatching { PinnedDesktopTeam.inspect(applicationContext, source.id) }
                .getOrDefault(PinnedDesktopTeam.Admission())
            val destination = runCatching { PinnedDesktopTeam.destination(applicationContext, agentTranscriptStore, source.id) }.getOrNull()
            runOnUiThread {
                if (eligible()) {
                    if (destination == null) notice(R.string.desktop_team_unavailable)
                    else done(admission, destination)
                }
            }
        }
    }
    inspect { admission, destination ->
        val route = admission.route
        if (route == null) { notice(admission.notice); return@inspect }
        val consent = PinnedDesktopTeam.Review(source.id, revision, text, route)
        val dialog = AlertDialog.Builder(this).setTitle(R.string.auto_goal_team_title)
            .setMessage(getString(if (destination == Destination.CURRENT_DRAFT) R.string.desktop_team_confirm_here
                else R.string.desktop_team_confirm, route.desktop, route.model,
                getString(route.effort.labelResource()), goalInput?.reviewText(objective) ?: objective,
                collaborationSizeLabel(objective, goalInput)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.auto_goal_team_run) { _, _ ->
                if (eligible()) inspect confirm@{ checked, current ->
                    if (destination != current) { notice(R.string.desktop_team_unavailable); return@confirm }
                    if (!consent.claim(agentTranscriptStore.activeConversation().id, review.revision,
                            agentGoalInput.text.toString().trim(), checked.route)) { notice(checked.notice); return@confirm }
                    agentSubmissionExecutor.execute {
                        runCatching {
                            launchConfirmedDesktopTeam(source.id, destination, route, objective, goalInput = goalInput,
                                stillConfirmed = { review.revision == revision &&
                                    AgentModelSelectionSettings.selection(this, source.id) == selected },
                                show = { id ->
                                    if (ownsDraft() && agentInputAttachments.isEmpty()) {
                                        agentGoalInput.setText("")
                                        conversationWindow.save()
                                        if (id != source.id) openAgentConversation(id) else refreshAgentConversationHeader()
                                        refreshCollaborationStrip()
                                        refreshAgentTranscriptWindow(id)
                                    }
                                })
                        }.onFailure { runOnUiThread { notice(R.string.auto_goal_team_error) } }
                    }
                }
            }.create()
        review.dialog = dialog
        dialog.setOnDismissListener { if (review.dialog === dialog) review.dialog = null }
        dialog.show()
    }
}

internal fun MainActivity.launchConfirmedDesktopTeam(source: String, destination: Destination,
    route: PinnedDesktopTeam.Route, objective: String, stillConfirmed: () -> Boolean, show: (String) -> Unit,
    voiceContact: String? = null, turn: String = UUID.randomUUID().toString(), goalInput: CollaborationGoalInput? = null) {
    val current = if (voiceContact == null) PinnedDesktopTeam.inspect(applicationContext, source)
        else PinnedDesktopTeam.inspectVoice(applicationContext, source, voiceContact)
    check(stillConfirmed() && current.route == route)
    val selection = AgentModelSelection(AgentModelSelectionMode.MANUAL, route.target, route.model,
        route.desktop, route.effort)
    val names = CollaborationGroupStore.names(this)
    fun create(id: String) = CollaborationGroupStore(this).create(
        PinnedDesktopTeam.newGroup(id, turn, route, names, objective, goalInput?.teamSize))
    var claimed: CollaborationGroup? = null
    if (voiceContact == null) {
        check(PinnedDesktopTeam.destination(applicationContext, agentTranscriptStore, source) {
            check(destination == Destination.CURRENT_DRAFT && stillConfirmed())
            claimed = create(source)
        } == destination)
    } else {
        check(destination == Destination.SEPARATE && route.target == voiceContact &&
            PinnedDesktopTeam.eligibleObjective(objective) &&
            PinnedDesktopTeam.destination(applicationContext, agentTranscriptStore, source) != null)
    }
    val group = claimed ?: run {
        check(destination == Destination.SEPARATE && stillConfirmed())
        create(agentTranscriptStore.createAgentConversation(getString(R.string.desktop_team_name), initialSelection = selection).id)
    }
    val id = group.conversationId
    val members = group.requested(emptyList()).let { goalInput?.select(it) ?: it }
    val seed = requireNotNull(CollaborationRoutingPolicy.seed(turn, members)).let {
        it.copy(parameters = it.parameters + mapOf(PinnedDesktopTeam.PIN to route.digest,
            "manual_target_locked" to "true", "manual_model_id" to route.model,
            "agent_model_id" to route.model, "agent_reasoning_effort" to route.effort.wireValue))
    }
    AgentTurnReceipt.begin(this, id, turn, selection, voice = voiceContact != null)
    check(agentTranscriptStore.append(AgentTranscriptRole.USER, objective, "desktop-team:$turn",
        conversationId = id, turnId = turn, taskId = turn))
    agentTurnGoals[turn] = objective
    runOnUiThread { show(id) }
    executeConcurrentAgentGoal(objective, AgentConversationContext(id, "", emptyList(), false),
        id, turn, deterministicAction = seed, confirmedGroupMembers = members)
}

package com.galaxyssi.chat

import android.app.AlertDialog
import android.widget.Toast
import com.galaxyssi.chat.PinnedDesktopTeam.Destination

/** Use the existing team channel inventory. Never substitute an unconfirmed desktop or a different model. */
internal fun MainActivity.reviewAutomaticCollaboration(chat: AgentConversation, goal: String, input: CollaborationGoalInput) {
    val source = chat.id
    val selection = AgentModelSelectionSettings.selection(this, source)
    val review = conversationWindow.teamReview
    val revision = review.revision
    fun ready() = goalDraftReady(source, goal, revision) && AgentModelSelectionSettings.selection(this, source) == selection
    fun routes(): List<GoalRoute> {
        val blocked = EncryptedAgentDataDisclosureStore(this).blockedDestinationIds()
        val localOnly = AgentTaskBudgetStore(this).load().profile == AgentTaskBudgetProfile.PRIVATE
        return eligibleTeamRoutes(selection, ConversationGoalRunner.routes(this, source)).filter {
            it.target !in blocked && (!localOnly || it.target == "local-llm")
        }
    }
    fun background(block: () -> Unit) {
        agentSubmissionExecutor.execute {
            runCatching(block).onFailure {
                runOnUiThread { if (ready()) Toast.makeText(this, R.string.auto_goal_team_error, Toast.LENGTH_LONG).show() }
            }
        }
    }
    fun show(builder: AlertDialog.Builder) {
        val dialog = builder.create()
        review.dialog = dialog
        dialog.setOnDismissListener { if (review.dialog === dialog) review.dialog = null }
        dialog.show()
    }
    fun confirm(route: GoalRoute, destination: Destination) {
        if (!ready()) return
        val message = if (destination == Destination.CURRENT_DRAFT) R.string.collaboration_goal_confirm
            else R.string.collaboration_goal_confirm_separate
        show(AlertDialog.Builder(this).setTitle(R.string.collaboration_goal_input)
            .setMessage(getString(message, route.label, input.reviewText(goal)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.auto_goal_team_run) { _, _ ->
                if (!ready()) return@setPositiveButton
                background {
                    if (route !in routes() || AgentModelSelectionSettings.selection(this, source) != selection) {
                        runOnUiThread { if (ready()) Toast.makeText(this, R.string.auto_goal_team_route_changed, Toast.LENGTH_LONG).show() }
                        return@background
                    }
                    val names = CollaborationGroupStore.names(this)
                    fun create(id: String): CollaborationGroup {
                        check(review.revision == revision)
                        val members = names.take(2).map { name ->
                            CollaborationMember(name = name, agentId = route.target, providerLabel = route.label, modelId = route.model)
                        }
                        return CollaborationGroupStore(this).create(CollaborationGroup(id, members))
                    }
                    var claimed: CollaborationGroup? = null
                    check(PinnedDesktopTeam.destination(this, agentTranscriptStore, source) {
                        check(destination == Destination.CURRENT_DRAFT)
                        claimed = create(source)
                    } == destination)
                    val group = claimed ?: run {
                        check(destination == Destination.SEPARATE && review.revision == revision)
                        create(agentTranscriptStore.createAgentConversation(getString(R.string.collaboration_goal_input),
                            initialSelection = AgentModelSelection(AgentModelSelectionMode.MANUAL, route.target,
                                route.model, route.label)).id)
                    }
                    runOnUiThread {
                        if (!ready() || CollaborationGroupStore.cached(group.conversationId) != group) return@runOnUiThread
                        if (group.conversationId != source) {
                            openAgentConversation(group.conversationId)
                            if (agentTranscriptStore.activeConversation().id != group.conversationId) return@runOnUiThread
                            agentGoalInput.setText(goal)
                        }
                        refreshCollaborationStrip()
                        submitAgentGoal(collaborationInput = input)
                    }
                }
            })
    }
    background {
        val destination = PinnedDesktopTeam.destination(this, agentTranscriptStore, source)
        val available = routes()
        runOnUiThread {
            if (!ready()) return@runOnUiThread
            when {
                destination == null -> Toast.makeText(this, R.string.auto_goal_team_chat, Toast.LENGTH_LONG).show()
                available.isEmpty() -> Toast.makeText(this, R.string.auto_goal_team_no_route, Toast.LENGTH_LONG).show()
                available.size == 1 -> confirm(available.single(), destination)
                else -> show(AlertDialog.Builder(this).setTitle(R.string.auto_goal_team_choose)
                    .setItems(available.map(GoalRoute::label).toTypedArray()) { _, index -> confirm(available[index], destination) }
                    .setNegativeButton(android.R.string.cancel, null))
            }
        }
    }
}

package com.galaxyssi.chat

import android.app.KeyguardManager
import android.content.Context
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.galaxyssi.chat.ui.AgentComposerUiPolicy

private class GoalModeSelection(context: Context) {
    private val prefs = context.getSharedPreferences("collaboration_goal_input", Context.MODE_PRIVATE)
    var mode: CollaborationInputMode
        get() = CollaborationInputMode.stored(prefs.getString("mode", null))
        set(value) { prefs.edit().putString("mode", value.name).apply() }
}

internal fun Context.collaborationSizeLabel(goal: String, input: CollaborationGoalInput?): String =
    input?.teamSize?.let { getString(R.string.collaboration_size_fixed, it) }
        ?: getString(R.string.collaboration_size_initial, CollaborationDecisionCouncil.initialSize(goal))

internal fun CollaborationGoalInput.reviewText(goal: String): String =
    listOf(goal, mode.phrase, decisions).filter(String::isNotBlank).joinToString("\n\n")

// Only the conversation refresh needs to look up eligibility in the store.
internal fun MainActivity.updateCollaborationGoalVisibility(eligible: Boolean? = null) {
    val button = findViewById<View>(R.id.agentCollaborationGoal) ?: return
    if (eligible != null) button.isEnabled = eligible
    val draft = agentGoalInput.text
    val visible = AgentComposerUiPolicy.showCollaboration(button.isEnabled, draft,
        agentInputAttachments.isNotEmpty(), AgentMentionText.selections(draft).isNotEmpty())
    button.visibility = if (visible) View.VISIBLE else View.GONE
}

internal fun MainActivity.installCollaborationGoalControl() {
    if (this is ScreenAssistantChatActivity) return
    val row = findViewById<LinearLayout>(R.id.agentComposerRow) ?: return
    if (row.findViewById<View>(R.id.agentCollaborationGoal) != null) return
    val button = ImageButton(this).apply {
        id = R.id.agentCollaborationGoal
        visibility = View.GONE
        isEnabled = false
        contentDescription = getString(R.string.collaboration_goal_input)
        tooltipText = contentDescription
        setImageResource(R.drawable.ic_atlas_network)
        setColorFilter(getColor(R.color.composer_send_icon))
        setBackgroundResource(R.drawable.bg_composer_collaboration)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(13), dp(16), dp(13), dp(16))
        setOnClickListener {
            val chat = agentTranscriptStore.activeConversation()
            val text = agentGoalInput.text.toString().trim()
            if (text.isBlank()) return@setOnClickListener
            if (!ensureCollaborationLoaded(chat.id) {
                    if (agentTranscriptStore.activeConversation().id == chat.id && agentGoalInput.text.toString().trim() == text)
                        showCollaborationGoalEditor(chat, text)
                }) return@setOnClickListener
            showCollaborationGoalEditor(chat, text)
        }
    }
    row.addView(button, row.indexOfChild(findViewById<View>(R.id.agentPrimaryActionSlot)),
        LinearLayout.LayoutParams(dp(48), dp(54)))
}

internal fun MainActivity.offerCollaborationGoal(chat: AgentConversation, goal: String): Boolean {
    val mode = CollaborationInputMode.requested(goal) ?: return false
    if (!PinnedDesktopTeam.ordinary(chat) || !PinnedDesktopTeam.eligibleObjective(goal) ||
        AgentLocalControlCommandPolicy.matches(goal)) return false
    showCollaborationGoalEditor(chat, goal, mode)
    return true
}

internal fun MainActivity.goalDraftReady(id: String, text: String, revision: Long): Boolean =
    !isDestroyed && !isFinishing && !runtimePlaintextCleared && !initialAgentHydrationPending &&
        activeMainTab == PAGE_AGENT && conversationWindow.visible && !conversationWindow.openingWindow &&
        conversationWindow.teamReview.revision == revision && agentTranscriptStore.activeConversation().id == id &&
        PinnedDesktopTeam.ordinary(agentTranscriptStore.conversation(id)) &&
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        agentGoalInput.text.toString().trim() == text && agentInputAttachments.isEmpty() &&
        AgentMentionText.selections(agentGoalInput.text).isEmpty()

private fun MainActivity.showCollaborationGoalEditor(chat: AgentConversation, text: String,
    requested: CollaborationInputMode? = null) {
    val review = conversationWindow.teamReview
    val group = CollaborationGroupStore.cached(chat.id)
    fun unavailable() = Toast.makeText(this, R.string.collaboration_goal_unavailable, Toast.LENGTH_LONG).show()
    if (!goalDraftReady(chat.id, text, review.revision) || !group?.confirmedDesktopTurn.isNullOrBlank()) {
        unavailable()
        return
    }
    review.invalidate()
    val revision = review.revision
    val selection = GoalModeSelection(this)
    val dialog = CollaborationGoalSheet(this, text, requested ?: selection.mode, group != null)
    review.dialog = dialog
    dialog.setOnDismissListener { if (review.dialog === dialog) review.dialog = null }
    dialog.show()
    dialog.submit.setOnClickListener {
        if (!goalDraftReady(chat.id, text, revision) || group != CollaborationGroupStore.cached(chat.id)) {
            dialog.dismiss()
            return@setOnClickListener
        }
        val goal = dialog.objective.text.toString().trim()
        if (goal.isEmpty()) {
            dialog.objective.error = getString(R.string.agent_empty_goal)
            return@setOnClickListener
        }
        val input = dialog.input() ?: return@setOnClickListener
        if (!PinnedDesktopTeam.eligibleObjective(goal) || !PinnedDesktopTeam.eligibleObjective(input.reviewText(goal)) ||
            AgentLocalControlCommandPolicy.matches(goal) || AgentTeamControlIntent.parse(goal) != null ||
            AutoGoalTeamCommand.parse(goal) == AutoGoalTeamCommand.Stop) {
            unavailable()
            return@setOnClickListener
        }
        if (group != null && group.requested(emptyList()).size < 2) {
            Toast.makeText(this, R.string.collaboration_no_active_members, Toast.LENGTH_LONG).show()
            return@setOnClickListener
        }
        selection.mode = input.mode
        dialog.dismiss()
        if (text != goal) agentGoalInput.setText(goal)
        when {
            group != null -> submitAgentGoal(collaborationInput = input)
            PinnedDesktopTeam.manualCodex(AgentModelSelectionSettings.selection(this, chat.id)) ->
                reviewDesktopTeam(chat, goal, goal, hasExtras = false, goalInput = input)
            else -> reviewAutomaticCollaboration(chat, goal, input)
        }
    }
}

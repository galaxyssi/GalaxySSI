package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.text.InputFilter
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

private class GoalModeSelection(context: Context) {
    private val prefs = context.getSharedPreferences("collaboration_goal_input", Context.MODE_PRIVATE)
    var mode: CollaborationInputMode
        get() = CollaborationInputMode.stored(prefs.getString("mode", null))
        set(value) { prefs.edit().putString("mode", value.name).apply() }
}

internal fun CollaborationGoalInput.reviewText(goal: String): String =
    listOf(goal, mode.phrase, decisions).filter(String::isNotBlank).joinToString("\n\n")

internal fun MainActivity.installCollaborationGoalControl() {
    if (this is ScreenAssistantChatActivity) return
    val row = findViewById<LinearLayout>(R.id.agentComposerRow) ?: return
    if (row.findViewById<View>(R.id.agentCollaborationGoal) != null) return
    val button = ImageButton(this).apply {
        id = R.id.agentCollaborationGoal
        contentDescription = getString(R.string.collaboration_goal_input)
        tooltipText = contentDescription
        setImageResource(R.drawable.ic_hub_groups)
        setColorFilter(getColor(R.color.text_primary))
        setBackgroundResource(android.R.color.transparent)
        setOnClickListener {
            val chat = agentTranscriptStore.activeConversation()
            val text = agentGoalInput.text.toString().trim()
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
    var mode = requested ?: selection.mode
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    fun field(label: Int, limit: Int) = EditText(this).apply {
        setHint(label)
        minLines = 1
        maxLines = 5
        filters = arrayOf(InputFilter.LengthFilter(limit))
    }
    val objective = field(R.string.collaboration_goal_objective, maxOf(4000, text.length)).apply { setText(text) }
    body.addView(objective)
    val choices = RadioGroup(this)
    val hint = TextView(this).apply { setPadding(0, dp(4), 0, dp(12)) }
    val result = field(R.string.collaboration_goal_result, 360)
    val limits = field(R.string.collaboration_goal_limits, 360)
    body.addView(choices)
    body.addView(hint)
    body.addView(result)
    body.addView(limits)
    val options = listOf(
        Triple(CollaborationInputMode.GUIDED, R.string.collaboration_goal_guided, R.string.collaboration_goal_guided_hint),
        Triple(CollaborationInputMode.AUTO, R.string.collaboration_goal_auto, R.string.collaboration_goal_auto_hint),
        Triple(CollaborationInputMode.DELEGATED, R.string.collaboration_goal_delegate, R.string.collaboration_goal_delegate_hint)
    )
    options.forEach { (_, label, _) ->
        choices.addView(RadioButton(this).apply { id = View.generateViewId(); setText(label); minHeight = dp(48) })
    }
    choices.setOnCheckedChangeListener { buttons, checked ->
        val option = options.getOrNull(buttons.indexOfChild(buttons.findViewById<View>(checked)))
            ?: return@setOnCheckedChangeListener
        mode = option.first
        hint.setText(option.third)
        result.visibility = if (mode == CollaborationInputMode.GUIDED) View.VISIBLE else View.GONE
        limits.visibility = result.visibility
    }
    choices.check(choices.getChildAt(options.indexOfFirst { it.first == mode }).id)
    val dialog = AlertDialog.Builder(this).setTitle(R.string.collaboration_goal_input)
        .setView(ScrollView(this).apply { addView(body) })
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(if (group == null) R.string.collaboration_goal_next else R.string.common_send, null).create()
    review.dialog = dialog
    dialog.setOnDismissListener { if (review.dialog === dialog) review.dialog = null }
    dialog.show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        if (!goalDraftReady(chat.id, text, revision) || group != CollaborationGroupStore.cached(chat.id)) {
            dialog.dismiss()
            return@setOnClickListener
        }
        val goal = objective.text.toString().trim()
        if (goal.isEmpty()) {
            objective.error = getString(R.string.agent_empty_goal)
            return@setOnClickListener
        }
        val decisions = if (mode != CollaborationInputMode.GUIDED) "" else listOf(result, limits)
            .filter { it.text.isNotBlank() }.joinToString("\n") { "${it.hint} ${it.text.toString().trim()}" }
        val input = CollaborationGoalInput(mode, decisions)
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
        selection.mode = mode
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

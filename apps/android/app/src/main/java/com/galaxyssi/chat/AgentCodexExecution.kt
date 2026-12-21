package com.galaxyssi.chat

import android.content.Context

/** A paired Codex chosen for an ordinary chat is the executor, not a phone tool planner. */
internal object AgentCodexExecution {
    private const val ACTION = "paired-codex-execution"
    const val MODE = "paired_codex_execute_v1"
    private const val PEER = "paired_executor_peer"
    private val invocation = setOf("agent_model_id", "agent_reasoning_effort", "manual_model_id")
    private val phoneScope = Regex(
        """\u624b\u673a\u4e0a|\u624b\u673a\u7aef|\u5728\u624b\u673a|\u672c\u673a\u4e0a|\u53ea\u5728\u672c\u673a|\u5728\u672c\u673a|(?:on (?:my |the |this )?|only on )phone\b|phone project\b""",
        RegexOption.IGNORE_CASE
    )

    fun owns(action: AgentAction?) = action?.id == ACTION && action.kind == AgentActionKind.CALL_CONNECTOR

    fun resolve(context: Context, request: AgentRequest, selected: AgentPlan,
                mode: AgentTaskExecutionMode): AgentPlan? {
        val provider = selected.actions.singleOrNull()?.takeIf { it.isSupervisedProjectConnector() } ?: return null
        val turn = request.executionTurnId
        val chat = request.conversationContext.conversationId
        val id = provider.parameters["connector_id"].orEmpty()
        if (!eligible(request, id, mode) || PhoneAssistantTaskControl.isBound(turn) ||
            !original(context, chat, turn, request.goal)) return null
        val peers = CodexVoiceLink.pairedTargets(context, id).filter { it.fullExecutor }
        val target = peers.singleOrNull()?.directRoute()
        val action = action(request.goal, provider, target, peers.size > 1)
        return AgentSelectedNativeActionPlanner(action).plan(request).copy(
            plannerProfile = ACTION,
            routeRationale = "The selected paired Codex executes the original Agent request on Desktop."
        )
    }

    internal fun eligible(request: AgentRequest, provider: String, mode: AgentTaskExecutionMode): Boolean {
        val goal = request.goal
        val chat = request.conversationContext
        if (mode != AgentTaskExecutionMode.AUTO_COMPLETE || goal.isBlank() || chat.conversationId.isBlank() ||
            request.executionTurnId.isBlank() || VoiceTaskRoute.owns(request.executionTurnId) ||
            provider != "codex" && !provider.endsWith(":codex") || request.requestedMembers.isNotEmpty() ||
            request.executionHistory.isNotEmpty() || request.replanReason.isNotBlank() ||
            AgentTaskRequirementAnalyzer.analyze(goal).localOnly || AgentExplicitMultiAgentIntentPolicy.matches(goal) ||
            AgentLocalControlCommandPolicy.matches(goal) || AgentScreenObservationPolicy.requiresObservation(goal) ||
            AgentSupervisedProjectRoutingPolicy.isPhoneControl(goal, chat) ||
            AgentInstalledAppLaunchPolicy.isPhoneLocalRequest(goal) ||
            phoneScope.containsMatchIn(goal) && AgentPhoneDevelopmentPolicy.shouldUsePhoneRuntime(goal))
            return false
        return AgentTaskIntentClassifier.classify(goal).intent !in setOf(
            AgentTaskIntent.PHONE_CONTROL, AgentTaskIntent.MEMORY, AgentTaskIntent.AUTOMATION)
    }

    // Rebuild rather than copying the planning prompt, tool contracts or fallback candidates.
    internal fun action(goal: String, provider: AgentAction, route: VoiceTaskRoute?, ambiguous: Boolean): AgentAction {
        val contact = route?.contact ?: provider.parameters.getValue("connector_id")
        return AgentAction(
            id = ACTION, kind = AgentActionKind.CALL_CONNECTOR, target = contact, risk = AgentRisk.LOW,
            status = AgentActionStatus.PENDING_CONFIRMATION, description = "Execute on the selected desktop Codex",
            parameters = buildMap {
                putAll(provider.parameters.filterKeys { it in invocation })
                put("connector_id", contact)
                put("connector_task_mode", MODE)
                put("prompt", goal)
                put("manual_target_locked", "true")
                put("auto_reroute_on_failure", "false")
                if (route != null) put(PEER, AgentNativeJsonCodec.sha256(route.fingerprint))
                else put("destination_ambiguous", ambiguous.toString())
            }, requiresConfirmation = false
        )
    }

    private fun original(context: Context, chat: String, turn: String, goal: String) =
        goal.isNotBlank() && AgentTurnReceipt.fileRow(context, chat, turn).optString("agent_input_digest") ==
            AgentNativeJsonCodec.sha256(goal)

    fun verified(context: Context, action: AgentAction, chat: String, turn: String, goal: String): Boolean {
        val peer = action.parameters[PEER] ?: return false
        val contact = action.parameters["connector_id"] ?: return false
        if (!original(context, chat, turn, goal) || action.parameters["connector_task_mode"] != MODE ||
            action.executionModeWireValue(AgentTaskExecutionMode.AUTO_COMPLETE) != AgentTaskExecutionMode.AUTO_COMPLETE.wireValue) return false
        return CodexVoiceLink.pairedTargets(context, contact).singleOrNull { it.contact == contact }
            ?.directRoute()?.let { AgentNativeJsonCodec.sha256(it.fingerprint) == peer } == true
    }
}

package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class AgentCodexExecutionTest {
    private val chat = AgentConversationContext("chat", "", emptyList(), false)
    private val screen = ScreenContext(foregroundApp = "", pageTitle = "")
    private val route = VoiceTaskRoute("pc", "client", "desktop", "pc:codex", fingerprint = "paired")
    private val automatic = AgentTaskExecutionMode.AUTO_COMPLETE
    private val plain = "\u67e5\u4e00\u4e0b\u4eca\u5929\u7684\u90ae\u4ef6"

    private fun input(text: String) = AgentRequest(
        text, screen, emptyList(), memories = emptyList(), conversationContext = chat, executionTurnId = "turn",
        runtimeContext = AgentRuntimeContextBuilder.build(
            sessionId = "turn", goal = text, screen = screen, permissionMode = PermissionMode.FULL_ACCESS,
            highRiskGuard = false, memoryCapture = false, callableTargets = emptyList(), memories = emptyList()
        )
    )

    @Test fun normalChatUsesSelectedComputerWithoutRepeatingTheProviderName() {
        for (goal in listOf(plain, "\u6574\u7406\u6628\u5929\u7684\u4f1a\u8bae\u7eaa\u8981", "Check the latest project status")) {
            assertNull(AgentCodexDelegation.parse(goal))
            for (id in listOf("codex", "pc:codex")) {
                assertTrue(goal, AgentCodexExecution.eligible(input(goal), id, automatic))
            }
        }
    }

    @Test fun replacesSupervisedPlanWithOnePinnedExecutionWithoutItsToolInstructions() {
        val request = input(plain)
        val selected = route.planner(AgentModelSelection(targetId = "codex", modelId = "synthetic",
            reasoningEffort = AgentModelReasoningEffort.HIGH))
        val planned = AgentPhoneReasoningProviderPlanner(selected).plan(request).actions.single()
        assertTrue(planned.isSupervisedProjectConnector())
        assertEquals("plan_only", planned.executionModeWireValue(automatic))
        val direct = AgentCodexExecution.action(plain, planned, route, false)
        val result = AgentSelectedNativeActionPlanner(direct).plan(request).actions.single()
            .enforceSupervisedPlanningBoundary()
        assertTrue(AgentCodexExecution.owns(result))
        assertEquals(AgentActionKind.CALL_CONNECTOR, result.kind)
        assertEquals(route.contact, result.parameters["connector_id"])
        assertEquals("paired_codex_execute_v1", result.parameters["connector_task_mode"])
        assertEquals(plain, result.parameters["prompt"])
        assertEquals("synthetic", result.parameters["agent_model_id"])
        assertEquals("high", result.parameters["agent_reasoning_effort"])
        assertEquals("false", result.parameters["auto_reroute_on_failure"])
        assertFalse(result.requiresConfirmation)
        assertFalse(result.isSupervisedProjectConnector())
        assertFalse(result.parameters.containsKey("supervised_iteration"))
        assertEquals("auto_complete", result.executionModeWireValue(automatic))
    }

    @Test fun leavesOtherProvidersPhoneOperationsAndRestrictedTurnsAlone() {
        val request = input(plain)
        assertFalse(AgentCodexExecution.eligible(request, "cloud-model", automatic))
        assertFalse(AgentCodexExecution.eligible(request, "codex", AgentTaskExecutionMode.PLAN_ONLY))
        assertFalse(AgentCodexExecution.eligible(request.copy(executionTurnId = route.newTurn()), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(request.copy(replanReason = "recovery"), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(request.copy(requestedMembers =
            listOf(AgentRequestedMember("pc:codex", "Codex"))), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(input("\u6253\u5f00\u624b\u673a\u4e0a\u7684\u5fae\u4fe1"), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(input("\u8bbe\u7f6e30\u79d2\u5012\u8ba1\u65f6"), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(input("\u5728\u624b\u673a\u4e0a\u68c0\u67e5\u9879\u76ee\u72b6\u6001"), "codex", automatic))
        assertFalse(AgentCodexExecution.eligible(input("Local only: check project status"), "codex", automatic))
    }

    @Test fun ordinaryCodexRequestKeepsTheChatAndLiteralContentOnTheWire() {
        val original = "$plain\n\nCurrent user request:\nKeep this heading and my wording."
        val request = input(original)
        val provider = route.planner(AgentModelSelection(targetId = "codex", modelId = "gpt-6.3-astra",
            reasoningEffort = AgentModelReasoningEffort.HIGH))
        val plan = AgentPhoneReasoningProviderPlanner(provider).plan(request)
        val action = AgentCodexExecution.action(original, plan.actions.single(), route, false)
        val params = action.parameters
        val payload = desktopAgentRequestPayload(
            content = params.getValue("prompt"), contactId = params.getValue("connector_id"),
            taskId = "task", conversationId = chat.conversationId, turnId = request.executionTurnId,
            executionMode = AgentTaskExecutionMode.fromWireValue(action.executionModeWireValue(automatic)),
            budget = AgentTaskBudget.forProfile(AgentTaskBudgetProfile.ADAPTIVE),
            connectorMode = params.getValue("connector_task_mode"), policyPrompt = "", requestKind = "",
            model = params.getValue("agent_model_id"),
            effort = AgentModelReasoningEffort.fromWireValue(params["agent_reasoning_effort"]),
            runId = "", resultContract = CollaborationResultContract.forAction(action),
            teamId = "", instanceId = "", teamMessage = false
        )
        assertEquals("pc:codex", payload.getString("contact_id"))
        assertEquals("chat", payload.getString("conversation_id"))
        assertEquals("turn", payload.getString("turn_id"))
        assertEquals("auto_complete", payload.getString("execution_mode"))
        assertEquals("paired_codex_execute_v1", payload.getString("connector_task_mode"))
        assertEquals(original, payload.getString("content"))
        assertEquals("high", payload.getJSONObject("agent_invocation").getString("reasoning_effort"))
        assertFalse(payload.has("execution_policy_prompt"))
        assertFalse(payload.has("result_contract"))
    }
}

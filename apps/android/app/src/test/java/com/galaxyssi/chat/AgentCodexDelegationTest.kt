package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class AgentCodexDelegationTest {
    private val request = AgentTranscriptEntry("u", AgentTranscriptRole.USER,
        "\u67e5\u770b\u4eca\u5929\u7684\u90ae\u4ef6", 1L, conversationId = "chat", turnId = "t")
    private val peer = CodexVoiceLink.Companion.PairedTarget(
        "desktop-a", "route", "desktop-a:codex", "Computer", "test-fingerprint", true
    )

    @Test fun explicitDestinationIsIndependentOfTaskAndKeepsOriginalWording() {
        for (text in listOf(
            "\u8bf7\u53d1\u7ed9Codex\uff0c\u67e5\u4e00\u4e0b\u90ae\u4ef6", "\u8bf7\u8ba9\u7535\u8111\u4e0a\u7684 Codex \u8fd0\u884c\u5355\u5143\u6d4b\u8bd5",
            "\u628a\u521a\u624d\u7684\u6587\u6863\u4ea4\u7ed9Codex\u6267\u884c", "\u6574\u7406\u76ee\u5f55\uff0c\u8ba9Codex\u6267\u884c", "\u8bf7\u628a\u6700\u65b0\u7684\u65e5\u5fd7\u4ea4\u7ed9 Codex \u5904\u7406",
            "\u8ba9Codex\u67e5\u4e00\u4e0b\u6628\u5929\u53d1\u751f\u4e86\u4ec0\u4e48", "\u6574\u7406\u4e00\u4e0b\u76ee\u5f55\uff0c \u8ba9 Codex \u6765\u6267\u884c",
            "\u8bf7\u8ba9Codex\u6253\u5f00\u7f51\u9875", "\u53d1\u9001\u7ed9\u7535\u8111\u4e0a\u7684Codex\uff1a\u5199\u4e00\u4e2a\u6458\u8981", "\u8bf7Codex\u8dd1\u4e00\u4e0b\u6d4b\u8bd5",
            "ask Codex to run the tests", "/codex Run this:\n  echo 123", "@Codex: Find the quote"
        )) {
            val route = AgentCodexDelegation.parse(text)
            assertEquals(text, AgentCodexDelegation.CURRENT, route)
            assertEquals(text, route!!.instruction(text, "chat", request))
        }
    }

    @Test fun oneSelectedCodexMentionDoesNotTurnIntoMultiAgentPlanning() {
        val selected = AgentRequestedMember(peer.contact, "Work Codex")
        val other = AgentRequestedMember("other-agent", "Codex")
        val text = "@Work Codex Run the tests"
        val route = AgentCodexDelegation.parse(text, listOf(selected))
        assertEquals(AgentCodexDelegation.CURRENT, route)
        assertEquals(text, route!!.instruction(text, "chat", null))
        assertNull(AgentCodexDelegation.parse("@Codex Run the tests", listOf(other)))
        assertNull(AgentCodexDelegation.parse(text, listOf(selected, other)))
    }

    @Test fun followUpCarriesOnlyOriginalUserRequest() {
        for (text in listOf("\u53d1\u7ed9Codex,\u8ba9Codex\u53bb\u67e5", "\u53d1\u7ed9 Codex\uff0c\u8ba9 Codex \u53bb\u67e5", "\u53d1\u7ed9Codex\u6267\u884c",
                "\u628a\u4e0a\u4e00\u6761\u4ea4\u7ed9Codex", "ask Codex to do it")) {
            val route = AgentCodexDelegation.parse(text)
            assertEquals(text, AgentCodexDelegation.PREVIOUS, route)
            assertEquals(text + "\n\nPrevious user request in this conversation:\n" + request.text,
                route!!.instruction(text, "chat", request))
        }
    }

    @Test fun followUpNeverReplaysAnotherConversationOrPreviouslyDispatchedTask() {
        val text = "\u53d1\u7ed9Codex\u6267\u884c"
        val route = AgentCodexDelegation.parse(text)!!
        for (entry in listOf(null, request.copy(conversationId = "other"),
                request.copy(role = AgentTranscriptRole.ASSISTANT), request.copy(sourceEntryId = "foreign"),
                request.copy(sourceConversationId = "other"), request.copy(richOutputJson = "file"),
                request.copy(turnId = VoiceTaskRoute.newDirectTurn()), request.copy(text = text))) {
            assertNull(route.instruction(text, "chat", entry))
        }
    }

    @Test fun noDelegationForMentionsQuotesOrRefusals() {
        for (text in listOf("Codex\u662f\u4ec0\u4e48", "\u8bf7\u89e3\u91ca\u201c\u53d1\u7ed9Codex\u6267\u884c\u201d", "\u4e0d\u8981\u53d1\u7ed9Codex",
                "\u6211\u521a\u624d\u53d1\u7ed9Codex\u4e3a\u4ec0\u4e48\u6ca1\u6709\u56de\u590d\uff1f", "\u662f\u5426\u53d1\u7ed9Codex", "\u8ba9Codex\u6267\u884c\u5417\uff1f",
                "\u8bf7\u8ba9Codex\u4e0d\u8981\u6267\u884c", "\u53d1\u7ed9Codex\u662f\u4ec0\u4e48\u610f\u601d\uff1f", "\u67e5\u8be2\u4eca\u5929\u7684\u90ae\u4ef6", "do not send to Codex", "ask CodexCLI about it")) {
            assertNull(text, AgentCodexDelegation.parse(text))
        }
    }

    @Test fun pinnedConnectorNoPhoneToolsNoIntermediateConfirmation() {
        val route = peer.directRoute()!!
        val action = route.planner(AgentModelSelection(targetId = "codex", modelId = "synthetic"))
        assertTrue(route.direct)
        assertEquals(AgentActionKind.CALL_CONNECTOR, action.kind)
        assertEquals(peer.contact, action.target)
        assertEquals("desktop", action.parameters["voice_executor"])
        assertEquals("synthetic", action.parameters["agent_model_id"])
        assertEquals("true", action.parameters["manual_target_locked"])
        assertEquals("false", action.parameters["auto_reroute_on_failure"])
        assertFalse(action.requiresConfirmation)
        for (tool in listOf("galaxyssi.tools.discover", "galaxyssi.app.contacts", "galaxyssi.android.sms.list",
                "galaxyssi.desktop.mail.inbox", "unknown")) assertFalse(tool, route.allowsTool(tool))
        assertTrue(VoiceTaskRoute.isDirect(VoiceTaskRoute.newDirectTurn()))
        assertNull(peer.copy(fingerprint = "").directRoute())
        assertNull(peer.copy(fullExecutor = false).directRoute())
    }

    @Test fun handoffStaysExecutableAcrossPlannerAndSafetyReview() {
        val text = "\u53d1\u7ed9Codex,\u8ba9Codex\u53bb\u67e5"
        val goal = AgentCodexDelegation.parse(text)!!.instruction(text, "chat", request)!!
        val turn = VoiceTaskRoute.newDirectTurn()
        val route = peer.directRoute()!!
        val screen = ScreenContext(foregroundApp = "", pageTitle = "")
        val safety = DefaultAgentSafetyPolicy()
        val input = AgentRequest(
            goal, screen, emptyList(), memories = emptyList(), executionTurnId = turn,
            runtimeContext = AgentRuntimeContextBuilder.build(
                sessionId = turn, goal = goal, screen = screen,
                permissionMode = safety.permissionMode(), highRiskGuard = safety.highRiskGuardEnabled(),
                memoryCapture = false, callableTargets = emptyList(), memories = emptyList()
            )
        )
        val planner = AgentSelectedNativeActionPlanner(route.planner(AgentModelSelection()))
        val draft = planner.plan(input)
        val plan = draft.withSafetyReview(safety.review(draft, turn))
        val action = plan.actions.single().enforceSupervisedPlanningBoundary()
        assertEquals(goal, plan.goal)
        assertEquals(AgentActionKind.CALL_CONNECTOR, action.kind)
        assertEquals(peer.contact, action.parameters["connector_id"])
        assertFalse(action.isSupervisedProjectConnector())
        assertEquals(AgentTaskExecutionMode.AUTO_COMPLETE.wireValue,
            action.executionModeWireValue(AgentTaskExecutionMode.AUTO_COMPLETE))
        assertFalse(plan.safetyReview.blocked)
        assertFalse(plan.confirmationRequired)
        assertEquals(AgentPlannerRecoveryKind.NATIVE_ACTION, planner.recoverySpec().kind)
    }
}

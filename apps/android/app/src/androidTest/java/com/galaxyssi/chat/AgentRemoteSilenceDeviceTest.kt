package com.galaxyssi.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentRemoteSilenceDeviceTest {
    @Test fun completedStatusDoesNotKeepAnUndeliveredReplyAliveForever() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = 973_205_001L
        AndroidAgentRemoteSilence.retire(context, source)
        try {
            AndroidAgentRemoteSilence.terminalObserved(context, source, 1_000L)
            AndroidAgentRemoteSilence.terminalObserved(context, source, 300_000L)
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, "ordinary", emptyMap(),
                1_000L + AgentRemoteSilencePolicy.TERMINAL_DELIVERY_LIMIT - 1))
            assertTrue(AndroidAgentRemoteSilence.expired(context, source, "ordinary", emptyMap(),
                1_000L + AgentRemoteSilencePolicy.TERMINAL_DELIVERY_LIMIT))
        } finally {
            AndroidAgentRemoteSilence.retire(context, source)
        }
    }
    @Test fun probesAreCoalescedAndAuthenticatedResponseRenewsLease() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = Long.MAX_VALUE - 70
        val metadata = mapOf("resource_started_at" to "1000")
        try {
            AndroidAgentRemoteSilence.retire(context, source)
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 1000))
            repeat(100) { assertFalse(AndroidAgentRemoteSilence.shouldProbe(context, source, 1001)) }
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 31000))
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 61000))
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 151000))
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 241000))
            assertTrue(AndroidAgentRemoteSilence.expired(context, source, "ordinary", metadata, 301000))
            AndroidAgentRemoteSilence.observed(context, source, 301000)
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, "ordinary", metadata, 302000))
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, "ordinary", metadata, 94 * 3600000L))
            assertTrue(AndroidAgentRemoteSilence.shouldProbe(context, source, 94 * 3600000L))
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, "ordinary", metadata, 94 * 3600000L))
        } finally { AndroidAgentRemoteSilence.retire(context, source) }
    }

    @Test fun directTaskKeepsItsReceiptAcrossSilenceAndDelayedResultDelivery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val turn = "rtvoice-direct-" + java.util.UUID.randomUUID()
        val source = VoiceTaskRoute.directSource(turn)
        val pending = AgentPendingDelivery(source, "isolation", turn, turn, "unpaired-test")
        val workspaces = EncryptedAgentWorkspaceStore(context)
        try {
            workspaces.upsert(AgentWorkspace(turn, turn, pending.conversationId, turn,
                status = AgentWorkspaceStatus.WAITING_RESPONSE))
            AgentPendingDeliveryStore.put(context, pending)
            for (at in listOf(1000L, 31000L, 61000L, 181000L)) AndroidAgentRemoteSilence.shouldProbe(context, source, at)
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, turn, emptyMap(), 181000L))
            AndroidAgentRemoteSilence.terminalObserved(context, source, 182000L)
            val later = 24 * 3600000L
            assertFalse(AndroidAgentRemoteSilence.expired(context, source, turn, emptyMap(), later))
            assertFalse(AndroidAgentRemoteSilence.inspectDelivery(context, pending, later))
            assertEquals(pending, AgentDeliveryRetryPolicy.unconfirmedTask(context, source, pending.contactId))
            assertNull(AgentDeliveryRetryPolicy.unconfirmedTask(context, source, "other"))
            assertFalse(AgentTerminalDeliveryStore.isTerminal(context, source))
            assertEquals(pending, AgentPendingDeliveryStore.find(context, source))
            assertEquals(AgentWorkspaceStatus.WAITING_RESPONSE, workspaces.find(turn)?.status)
        } finally {
            AgentPendingDeliveryStore.remove(context, source)
            workspaces.delete(turn)
        }
    }

    @Test fun exhaustedNoModelTaskStopsAndPersistsInsteadOfWaitingForever() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = Long.MAX_VALUE - 71
        val sessions = InMemoryAgentSessionStore()
        val action = AgentAction("silence-test", AgentActionKind.CALL_CONNECTOR, "Test Desktop", AgentRisk.HIGH,
            AgentActionStatus.WAITING_RESPONSE, "Modify remote files")
        val runtime = MobileNativeAgent(context, sessionStore = sessions,
            memoryStore = InMemoryAgentMemoryStore(),
            taskStore = object : AgentTaskStore {
                override fun upsert(record: AgentTaskRecord) = Unit
                override fun recent(limit: Int) = emptyList<AgentTaskRecord>()
                override fun forSession(sessionId: String, limit: Int) = emptyList<AgentTaskRecord>()
                override fun find(taskId: String): AgentTaskRecord? = null
                override fun search(query: String, limit: Int) = emptyList<AgentTaskRecord>()
                override fun rebindSession(sourceSessionId: String, targetSessionId: String) = 0
                override fun delete(taskIds: Set<String>) = Unit
                override fun clear() = Unit
            },
            connectorRegistry = object : AgentConnectorRegistry { override fun availableTargets() = emptyList<AgentCallableTarget>() },
            actionEffectReplayStore = InMemoryAgentNativeToolReplayStore(), screenObservationOverride = false)
        runtime.currentGoal = "Modify remote files"
        runtime.currentPlan = AgentPlan(runtime.currentGoal, ScreenContext(foregroundApp = "GalaxySSI", pageTitle = "Test"), emptyList(), listOf(action))
        runtime.phase = AgentPhase.WAITING_RESPONSE
        runtime.lastActionResult = AgentActionResult(action.id, true, "Waiting", mapOf(
            "source_message_id" to source.toString(), "resource_location" to "desktop",
            "resource_started_at" to "1000", "resource_id" to "silence-test-desktop", "awaiting_response" to "true"))
        assertNull(runtime.handleConnectorTimeout(source - 1, AgentConnectorTimeoutStage.NOT_ACCEPTED, true))
        runtime.activeConversationTurnId = "rtvoice-direct-silence"
        assertNull(runtime.handleConnectorTimeout(source, AgentConnectorTimeoutStage.NOT_ACCEPTED, true))
        assertEquals(AgentPhase.WAITING_RESPONSE, runtime.phase)
        runtime.activeConversationTurnId = ""
        val result = requireNotNull(runtime.handleConnectorTimeout(source, AgentConnectorTimeoutStage.NOT_ACCEPTED, true))
        assertEquals(AgentPhase.FAILED, result.phase)
        assertEquals(AgentPhase.FAILED, sessions.load()?.phase)
        assertEquals("false", result.lastActionResult?.metadata?.get("awaiting_response"))
        assertEquals("true", result.lastActionResult?.metadata?.get("delivery_confirmation_unknown"))
        assertNull(runtime.handleConnectorTimeout(source, AgentConnectorTimeoutStage.NOT_ACCEPTED, true))
    }
}

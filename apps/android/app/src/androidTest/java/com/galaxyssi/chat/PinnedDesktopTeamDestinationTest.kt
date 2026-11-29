package com.galaxyssi.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.galaxyssi.chat.PinnedDesktopTeam.Destination
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PinnedDesktopTeamDestinationTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun draft(test: (AgentTranscriptStore, String) -> Unit) {
        val store = AgentTranscriptStore(ctx, UUID.randomUUID().toString())
        val id = store.createConversation().id
        try { test(store, id) } finally { store.deleteConversation(id) }
    }

    @Test fun onlyFreshDraftCanClaimItsOwnGroupOnce() = draft { store, id ->
        val groups = CollaborationGroupStore(ctx)
        assertEquals(Destination.CURRENT_DRAFT, PinnedDesktopTeam.destination(ctx, store, id))
        assertNull(groups.load(id))
        val route = PinnedDesktopTeam.Route("host:codex", "model", AgentModelReasoningEffort.AUTO, "host", "pin")
        assertEquals(Destination.CURRENT_DRAFT, PinnedDesktopTeam.destination(ctx, store, id) {
            groups.create(PinnedDesktopTeam.newGroup(id, "turn", route, listOf("One", "Two")))
        })
        assertEquals("turn", groups.load(id)?.confirmedDesktopTurn)
        assertEquals(id, store.activeConversation().id)
        assertNull(PinnedDesktopTeam.destination(ctx, store, id) { fail("Second claim") })
    }

    @Test fun anyFirstEntryAfterReviewRequiresSeparateConsentEvenIfDeleted() = draft { store, id ->
        assertEquals(Destination.CURRENT_DRAFT, PinnedDesktopTeam.destination(ctx, store, id))
        store.append(AgentTranscriptRole.PROCESS, "Prior process", "prior", conversationId = id)
        assertEquals(Destination.SEPARATE, PinnedDesktopTeam.destination(ctx, store, id) { fail("Historical chat") })
        assertTrue(store.deleteByDedupeKey(id, "prior"))
        assertEquals(Destination.SEPARATE, PinnedDesktopTeam.destination(ctx, store, id) { fail("Persisted chat") })
    }

    @Test fun pendingGoalAndSubmittedButNotYetPersistedTurnCannotBeConverted() = draft { store, id ->
        val goals = ConversationGoalStore(ctx)
        goals.put(ConversationGoal(id, "Pending", GoalRoute("local-llm", "model", ""), phase = GoalPhase.PAUSED))
        assertNull(PinnedDesktopTeam.destination(ctx, store, id) { fail("Pending goal") })
        goals.remove(id)
        AgentTurnReceipt.begin(ctx, id, "earlier", AgentModelSelection())
        assertEquals(Destination.SEPARATE, PinnedDesktopTeam.destination(ctx, store, id) { fail("Pending turn") })
    }
}

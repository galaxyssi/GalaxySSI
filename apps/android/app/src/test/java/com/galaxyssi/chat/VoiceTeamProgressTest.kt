package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceTeamProgressTest {
    private val item = VoiceProposal("a".repeat(32), "desktop", "Compare two public transit plans")
    private val progress = VoiceTeamProgress(item, "chat", "turn")
    private val initial = AgentTeamExecutionSnapshot(progress.run, PinnedDesktopTeam.teamId("chat"),
        "chat", "turn", "owner", item.goal, AgentTeamVisibilityMode.VISIBLE,
        AgentTeamExecutionState.RUNNING, emptyList(), updatedAtMillis = 10L)
    private val done = initial.copy(state = AgentTeamExecutionState.SUCCEEDED, goalDisposition = "achieved",
        updatedAtMillis = 20L)

    @Test fun statusQueriesDistinguishTeamWorkFromAcceptedGoals() {
        assertEquals("team_working", progress.update(initial)?.controlState())
        assertEquals("team_next", progress.update(done.copy(goalDisposition = "continue"))?.controlState())
        assertEquals("team_verified", progress.update(done)?.controlState())
        assertNull(progress.update(initial))
    }

    @Test fun onlyHostAcceptanceOnTheOriginalRunIsFinal() {
        for (other in listOf(done.copy(conversationId = "elsewhere"), done.copy(teamId = "different"),
                done.copy(supervisorRunId = "previous"), done.copy(taskId = "another-turn")))
            assertNull(progress.update(other))
        assertEquals(R.string.voice_team_working, progress.update(initial)?.label)
        assertNull(progress.update(initial))
        assertEquals(R.string.voice_team_next, progress.update(done.copy(goalDisposition = "continue"))?.label)
        assertNull(progress.update(initial))
        assertEquals("answered", progress.update(done)?.notice)
        assertNull(progress.update(done))
        assertNull(progress.update(initial.copy(updatedAtMillis = 100L)))
    }

    @Test fun unverifiedCompletionCannotAnnounceAcceptance() {
        for (invalid in listOf(done.copy(goalDisposition = ""), done.copy(goalDisposition = "unverified_history"),
                done.copy(state = AgentTeamExecutionState.COMPLETED_WITH_FAILURES),
                done.copy(state = AgentTeamExecutionState.CANCELLED))) {
            assertEquals("stopped", VoiceTeamProgress(item, "chat", "turn").update(invalid)?.notice)
        }
    }

    @Test fun pauseBlockAndReconciliationKeepTheOriginalRun() {
        assertEquals(R.string.agent_status_paused, progress.update(initial.copy(paused = true))?.label)
        val blocked = initial.copy(state = AgentTeamExecutionState.INTERRUPTED, goalDisposition = "blocked")
        assertEquals("waiting", progress.update(blocked)?.notice)
        assertNull(progress.update(blocked))
        assertEquals(R.string.agent_status_waiting_response, progress.update(blocked.copy(goalDisposition = ""))?.label)
        assertEquals("answered", progress.update(done)?.notice)
    }

    @Test fun manualVoiceSelectionCannotCrossDevicesOrLoseEffort() {
        val selected = AgentModelSelection(AgentModelSelectionMode.MANUAL, "pc:codex", "fixture",
            reasoningEffort = AgentModelReasoningEffort.HIGH)
        val profile = AgentInvocationProfile(models = listOf(AgentModelOption("fixture")),
            reasoningEfforts = listOf(AgentModelReasoningEffort.HIGH))
        assertEquals(selected, PinnedDesktopTeam.voiceSelection(selected, "pc:codex", null, profile))
        assertNull(PinnedDesktopTeam.voiceSelection(selected, "else:codex", null, profile))
        assertNull(PinnedDesktopTeam.voiceSelection(selected, "pc:codex", null, profile.copy(reasoningEfforts = emptyList())))
        assertNull(PinnedDesktopTeam.voiceSelection(selected.copy(targetId = "local-llm"), "pc:codex", null, profile))
    }

    @Test fun autoUsesReviewedPeerDefaultsAndRejectsStaleModels() {
        val profile = AgentInvocationProfile("second", listOf(AgentModelOption("first"), AgentModelOption("second")))
        val auto = AgentModelSelection()
        assertEquals("second", PinnedDesktopTeam.voiceSelection(auto, "pc:codex", null, profile)?.modelId)
        assertEquals("first", PinnedDesktopTeam.voiceSelection(auto, "pc:codex", AgentTargetConfiguration("first"), profile)?.modelId)
        assertNull(PinnedDesktopTeam.voiceSelection(auto, "pc:codex", AgentTargetConfiguration("removed"), profile))
        assertNull(PinnedDesktopTeam.voiceSelection(auto, "pc:codex", null, AgentInvocationProfile()))
    }
}

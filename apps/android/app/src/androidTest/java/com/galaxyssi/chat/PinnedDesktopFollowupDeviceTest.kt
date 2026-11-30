package com.galaxyssi.chat

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PinnedDesktopFollowupDeviceTest {
    @Test fun continueAfterReopenKeepsTheOriginalRunEvenWithADegradedConnectorAndANewerSibling() {
        val chat = UUID.randomUUID().toString()
        val namespace = "followup-fixture-$chat"
        val ctx = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = if (File(name).isAbsolute) File(name)
                else baseContext.getDatabasePath("$namespace-$name")
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                baseContext.openOrCreateDatabase(getDatabasePath(name).absolutePath, mode, factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                baseContext.openOrCreateDatabase(getDatabasePath(name).absolutePath, mode, factory, errorHandler)
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences("$namespace-$name", mode)
        }
        fun open() = EncryptedAgentTeamExecutionStore(ctx, AgentEncryptedDatabase(ctx, "saved-teams"))
        val route = PinnedDesktopTeam.Route("desktop_fixture:codex", "bus-model", AgentModelReasoningEffort.HIGH,
            "Trip desk", "fixture-pin")
        val turn = UUID.randomUUID().toString()
        val group = PinnedDesktopTeam.newGroup(chat, turn, route, listOf("Alex", "Sam"))
        val team = PinnedDesktopTeam.teamId(chat)
        val run = AgentTeamDispatchIds.supervisorRunId(team)
        val request = AgentRunRequest(chat, turn, turn, runId = run, goal = "Compare Saturday bus timetables.",
            context = mapOf(PinnedDesktopTeam.PIN to route.digest, "agent_reasoning_effort" to route.effort.wireValue,
                "team_id" to team))
        val roster = CollaborationGoalLoop.initial(group.members.map { person ->
            AgentTeamMember(route.target, if (person.id == group.coordinatorId) AgentDeliveryMode.RESPOND else AgentDeliveryMode.OBSERVE,
                instanceId = person.id, context = mapOf("collaboration_group_id" to chat, "collaboration_model_id" to route.model))
        }, request.goal)
        val assessment = roster.first().copy(instanceId = "round-two-assessment",
            context = roster.first().context + (CollaborationGoalLoop.ROSTER to "false"))
        val definition = AgentTeamDefinition(team, route.target, roster.map { it.copy(deliveryMode = AgentDeliveryMode.IGNORE) } +
            assessment, primaryInstanceId = assessment.memberId)
        val foreignTeam = "$team-other"
        val foreignRun = AgentTeamDispatchIds.supervisorRunId(foreignTeam)
        val initial = open()
        try {
            initial.create(definition, request)
            initial.markInterrupted(run)
            initial.create(definition.copy(teamId = foreignTeam), request.copy(runId = foreignRun, taskId = "later-task",
                messageId = "later-turn", createdAtMillis = request.createdAtMillis + 1))

            val reopened = open()
            val original = AgentTeamExecutionLocations(ctx).state(run, chat, turn, turn)
            val sibling = requireNotNull(reopened.executionState(foreignRun))
            val now = 10_000L
            fun degraded(desktop: String) = JSONObject().put("desktop_id", desktop).put("id", "$desktop:codex")
                .put("agent_id", "codex").put("desktop_fingerprint", "fixture-$desktop").put("trust_state", "verified")
                .put("setup_status", "degraded").put("setup_updated_at", now).put(PinnedDesktopTeam.CAPABILITY, true)
            val contact = degraded("desktop_fixture")
            assertFalse(AgentConnectorAvailability.desktopAgentReady(contact, now))
            assertEquals(AgentTeamExecutionState.INTERRUPTED, original.second.state)
            val intent = PinnedDesktopFollowup.intent("\u7ee7\u7eed")
            fun decide(row: Pair<AgentTeamExecutionCheckpoint, AgentTeamExecutionSnapshot>, current: PinnedDesktopTeam.Route?) =
                PinnedDesktopFollowup.decide(group, row.first, row.second, current, AgentTeamUserControl.RUN, intent,
                    hasLiveHandle = false)
            fun retryCandidate(heartbeat: JSONObject, paired: PinnedDesktopTeam.Route) = paired.takeIf {
                it.target == heartbeat.getString("id") && AgentConnectorAvailability.retryablePinnedCodex(heartbeat, now)
            }
            val retry = requireNotNull(retryCandidate(contact, route))
            assertEquals(PinnedDesktopFollowup.Action.RESUME, decide(original, retry))
            assertEquals(PinnedDesktopFollowup.Action.UNAVAILABLE, decide(sibling, retry))
            val other = requireNotNull(retryCandidate(degraded("desktop_other"),
                route.copy(target = "desktop_other:codex", digest = "other-fixture-pin")))
            assertEquals(PinnedDesktopFollowup.Action.UNAVAILABLE, decide(original, other))
            contact.remove(PinnedDesktopTeam.CAPABILITY)
            assertEquals(PinnedDesktopFollowup.Action.UNAVAILABLE, decide(original, retryCandidate(contact, route)))
            assertThrows(IllegalArgumentException::class.java) {
                AgentTeamExecutionLocations(ctx).state(foreignRun, chat, turn, turn)
            }
            assertEquals(original, reopened.executionState(run))
            assertEquals(sibling, reopened.executionState(foreignRun))
            assertEquals(setOf(run, foreignRun), reopened.snapshots().map { it.supervisorRunId }.toSet())
        } finally {
            initial.clear()
        }
    }
}

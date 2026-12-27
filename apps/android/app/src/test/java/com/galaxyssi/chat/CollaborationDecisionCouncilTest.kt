package com.galaxyssi.chat

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationDecisionCouncilTest {
    private val goal = "设计、实现并验证离线同步方案"
    private val request = AgentRunRequest("group", "turn", "task", runId = "run", goal = goal)
    private val single = AgentRequestedMember("fixture", "Lead", persistentInstanceId = "lead", collaborationGroupId = "group")

    private fun team(text: String = goal, size: Int = 1): AgentTeamDefinition {
        val people = (0 until size).map { index ->
            AgentTeamMember("fixture", if (index == 0) AgentDeliveryMode.RESPOND else AgentDeliveryMode.OBSERVE,
                instanceId = if (index == 0) "lead" else "person-$index",
                context = mapOf("collaboration_group_id" to "group", "collaboration_model_id" to "authorized"))
        }
        return AgentTeamDefinition("team", "fixture", CollaborationResearchWorkflow.expand(people, text), primaryInstanceId = "lead")
    }

    @Test fun automaticRoutingKeepsGroupAuthorityAndExplicitParallelWorkflow() {
        assertTrue(CollaborationResearchWorkflow.enabled(goal, listOf(single)))
        assertTrue(CollaborationResearchWorkflow.enabled("Convene a council", listOf(single)))
        assertTrue(CollaborationResearchWorkflow.enabled("请启动决策团", listOf(single)))
        assertEquals("全权委托", team("全权委托\n一起定方案").members.first().context[CollaborationDecisionCouncil.MODE])
        assertFalse(CollaborationResearchWorkflow.enabled("Research a topic", listOf(single)))
        assertFalse(CollaborationResearchWorkflow.enabled(goal, listOf(single.copy(collaborationWorkflow = "PARALLEL"))))
        assertFalse(CollaborationResearchWorkflow.enabled(goal, listOf(single.copy(collaborationGroupId = ""))))
        assertFalse(CollaborationResearchWorkflow.enabled(goal, listOf(single, single.copy(collaborationGroupId = "other"))))
        assertFalse(CollaborationDecisionCouncil.requested("Design a verifiable solution"))
        assertFalse(CollaborationDecisionCouncil.requested("无需会商，$goal"))
        listOf("一起定方案", "智能托管", "全权委托").forEach { mode ->
            assertEquals(mode, team("$mode $goal").members.first().context[CollaborationDecisionCouncil.MODE])
        }
    }

    @Test fun separatePlannerDispatchesRoundTripAndPreserveAuthorizedRoster() {
        val definition = team(size = 4)
        val spec = AgentTeamDispatchSpecCodec.encode(AgentTeamDispatchSpec(definition, "run"))
        assertEquals(definition, requireNotNull(AgentTeamDispatchSpecCodec.decode(spec)).definition)
        val planners = definition.members.filter { it.deliveryMode == AgentDeliveryMode.OBSERVE }
        assertEquals(setOf("acceptance", "alternative", "adversarial"), planners.map { it.context[CollaborationDecisionCouncil.SEAT] }.toSet())
        assertEquals(3, planners.map { it.context[CollaborationResearchWorkflow.PERSON] }.distinct().size)
        assertTrue(planners.all { it.dependsOnAgentIds.isEmpty() && it.context[CollaborationGoalLoop.ROSTER] == "false" &&
            it.context["collaboration_model_id"] == "authorized" && CollaborationGoalLoop.WORK_ID !in it.context })
        assertEquals(planners.map { it.memberId }.toSet(), definition.members.first().dependsOnAgentIds)
    }

    private fun proposal(vararg questions: String) = JSONObject().put("format", CollaborationResearchArtifact.FORMAT)
        .put("summary", "Proposed checks only").put("questions", JSONArray(questions.toList()))
        .put("delivery_receipt", JSONObject().put("status", "recorded")).toString()

    private fun completion() = JSONObject().put("format", CollaborationGoalLoop.FORMAT)
        .put("summary", "Unreviewed summary").put("decision", "achieved")
        .put("criteria", JSONArray().put(JSONObject().put("id", "sync").put("requirement", goal)
            .put("status", "met").put("evidence", JSONArray(listOf("claim")))))
        .put("work", JSONArray()).put("blockers", JSONArray())

    @Test fun singleProviderRunsParallelBriefsThenBoundedQuestionsThenOneAssessment() = runBlocking {
        val store = InMemoryAgentTeamExecutionStore()
        val started = ConcurrentHashMap.newKeySet<String>()
        val allStarted = CompletableDeferred<Unit>()
        val inputs = ConcurrentHashMap<String, Int>()
        val worker = AgentTeamMemberWorker { execution ->
            val seat = execution.member.context[CollaborationDecisionCouncil.SEAT]
            inputs[seat ?: "controller"] = execution.handoff.dependencies.size
            if (seat == null) AgentSubagentOutput(completion().toString())
            else {
                if (seat in setOf("acceptance", "alternative", "adversarial")) {
                    if (started.add(execution.request.runId) && started.size == 3) allStarted.complete(Unit)
                    withTimeout(5000) { allStarted.await() }
                }
                val raw = if (seat == "acceptance") proposal("How are conflicts resolved?", " HOW are conflicts resolved? ",
                    "What survives a restart?", "Which clock is trusted?") else proposal()
                AgentSubagentOutput(raw, collaborationDelivery = CollaborationDeliveryReceipt("recorded", "archive-$seat",
                    AgentNativeJsonCodec.sha256(raw)))
            }
        }
        AgentTeamExecutionRuntime(store, AgentSubagentLimits(maxConcurrency = 3)).use { runtime ->
            val snapshot = runtime.start(team(), request, worker).await().snapshot
            assertEquals("continue", snapshot.goalDisposition)
            assertEquals(mapOf("acceptance" to 0, "alternative" to 0, "adversarial" to 0,
                "uncertainty-1" to 1, "uncertainty-2" to 1, "controller" to 5), inputs)
            val saved = store.records().single()
            assertTrue(saved.definition.members.single { it.context[CollaborationDecisionCouncil.SEAT] == "uncertainty-2" }
                .objective.contains("questions[2]"))
            val verified = CollaborationTeamOrganizationProjection.current(saved).verifiedResults
            assertEquals(6, verified.size)
            assertSame(saved, CollaborationDecisionCouncil.expand(saved, verified))
            assertTrue(CollaborationGoalLoop.finishedWork(saved).isEmpty())
            assertTrue(store.advanceGoal("run", "lead", 1000L))
            val next = store.records().single()
            assertTrue(next.definition.members.none { CollaborationDecisionCouncil.SEAT in it.context })
            assertEquals("automatic", next.definition.members.single { it.deliveryMode == AgentDeliveryMode.RESPOND }
                .context[CollaborationDecisionCouncil.MODE])
            assertTrue(next.request.context[CollaborationGoalLoop.ACCEPTANCE_FEEDBACK].toString()
                .contains(CollaborationDecisionCouncil.DELIVERY_REQUIRED))
        }
    }

    @Test fun embeddedReceiptCannotExpandCouncilAndMissingExactDeliveryCannotReachAcceptance() = runBlocking {
        val store = InMemoryAgentTeamExecutionStore()
        val rows = object : CollaborationWorkspaceRows {
            override fun read(key: String): String? = null
            override fun commit(values: Map<String, String>) = error("Unexpected write")
            override fun page(prefix: String, after: String, limit: Int) = emptyList<String>()
        }
        var attempts = 0
        val finalizer = CollaborationResultFinalizer(CollaborationResearchWorkspace(rows), { _, _ -> "archive" },
            acceptance = { _, _, _, _ -> attempts++; null })
        AgentTeamExecutionRuntime(store).use { runtime ->
            runtime.start(team(), request) { execution ->
                if (execution.member.deliveryMode == AgentDeliveryMode.RESPOND)
                    finalizer.finish(execution, AgentSubagentOutput(completion().toString()))
                else AgentSubagentOutput(proposal("What is the offline limit?"))
            }.await()
        }
        assertEquals(0, attempts)
        val saved = store.records().single()
        assertEquals(3, saved.definition.members.count { CollaborationDecisionCouncil.SEAT in it.context })
        assertEquals("achieved", CollaborationGoalLoop.decode(CollaborationTeamOrganizationProjection.current(saved)
            .verifiedResults.getValue("lead").output)?.getString("decision"))
    }
}

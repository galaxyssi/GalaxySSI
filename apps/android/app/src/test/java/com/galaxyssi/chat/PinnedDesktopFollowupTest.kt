package com.galaxyssi.chat

import com.galaxyssi.chat.PinnedDesktopFollowup.Action
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedDesktopFollowupTest {
    private val chat = "182ae0da-8d3f-4e82-9690-e0101c38ef95"
    private val turn = "1296c71a-8d4d-45dc-aaaf-3fc2d6b3ca05"
    private val route = PinnedDesktopTeam.Route("desktop_fixture:codex", "bus-model", AgentModelReasoningEffort.HIGH,
        "Trip desk", "original-route-digest")
    private val group = PinnedDesktopTeam.newGroup(chat, turn, route, listOf("Alex", "Sam"))
    private val goal = "Compare the two Saturday bus timetables."
    private val team = PinnedDesktopTeam.teamId(chat)
    private val run = AgentTeamDispatchIds.supervisorRunId(team)
    private val request = AgentRunRequest(chat, turn, turn, runId = run, goal = goal,
        context = mapOf(PinnedDesktopTeam.PIN to route.digest, "agent_reasoning_effort" to route.effort.wireValue,
            "team_id" to team))
    private val members = CollaborationGoalLoop.initial(group.members.map { person ->
        AgentTeamMember(route.target, if (person.id == group.coordinatorId) AgentDeliveryMode.RESPOND else AgentDeliveryMode.OBSERVE,
            instanceId = person.id, context = mapOf("collaboration_group_id" to chat, "collaboration_name" to person.name,
                "collaboration_model_id" to route.model))
    }, goal)
    private val definition = AgentTeamDefinition(team, route.target, members, primaryInstanceId = group.coordinatorId)
    private val store = InMemoryAgentTeamExecutionStore().apply { create(definition, request) }
    private val saved = requireNotNull(store.deliveryCheckpoint(run))
    private val active = requireNotNull(store.snapshot(run)).copy(state = AgentTeamExecutionState.RUNNING)

    private fun decision(owner: CollaborationGroup = group, checkpoint: AgentTeamExecutionCheckpoint? = saved,
        snapshot: AgentTeamExecutionSnapshot? = active, pin: PinnedDesktopTeam.Route? = route,
        control: AgentTeamUserControl = AgentTeamUserControl.RUN, text: String = "\u7ee7\u7eed", hasLiveHandle: Boolean = true) =
        PinnedDesktopFollowup.decide(owner, checkpoint, snapshot, pin, control, PinnedDesktopFollowup.intent(text),
            hasLiveHandle = hasLiveHandle)

    @Test fun continueIsConsumedWithoutReplayingTheGoalEvenWhenTheTeamIsAlreadyRunning() {
        assertEquals(Action.RUNNING, decision(hasLiveHandle = true))
        assertEquals(Action.RESUME, decision(control = AgentTeamUserControl.PAUSE, snapshot = active.copy(paused = true)))
        assertEquals(Action.RESUME, decision(snapshot = active.copy(goalDisposition = "blocked")))
        assertEquals(Action.RESUME, decision(snapshot = active.copy(state = AgentTeamExecutionState.INTERRUPTED,
            goalDisposition = "continue"), hasLiveHandle = false))
        assertEquals(Action.FINISHED, decision(control = AgentTeamUserControl.STOP))
        assertEquals(Action.FINISHED, decision(snapshot = active.copy(state = AgentTeamExecutionState.SUCCEEDED)))
        assertEquals(Action.UNAVAILABLE, decision(checkpoint = null))
        assertEquals(Action.UNAVAILABLE, decision(snapshot = null))
    }

    @Test fun continueOnAPersistedRunningRowWithoutALiveWorkerResumesOnlyThePinnedOwner() {
        assertEquals(Action.RESUME, decision(snapshot = active, hasLiveHandle = false))
        assertEquals(Action.UNAVAILABLE, decision(snapshot = active, hasLiveHandle = false, pin = null))
    }

    @Test fun liveHandleDoesNotMaskARecoveryStallOrAuthorizeAMissingScope() {
        val limit = AgentTeamRecoveryPolicy.MAX_FAILURES
        assertEquals(Action.RUNNING, decision(snapshot = active.copy(recoveryFailureCount = limit - 1), hasLiveHandle = true))
        val stalled = active.copy(recoveryFailureCount = limit)
        assertEquals(Action.RESUME, decision(snapshot = stalled, hasLiveHandle = true))
        assertEquals(Action.UNAVAILABLE, decision(snapshot = stalled, hasLiveHandle = true, pin = route.copy(digest = "changed")))
        for (live in listOf(true, false)) {
            assertEquals(Action.UNAVAILABLE, decision(snapshot = stalled.copy(recoveryScopeMissing = true), hasLiveHandle = live))
        }
    }

    @Test fun ordinaryQuestionQueuesOnTheOwnedRunAndDoesNotBecomeAControlCommand() {
        assertEquals(Action.QUEUE, decision(text = "Which bus leaves after lunch?"))
        assertEquals(Action.PAUSE, decision(text = "pause"))
        assertEquals(Action.STOP, decision(text = "stop"))
    }

    @Test fun neitherAnOlderRunNorAnotherTurnInTheSameChatCanClaimContinue() {
        for (wrong in listOf(request.copy(conversationId = "another-chat"), request.copy(messageId = "another-turn"),
            request.copy(taskId = "another-task"), request.copy(runId = "another-run"))) {
            assertEquals(Action.UNAVAILABLE, decision(checkpoint = saved.copy(request = wrong)))
        }
        assertEquals(Action.UNAVAILABLE, decision(checkpoint = saved.copy(definition = definition.copy(teamId = "another-team"))))
        for (wrong in listOf(active.copy(conversationId = "another-chat"), active.copy(teamId = "another-team"),
            active.copy(supervisorRunId = "another-run"), active.copy(taskId = "another-task"))) {
            assertEquals(Action.UNAVAILABLE, decision(snapshot = wrong))
        }
        assertEquals(Action.UNAVAILABLE, decision(owner = group.copy(confirmedDesktopTurn = "different-launch")))
    }

    @Test fun missingOrChangedPinNeverFallsBackToAnotherDesktopOrRosterMember() {
        for (wrong in listOf(null, route.copy(target = "codex"), route.copy(target = "desktop_other:codex"),
            route.copy(model = "other-model"), route.copy(effort = AgentModelReasoningEffort.AUTO),
            route.copy(digest = "different-pair"))) {
            assertEquals(Action.UNAVAILABLE, decision(pin = wrong))
        }
        assertEquals(Action.UNAVAILABLE, decision(checkpoint = saved.copy(request = request.copy(
            context = request.context - PinnedDesktopTeam.PIN))))
        assertEquals(Action.UNAVAILABLE, decision(owner = group.copy(coordinatorId = group.members.last().id)))
    }

    private data class RecruitedBatch(val group: CollaborationGroup, val pending: AgentTeamExecutionCheckpoint,
        val published: AgentTeamExecutionCheckpoint, val snapshot: AgentTeamExecutionSnapshot)

    @Test fun adaptiveExplorationFillsIdleSeatsThenExpandsAndRestoresExactlyOnce() = runBlocking {
        val names = listOf("Alex", "Sam", "Robin", "Jamie", "Kim", "Taylor", "Casey", "Avery")
        val launch = PinnedDesktopTeam.newGroup(chat, turn, route, names, "Design and test a timetable")
        assertEquals(6, launch.members.size)
        val roster = CollaborationGoalLoop.initial(launch.members.map { person ->
            val lead = person.id == launch.coordinatorId
            AgentTeamMember(route.target, if (lead) AgentDeliveryMode.RESPOND else AgentDeliveryMode.OBSERVE,
                instanceId = person.id, role = if (lead) "coordinator" else "research contributor",
                context = mapOf("collaboration_group_id" to chat, "collaboration_name" to person.name,
                    "collaboration_model_id" to route.model, CollaborationDecisionCouncil.ADAPTIVE to "1"))
        }, goal)
        val start = AgentTeamDefinition(team, route.target, roster, primaryInstanceId = launch.coordinatorId)
        val history = InMemoryAgentTeamExecutionStore { names }
        val jobs = JSONArray()
        repeat(7) { i ->
            jobs.put(JSONObject().put("id", "route-$i").put("stage", "EXPLORE")
                .put("member", launch.members[1].id).put("assignment", "Check route $i."))
        }
        val assessment = JSONObject().put("format", CollaborationGoalLoop.FORMAT).put("decision", "continue")
            .put("summary", "Check each route").put("work", jobs).put("blockers", JSONArray())
            .put("criteria", JSONArray().put(JSONObject().put("id", "times").put("requirement", "Check times")
                .put("status", "open").put("evidence", JSONArray())))
        AgentTeamExecutionRuntime(history).use { runtime ->
            runtime.start(start, request) { AgentSubagentOutput(assessment.toString()) }.await()
            assertTrue(history.advanceGoal(run, launch.coordinatorId, 1000))
            val pending = requireNotNull(history.deliveryCheckpoint(run))
            var directory = launch
            assertTrue(history.reconcileGoalRecruits(run, pending.definition.primaryMemberId) { recruits ->
                assertEquals(2, recruits.size)
                val (updated, admitted) = CollaborationGoalRecruitment.project(directory, recruits, names)
                directory = updated
                assertEquals(directory, CollaborationGoalRecruitment.project(updated, recruits, names).first)
                admitted
            })
            val restored = requireNotNull(CollaborationGroupCodec.decode(CollaborationGroupCodec.encode(directory)))
            assertEquals(8, restored.members.size)
            val published = requireNotNull(history.deliveryCheckpoint(run))
            val work = published.definition.members.filter { CollaborationGoalLoop.WORK_ID in it.context }
            assertEquals(7, work.size)
            assertEquals((0..6).map { "route-$it" }.toSet(), work.map { it.context[CollaborationGoalLoop.WORK_ID] }.toSet())
            assertEquals(restored.members.drop(1).map { it.id }.toSet(), work.map(CollaborationTeamOrganization::person).toSet())
            val snapshot = requireNotNull(history.snapshot(run))
            assertEquals(Action.RESUME, decision(restored, published, snapshot, hasLiveHandle = false))
            assertEquals(Action.UNAVAILABLE, decision(restored.copy(launchMemberIds = emptyList()), published, snapshot))
            assertEquals(Action.UNAVAILABLE, decision(restored.copy(launchMemberIds = restored.members.map { it.id }), published, snapshot))
            assertTrue(!history.advanceGoal(run, launch.coordinatorId, 1001))
            val executed = java.util.concurrent.ConcurrentLinkedQueue<String>()
            runtime.resume(requireNotNull(history.resumeCheckpoint(run))) { task ->
                task.member.context[CollaborationGoalLoop.WORK_ID]?.let(executed::add)
                AgentSubagentOutput(assessment.toString())
            }.await()
            assertEquals((0..6).map { "route-$it" }, executed.sorted())
        }
    }

    @Test fun legacyPairCanStillResumeWithoutALaunchManifest() {
        val legacy = group.copy(launchMemberIds = emptyList())
        val decoded = requireNotNull(CollaborationGroupCodec.decode(CollaborationGroupCodec.encode(legacy)))
        assertEquals(Action.RESUME, decision(decoded, hasLiveHandle = false))
    }

    private fun recruitedBatch(): RecruitedBatch = runBlocking {
        val names = listOf("Alex", "Sam", "Robin", "Jamie")
        val history = InMemoryAgentTeamExecutionStore { names }
        val vacancies = JSONArray()
        val jobs = JSONArray()
        for ((id, role) in listOf("outbound" to "Outbound timetable checker", "return" to "Return timetable checker")) {
            val assignment = "Compare the $id bus times."
            vacancies.put(JSONObject().put("id", id).put("template_member", group.members.last().id)
                .put("role", role).put("scope", assignment).put("reason", "Check the two trip directions separately."))
            jobs.put(JSONObject().put("id", "check-$id").put("stage", "VERIFY")
                .put("member", "recruit:$id").put("assignment", assignment))
        }
        jobs.put(JSONObject().put("id", "list-stops").put("stage", "EXPLORE").put("member", group.coordinatorId)
            .put("assignment", "List the stops on the proposed route."))
        jobs.put(JSONObject().put("id", "check-fares").put("stage", "EXECUTE").put("member", group.members.last().id)
            .put("assignment", "Compare the Saturday fares."))
        val assessment = JSONObject().put("format", CollaborationGoalLoop.FORMAT).put("decision", "continue")
            .put("summary", "Check the printed timetable in both directions.").put("recruit", vacancies)
            .put("work", jobs).put("blockers", JSONArray()).put("criteria", JSONArray().put(JSONObject()
                .put("id", "times").put("requirement", "Check both directions").put("status", "open").put("evidence", JSONArray())))
        AgentTeamExecutionRuntime(history).use { runtime ->
            runtime.start(definition, request) { AgentSubagentOutput(assessment.toString()) }.await()
            assertTrue(history.advanceGoal(run, group.coordinatorId, 1000))
            val pending = requireNotNull(history.deliveryCheckpoint(run))
            var directory = group
            assertTrue(history.reconcileGoalRecruits(run, pending.definition.primaryMemberId) { recruits ->
                val (updated, admitted) = CollaborationGoalRecruitment.project(directory, recruits, names)
                directory = updated
                admitted
            })
            RecruitedBatch(directory, pending, requireNotNull(history.deliveryCheckpoint(run)), requireNotNull(history.snapshot(run)))
        }
    }

    private fun assertFourPeopleOwnFiveStages(directory: CollaborationGroup, stages: List<AgentTeamMember>,
        snapshot: AgentTeamExecutionSnapshot) {
        val people = directory.members.associateBy { it.id }
        assertEquals(4, people.size)
        assertEquals(5, stages.size)
        assertEquals(5, stages.map { it.memberId }.toSet().size)
        assertEquals(people.keys, stages.map { it.context.getValue(CollaborationResearchWorkflow.PERSON) }.toSet())
        stages.forEach { stage ->
            val person = people.getValue(stage.context.getValue(CollaborationResearchWorkflow.PERSON))
            val observed = snapshot.members.single { it.memberId == stage.memberId }
            assertEquals(person.id, observed.personId)
            assertEquals(directory.conversationId, stage.context["collaboration_group_id"])
            assertEquals(person.agentId, stage.agentId)
            assertEquals(person.modelId, stage.context["collaboration_model_id"])
        }
        val primary = stages.single { it.memberId == snapshot.primaryMemberId }
        assertNotEquals(directory.coordinatorId, primary.memberId)
        assertEquals(group.coordinatorId, directory.coordinatorId)
        assertEquals(directory.coordinatorId, primary.context[CollaborationResearchWorkflow.PERSON])
    }

    @Test fun publishedRecruitsAndANewAssessmentNodeCanContinueTheOriginalPinnedRun() {
        val (directory, pending, published, snapshot) = recruitedBatch()
        assertEquals(4, directory.members.size)
        val roster = published.definition.members.filter { it.context[CollaborationGoalLoop.ROSTER] == "true" }
        assertEquals(directory.members.map { it.id }.toSet(), roster.map { it.memberId }.toSet())
        assertEquals(2, roster.count { it.context[CollaborationGoalRecruitment.PUBLISHED] == "true" })
        assertFourPeopleOwnFiveStages(directory,
            published.definition.members.filter { it.context[CollaborationGoalLoop.ROSTER] == "false" }, snapshot)
        assertEquals(Action.RESUME, decision(directory, published, snapshot, hasLiveHandle = false))
        assertEquals(Action.UNAVAILABLE, decision(directory, pending, snapshot, hasLiveHandle = false))
        for (changed in listOf(route.copy(target = "desktop_other:codex"), route.copy(model = "other-model"),
            route.copy(digest = "replacement-pin"))) {
            assertEquals(Action.UNAVAILABLE, decision(directory, published, snapshot, pin = changed, hasLiveHandle = false))
        }
    }

    @Test fun fourPublishedRosterRowsAndOneAssessmentRowResumeWithoutAddingAPerson() {
        val (directory, _, published, previous) = recruitedBatch()
        val rows = published.definition.members
        val roster = rows.filter { it.context[CollaborationGoalLoop.ROSTER] == "true" }
        val assessment = rows.single { it.memberId == previous.primaryMemberId }.copy(dependsOnAgentIds = emptySet())
        val batch = published.definition.copy(members = roster + assessment)
        val history = InMemoryAgentTeamExecutionStore().apply { create(batch, published.request) }
        val checkpoint = requireNotNull(history.deliveryCheckpoint(run))
        val interrupted = requireNotNull(history.markInterrupted(run))
        assertFourPeopleOwnFiveStages(directory, checkpoint.definition.members, interrupted)
        assertEquals(Action.RESUME, decision(directory, checkpoint, interrupted, hasLiveHandle = false))
    }

    @Test fun extraDirectoryRowsBrokenAncestryAndUnboundWorkNodesCannotBorrowRecruitAdmission() {
        val (directory, _, savedBatch, snapshot) = recruitedBatch()
        val rows = savedBatch.definition.members
        val recruit = rows.first { it.context[CollaborationGoalLoop.ROSTER] == "true" &&
            it.context[CollaborationGoalRecruitment.PUBLISHED] == "true" }
        val worker = rows.single { it.context[CollaborationResearchWorkflow.PERSON] == recruit.memberId &&
            it.context[CollaborationGoalLoop.ROSTER] == "false" }
        fun checkDenied(owner: CollaborationGroup, members: List<AgentTeamMember>) {
            val changed = savedBatch.copy(definition = savedBatch.definition.copy(members = members))
            assertEquals(Action.UNAVAILABLE, decision(owner, changed, snapshot, hasLiveHandle = false))
        }
        val outsider = directory.members.last().copy(id = "unpublished-person", name = "Taylor")
        val extra = directory.copy(members = directory.members + outsider)
        checkDenied(extra, rows)
        val unproven = rows.first { it.memberId == directory.coordinatorId }.let {
            it.copy(instanceId = outsider.id, context = it.context + (CollaborationResearchWorkflow.PERSON to outsider.id))
        }
        checkDenied(extra, rows + unproven)
        for (replacement in listOf(
            recruit.copy(context = recruit.context + (CollaborationGoalRecruitment.TEMPLATE to "unknown-template")),
            recruit.copy(context = recruit.context + (CollaborationGoalRecruitment.TEMPLATE to recruit.memberId)),
            recruit.copy(context = recruit.context + (CollaborationGoalRecruitment.SIGNATURE to "changed")),
            worker.copy(agentId = "desktop_other:codex"),
            worker.copy(context = worker.context + ("collaboration_model_id" to "other-model")),
            worker.copy(context = worker.context + (CollaborationResearchWorkflow.PERSON to outsider.id))
        )) checkDenied(directory, rows.map { if (it.memberId == replacement.memberId) replacement else it })
    }
}

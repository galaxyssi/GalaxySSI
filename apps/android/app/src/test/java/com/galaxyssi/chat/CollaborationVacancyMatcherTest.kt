package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationVacancyMatcherTest {
    private fun person(id: String) = AgentTeamMember("fixture", AgentDeliveryMode.IGNORE, role = "tester",
        instanceId = id, context = mapOf(CollaborationResearchWorkflow.PERSON to id,
            "collaboration_group_id" to "group", "collaboration_name" to id))
    private val team = listOf(person("lead"), person("a"), person("b"))
    private val checkpoint = CollaborationTeamOrganization.Checkpoint(coordinatorId = "lead", settled = true,
        finishedAuthors = mapOf("draft" to "b", "data" to "a"), finishedWork = setOf("draft", "data"))
    private fun vacancy(id: String) = JSONObject().put("id", id).put("template_member", "a")
        .put("role", "tester").put("scope", "Scope $id").put("reason", "Test $id")
    private fun work(id: String) = JSONObject().put("id", id).put("stage", "EXECUTE")
        .put("member", "recruit:$id").put("assignment", "Inspect example $id")
    private fun plan(vararg work: JSONObject, people: List<AgentTeamMember> = team,
                     state: CollaborationTeamOrganization.Checkpoint = checkpoint) =
        CollaborationGoalRecruitment.plan(people, JSONArray(work.map { vacancy(it.getString("id")) }),
            JSONArray(work.toList()), emptyList(), state)

    @Test fun flexibleJobCannotTakeTheOnlyIndependentReviewerAndOwnTestDataIsNotAReviewSubject() {
        val review = work("review").put("stage", "VERIFY").put("independent_review", true)
            .put("depends_on", JSONArray(listOf("draft", "data"))).put("review_targets", JSONArray(listOf("draft")))
        val task = work("open")
        for (p in listOf(plan(task, review), plan(review, task))) {
            assertEquals("", p.error)
            assertEquals(3, p.people.size)
            assertEquals(mapOf("recruit:open" to "b", "recruit:review" to "a"), p.aliases)
            assertEquals(1, p.choices.getValue("review").eligible)
            assertEquals(2, p.choices.getValue("open").eligible)
        }
    }

    @Test fun milestoneReviewUsesTheActualSubjectAuthorNotTheSupplierOfSupportingData() {
        val subject = "a".repeat(64)
        val evidence = "b".repeat(64)
        val job = work("check").put("stage", "VERIFY").put("independent_review", true)
            .put("uses_milestones", JSONArray(listOf(subject, evidence)))
            .put("review_milestones", JSONArray(listOf(subject)))
        val result = plan(job, state = checkpoint.copy(milestoneAuthors = mapOf(subject to "a", evidence to "b")))
        assertEquals("", result.error)
        assertEquals("b", result.aliases["recruit:check"])
    }

    @Test fun bindingLaterInTheListIsReservedBeforeNewVacancy() {
        val bound = plan(work("bound"))
        val next = plan(work("new"), work("bound"), people = bound.people)
        assertEquals("", next.error)
        assertEquals("a", next.aliases["recruit:bound"])
        assertTrue(next.choices.getValue("bound").bound)
        assertEquals("b", next.aliases["recruit:new"])
    }

    @Test fun equallyEligibleRolesShareWorkWithoutTreatingMissingMeasurementsAsQuality() {
        val receipt = CollaborationTeamOrganizationProjection.Receipt(
            CollaborationTeamOrganizationProjection.OwnerKey("run", "d", 0), "a", 1L, "a".repeat(64))
        val next = plan(work("new"), state = checkpoint.copy(receipts = mapOf("data" to receipt)))
        assertEquals("b", next.aliases["recruit:new"])
    }

    @Test fun allSmallEligibilityGraphsReachTheExhaustiveMaximumWithoutDuplicatingAWorker() {
        val ids = listOf("a", "b", "c")
        for (bits in 0 until 512) {
            val edges = List(3) { slot -> ids.filterIndexed { i, _ -> bits and (1 shl (3 * slot + i)) != 0 } }
            fun optimum(index: Int, used: Set<String>): Int {
                if (index == edges.size) return used.size
                return maxOf(optimum(index + 1, used), (edges[index] - used).maxOfOrNull {
                    optimum(index + 1, used + it)
                } ?: 0)
            }
            val assignment = CollaborationVacancyMatcher.match(edges)
            assignment.forEachIndexed { i, id -> assertTrue(id == null || id in edges[i]) }
            val assigned = assignment.filterNotNull()
            assertEquals(assigned.size, assigned.toSet().size)
            assertEquals("graph=$bits", optimum(0, emptySet()), assigned.size)
        }
    }

    @Test fun full1024MemberDirectoryAssignsAll1023JobsWithoutCreatingExtraIdentities() {
        val members = team + (3 until 1024).map { person("p$it") }
        val jobs = Array(1023) { work("w$it") }
        val first = plan(*jobs, people = members)
        assertEquals("", first.error)
        assertEquals(CollaborationGroup.MAX_MEMBERS, first.people.size)
        assertEquals(1023, first.aliases.values.toSet().size)
        assertFalse("lead" in first.aliases.values)
        assertEquals(1023, first.organization!!.subgroups.size)
        val replay = plan(*jobs, people = first.people)
        assertEquals("", replay.error)
        assertEquals(first.aliases, replay.aliases)
        assertTrue(replay.choices.values.all { it.bound })
        val next = plan(*Array(1023) { work("next$it") }, people = first.people)
        assertEquals("", next.error)
        assertEquals(first.aliases.values.toSet(), next.aliases.values.toSet())
        assertEquals(first.aliases, plan(*jobs, people = next.people).aliases)
    }

    @Test fun fullAliasHistoryStillHonorsOldBindingsAndLeavesOthersAvailable() {
        val first = plan(work("bound"))
        val key = "collaboration_research_recruit_bindings"
        val roster = first.people.map { member ->
            if (key !in member.context) member else {
                val aliases = JSONObject(member.context.getValue(key))
                repeat(1023) { aliases.put("past$it", "prior") }
                member.copy(context = member.context + (key to aliases.toString()))
            }
        }
        assertEquals("b", plan(work("new"), people = roster).aliases["recruit:new"])
        assertEquals("a", plan(work("bound"), people = roster).aliases["recruit:bound"])
    }

    @Test fun saturatedWorkersAreNotResearchedForEveryRemainingVacancy() {
        val workers = List(512) { "p$it" }
        val assigned = CollaborationVacancyMatcher.match(List(1023) { workers } + listOf(workers + "spare"))
        assertEquals(513, assigned.filterNotNull().size)
        assertEquals("spare", assigned.last())
    }
}

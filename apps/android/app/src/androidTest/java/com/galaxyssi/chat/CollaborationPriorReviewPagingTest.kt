package com.galaxyssi.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.galaxyssi.chat.CollaborationTeamOrganizationProjection as Projection
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationPriorReviewPagingTest {
    @Test fun previousRoundPublicationIsPageableOnlyFromItsAssignedHostDispatch() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val group = "prior-review-${UUID.randomUUID()}"
        val run = "$group:run"
        val contact = "fixture:codex"
        fun member(node: String, person: String, work: String) = AgentTeamMember(contact, AgentDeliveryMode.OBSERVE,
            instanceId = node, context = mapOf("collaboration_group_id" to group, CollaborationGoalLoop.WORK_ID to work,
                CollaborationResearchWorkflow.PERSON to person, CollaborationResearchWorkflow.STAGE to "VERIFY"))
        val writer = member("host-dispatch-17", "writer", "draft")
        val sibling = member("host-dispatch-23", "writer", "notes")
        val reader = member("host-review", "reader", "check").let { it.copy(context = it.context + mapOf(
            CollaborationWorkGraph.INDEPENDENT to "true", CollaborationReviewTargets.CONTEXT to "[\"draft\"]",
            CollaborationWorkGraph.PREVIOUS_DEPENDENCIES to "[\"draft\",\"notes\"]")) }
        val scope = Projection.Scope(run, "team", group, group, "turn")
        val writers = listOf(writer, sibling)
        val completed = Projection.project(scope, Projection.Ownership(0, writers.map { Projection.Binding(it, 0) }),
            writers.mapIndexed { i, m -> Projection.HostEvent(0, AgentSubagentEvent(i + 1L, run, m.memberId,
                AgentSubagentEventKinds.CHILD_SUCCEEDED, childStatus = AgentSubagentStatus.SUCCEEDED,
                result = AgentSubagentChildResult(run, m.memberId, run, 1, AgentSubagentStatus.SUCCEEDED, output = "Summary only",
                    startedAtMillis = 1, completedAtMillis = 2, provenance = AgentSubagentProvenance("agent-team", "team", run,
                        mapOf("instance_id" to m.memberId, "agent_id" to contact))))) })
        val request = AgentRunRequest(group, "turn", "task", runId = run, goal = "Review draft",
            context = Projection.finishedContext(completed) + (CollaborationGoalLoop.ROUND to "2"))
        val graph = AgentTeamExecutionCheckpoint(AgentTeamDefinition("team", contact, listOf(reader),
            primaryInstanceId = reader.memberId), request, emptyMap(), 0)
        val child = request.copy(parentRunId = run, runId = stableAgentTeamMemberRunId(run, reader.memberId),
            idempotencyKey = "${request.idempotencyKey}:${reader.memberId}", deliveryMode = AgentDeliveryMode.OBSERVE,
            context = mapOf(CollaborationGoalLoop.ROUND to "2", "producer_node" to sibling.memberId))
        val execution = AgentTeamMemberExecutionContext(reader, child, AgentSubagentContextHandoff("", emptyList(), 0, 0, false),
            1, AgentSubagentProvenance())
        val bound = CollaborationReviewOriginals.bindForExecution(graph, execution)
        val scopeForDispatch = CollaborationWorkspaceAccess.from(bound)
        assertEquals(setOf(writer.memberId), scopeForDispatch.dependencyNodes)
        assertTrue(graph.definition.members.single().dependsOnAgentIds.isEmpty())

        val source = AgentTeamDispatchIds.sourceMessageId("member:${child.idempotencyKey}")
        val delivery = AgentPendingDelivery(source, group, child.messageId, child.taskId, contact)
        val owner = AgentManagedResponseRecord(child.runId, run, contact, AgentDeliveryMode.OBSERVE, source, contact,
            group, child.messageId, child.taskId)
        val restored = requireNotNull(CollaborationLateResult.execution(graph, owner))
        assertEquals(scopeForDispatch, CollaborationWorkspaceAccess.from(restored))
        val groups = CollaborationGroupStore(ctx)
        val owners = EncryptedAgentManagedResponseLedger(ctx)
        val workspace = CollaborationResearchWorkspace(ctx)
        groups.update(group) { it.copy(workflow = CollaborationWorkflow.RESEARCH, coordinatorId = "writer",
            members = listOf("writer", "reader").map { id -> CollaborationMember(id, id, contact, "Fixture") }) }
        try {
            fun publish(producer: AgentTeamMember, body: String): JSONObject {
                val access = CollaborationWorkspaceAccess(group, run, "turn", 1, producer.memberId, "writer")
                val item = JSONObject().put("id", producer.memberId).put("kind", "artifact").put("title", "Report")
                    .put("body", JSONObject().put("content", body))
                val artifact = JSONObject().put("format", CollaborationResearchArtifact.FORMAT).put("summary", "Summary only")
                    .put("workspace", JSONArray().put(item))
                return workspace.publish(access, artifact.toString()).getJSONArray("revisions").getJSONObject(0)
            }
            val body = "Exact line with quotes: \"version 1\".\n".repeat(325) + "End of assigned draft."
            val ref = publish(writer, body)
            val unrelated = publish(sibling, "Other assignment by the same author")
            val handoff = JSONObject(CollaborationReviewOriginals.resolve(bound, workspace)).getJSONArray("assigned_originals")
            assertEquals(1, handoff.length())
            val subject = handoff.getJSONObject(0)
            assertTrue(CollaborationResearchCandidates.same(ref, subject))
            assertEquals("writer", subject.getString("person_id"))
            assertEquals(writer.memberId, subject.getString("node_id"))
            assertFalse(subject.has("body"))

            CollaborationEvidenceLedger(ctx).bind(source, scopeForDispatch)
            owners.register(owner)
            val access = requireNotNull(CollaborationMemberRecall.assignment(ctx, delivery))
            assertEquals(scopeForDispatch.copy(assignedOriginalsOnly = true), access)
            val input = subject.getJSONObject("read_body")
            val output = StringBuilder()
            var pages = 0
            while (true) {
                val page = JSONObject(CollaborationCloudRecall.execute(ctx, access, input))
                assertEquals("returned", page.getString("status"))
                output.append(page.getString("content"))
                pages++
                if (page.isNull("next_offset")) break
                val next = page.getInt("next_offset")
                assertTrue(next > input.getInt("offset"))
                input.put("offset", next)
            }
            assertTrue(pages > 1)
            val saved = JSONObject(output.toString())
            assertTrue(CollaborationResearchCandidates.same(ref, saved))
            assertEquals(body, saved.getJSONObject("body").getString("content"))
            val forbidden = JSONObject().put("mode", "workspace").put("object_id", unrelated.getString("object_id"))
                .put("revision", unrelated.getInt("revision")).put("offset", 0)
            assertEquals("failed", JSONObject(CollaborationCloudRecall.execute(ctx, access, forbidden)).getString("status"))
        } finally {
            owners.removeOwner(owner.ownerRunId)
            groups.remove(group)
        }
    }
}

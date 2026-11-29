package com.galaxyssi.chat

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationAssignedOriginalsDeviceTest {
    @Test fun pendingReviewerReadsAssignedRevisionAndFrozenDependencyPageButNotSiblingOrHistory() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val g = "assigned-originals-${UUID.randomUUID()}"
        val reviewer = CollaborationWorkspaceAccess(g, "$g:run", "turn", 2, "review", "reader", setOf("author-task", "old-task"))
        val groups = CollaborationGroupStore(ctx)
        val contact = "fixture:codex"
        val source = AgentTeamDispatchIds.sourceMessageId("$g/review")
        val delivery = AgentPendingDelivery(source, g, reviewer.turnId, "review-task", contact)
        val ledger = CollaborationEvidenceLedger(ctx)
        val owners = EncryptedAgentManagedResponseLedger(ctx)
        val owner = AgentManagedResponseRecord(stableAgentTeamMemberRunId(reviewer.runId, reviewer.nodeId),
            reviewer.runId, contact, AgentDeliveryMode.OBSERVE, source, contact, g, reviewer.turnId, delivery.taskId)
        groups.update(g) { it.copy(workflow = CollaborationWorkflow.RESEARCH, coordinatorId = "author",
            members = listOf("reader", "author").map { id -> CollaborationMember(id, id, contact, "Fixture") }) }
        try {
            ledger.bind(source, reviewer)
            owners.register(owner)
            val access = requireNotNull(CollaborationMemberRecall.assignment(ctx, delivery))
            assertTrue(access.assignedOriginalsOnly)
            val space = CollaborationResearchWorkspace(ctx)
            fun publish(node: String, turn: String): JSONObject {
                val writer = reviewer.copy(nodeId = node, personId = "author", turnId = turn, round = 1)
                val raw = JSONObject().put("format", CollaborationResearchArtifact.FORMAT).put("summary", "Draft")
                    .put("workspace", JSONArray().put(JSONObject().put("id", "draft-$node").put("kind", "artifact")
                        .put("title", node).put("body", JSONObject().put("content", "exact-$node-$turn"))))
                val result = space.publish(writer, raw.toString())
                assertEquals(result.toString(), "recorded", result.optString("status"))
                return result.getJSONArray("revisions").getJSONObject(0)
            }
            fun read(ref: JSONObject) = JSONObject(CollaborationCloudRecall.execute(ctx, access,
                JSONObject().put("mode", "workspace").put("object_id", ref.getString("object_id"))
                    .put("revision", ref.getInt("revision")).put("offset", 0)))
            val draft = publish("author-task", "turn")
            assertTrue(read(draft).getString("content").contains("exact-author-task-turn"))
            assertEquals("failed", read(publish("sibling", "turn")).getString("status"))
            assertEquals("failed", read(publish("old-task", "other-turn")).getString("status"))
            val contracts = CollaborationGoalContractStore(ctx)
            val published = contracts.publish(reviewer, "Fixture goal", "[]", mapOf("Dependency evidence" to draft.toString()))
            assertEquals("ok", contracts.bind(reviewer, published.getString("snapshot_id")).getString("status"))
            val page = JSONObject(CollaborationCloudRecall.execute(ctx, access, JSONObject().put("mode", "goal_contract")
                .put("section", "context:Dependency evidence")))
            assertEquals("returned", page.getString("status"))
            assertTrue(page.toString().contains(draft.getString("sha256")))
            owners.removeOwner(owner.ownerRunId)
            assertNull(CollaborationMemberRecall.assignment(ctx, delivery))
        } finally {
            owners.removeOwner(owner.ownerRunId)
            groups.remove(g)
        }
    }
}

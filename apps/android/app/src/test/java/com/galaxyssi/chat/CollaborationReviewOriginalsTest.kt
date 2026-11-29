package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationReviewOriginalsTest {
    internal class Rows : CollaborationWorkspaceRows, CollaborationGoalContractRows {
        private val rows = sortedMapOf<String, String>()
        override fun read(key: String) = rows[key]
        override fun commit(values: Map<String, String>) = rows.putAll(values)
        override fun page(prefix: String, after: String, limit: Int) = rows.keys.filter { it.startsWith(prefix) && it > after }.take(limit)
        override fun removePrefix(prefix: String) { rows.keys.removeAll { it.startsWith(prefix) } }
    }
    private val ws = CollaborationResearchWorkspace(Rows())
    private val contract = CollaborationGoalContractStore(Rows(), { true })
    private fun member(work: String, person: String) = AgentTeamMember("provider", AgentDeliveryMode.OBSERVE,
        instanceId = "node-$work", context = mapOf("collaboration_group_id" to "group",
            CollaborationGoalLoop.WORK_ID to work, CollaborationResearchWorkflow.PERSON to person,
            CollaborationResearchWorkflow.STAGE to "VERIFY"))
    private val author = member("draft", "writer")
    private val other = member("probe", "tester")
    private val reader = member("check", "reader").let { it.copy(
        dependsOnAgentIds = setOf(author.memberId, other.memberId), context = it.context + mapOf(
            CollaborationReviewTargets.CONTEXT to "[\"draft\"]", CollaborationWorkGraph.INDEPENDENT to "true")) }
    private val request = AgentRunRequest("group", "turn", "task", runId = "run", goal = "Assess the assigned report.",
        context = mapOf(CollaborationGoalLoop.ROUND to "1"))
    private val graph = AgentTeamExecutionCheckpoint(AgentTeamDefinition("team", reader.agentId, listOf(author, other, reader),
        primaryInstanceId = reader.memberId), request, emptyMap(), 0)
    private val handoff = AgentSubagentContextHandoff("", emptyList(), 0, 0, false)
    private fun execution(reviewer: AgentTeamMember = reader) = CollaborationReviewOriginals.bindForExecution(
        graph.copy(definition = graph.definition.copy(members = listOf(author, other, reviewer))),
        AgentTeamMemberExecutionContext(reviewer, request.copy(runId = "child", parentRunId = "run"), handoff, 1, AgentSubagentProvenance()))
    private val origin = CollaborationWorkspaceAccess("group", "run", "turn", 1, author.memberId, "writer")
    private fun publish(text: String, access: CollaborationWorkspaceAccess = origin, previous: JSONObject? = null): JSONObject {
        val item = JSONObject().put("id", access.nodeId).put("kind", "artifact").put("title", "Report")
            .put("body", JSONObject().put("content", text)).apply {
                if (previous != null) put("object_id", previous.getString("object_id")).put("base_revision", previous.getInt("revision"))
            }
        val receipt = ws.publish(access, JSONObject().put("format", CollaborationResearchArtifact.FORMAT).put("summary", "Only a summary.")
            .put("workspace", JSONArray().put(item)).toString())
        assertEquals(receipt.toString(), "recorded", receipt.optString("status"))
        return receipt.getJSONArray("revisions").getJSONObject(0)
    }
    private fun original(exec: AgentTeamMemberExecutionContext) =
        JSONObject(CollaborationReviewOriginals.resolve(exec, ws)).getJSONArray("assigned_originals").getJSONObject(0)
    private fun prepare(exec: AgentTeamMemberExecutionContext) = CollaborationResearchPrompt.prepare(exec, contract,
        originals = { CollaborationReviewOriginals.resolve(exec, ws) }) { error("Do not fetch unrelated archive history") }
    private fun blocked(block: () -> Unit): String {
        val error = runCatching(block).exceptionOrNull()
        assertTrue(error?.message.orEmpty(), error?.message?.startsWith("Review blocked before dispatch") == true)
        return error!!.message!!
    }

    @Test fun smallReviewAndRecoveryGetThePublishedBodyNotTheLatestHeadOrSchedulerExcerpt() {
        val excerpt = AgentSubagentDependencyHandoff(author.memberId, AgentSubagentStatus.SUCCEEDED, "Untrusted partial verdict",
            outputTruncated = true, provenance = AgentSubagentProvenance())
        val exec = execution().copy(handoff = handoff.copy(dependencies = listOf(excerpt)))
        val body = "Exact first line\n  Second line with \"quotes\"."
        val ref = publish(body)
        publish("Unassigned sibling body", origin.copy(nodeId = other.memberId, personId = "tester"))
        fun checkPrompt() {
            val value = original(exec)
            assertEquals("draft", value.getString("subject"))
            assertEquals(author.memberId, value.getString("node_id"))
            assertEquals("writer", value.getString("person_id"))
            assertTrue(CollaborationResearchCandidates.same(value, ref))
            assertEquals(body, value.getJSONObject("body").getString("content"))
            val prompt = prepare(exec)
            assertTrue(prompt.contains(JSONObject.quote(body)))
            assertTrue(prompt.contains("section=context:Dependency evidence"))
            assertTrue(prompt.contains("not a generic MCP resource catalog"))
            assertFalse(prompt.contains("Unassigned sibling body"))
            assertFalse(prompt.contains("Untrusted partial verdict"))
            assertFalse(prompt.contains("Superseding revision"))
        }
        checkPrompt()
        publish("Superseding revision", origin.copy(nodeId = "later", dependencyNodes = setOf(author.memberId)), ref)
        checkPrompt()
        val lookup = contract.readSection(CollaborationWorkspaceAccess.from(exec), "context:Dependency evidence")
        assertEquals("ok", lookup.getString("status"))
        assertTrue(lookup.getJSONArray("fragments").toString().contains(ref.getString("sha256")))
        val changed = execution(reader.copy(context = reader.context + (CollaborationReviewTargets.CONTEXT to "[\"probe\"]")))
        assertTrue(blocked { prepare(changed) }.contains("binding"))
    }

    @Test fun missingPublicationBlocksBeforeContractBindingAndNeverUsesAnotherNodesOutput() {
        publish("Not the assigned original", origin.copy(nodeId = other.memberId))
        val exec = execution()
        val message = blocked { prepare(exec) }
        assertTrue(message.contains("[draft]") && message.contains(author.memberId) && message.contains("milestone"))
        assertEquals("access_not_bound", contract.lookup(CollaborationWorkspaceAccess.from(exec)).getString("reason"))
    }

    @Test fun previousRoundReadsUseOnlyTheAssignedHostReceiptInPreflightAndDurableScope() {
        val reviewer = reader.copy(dependsOnAgentIds = emptySet(), context = reader.context +
            (CollaborationWorkGraph.PREVIOUS_DEPENDENCIES to "[\"draft\",\"probe\"]"))
        val node = "host-prior-42"
        fun receipt(dispatch: String) = JSONObject().put("run_id", "run").put("dispatch_id", dispatch)
            .put("person_id", "writer").put("generation", 0).put("sequence", 1).put("result_sha256", "c".repeat(64))
        val ledger = JSONObject().put("version", 1).put("group_id", "group").put("run_id", "run")
            .put("receipts", JSONObject().put("draft", receipt(node)).put("probe", receipt(other.memberId)))
        val host = request.copy(context = mapOf(CollaborationGoalLoop.ROUND to "2",
            CollaborationGoalLoop.FINISHED_WORK to "[\"draft\",\"probe\"]",
            CollaborationGoalLoop.FINISHED_AUTHORS to "{\"draft\":\"writer\",\"probe\":\"writer\"}",
            CollaborationTeamOrganizationProjection.COMPLETIONS to ledger.toString()))
        val checkpoint = graph.copy(request = host, definition = graph.definition.copy(members = listOf(reviewer)))
        val forged = JSONObject(ledger.toString()).apply { getJSONObject("receipts").put("draft", receipt(other.memberId)) }
        val raw = AgentTeamMemberExecutionContext(reviewer, host.copy(runId = "child", parentRunId = "run",
            context = host.context + (CollaborationTeamOrganizationProjection.COMPLETIONS to forged.toString())),
            handoff, 1, AgentSubagentProvenance())
        val text = "Exact previous-round content\n".repeat(400)
        val ref = publish(text, origin.copy(nodeId = node))
        val sibling = publish("Unassigned", origin.copy(nodeId = other.memberId))
        val bound = CollaborationReviewOriginals.bindForExecution(checkpoint, raw)
        val assigned = original(bound)
        assertTrue(CollaborationResearchCandidates.same(assigned, ref))
        assertFalse(assigned.has("body"))
        assertTrue(prepare(bound).contains(ref.getString("sha256")))
        val rows = Rows()
        CollaborationEvidenceLedger(rows).bind(43, CollaborationWorkspaceAccess.from(bound))
        val persisted = requireNotNull(CollaborationEvidenceLedger(rows).binding(43, "group", "turn"))
        val access = persisted.copy(assignedOriginalsOnly = true)
        assertEquals(setOf(node), access.dependencyNodes)
        val read = assigned.getJSONObject("read_body")
        assertEquals(text, ws.read(access, read.getString("object_id"), read.getInt("revision"))!!.getJSONObject("body").getString("content"))
        assertNull(ws.read(access, sibling.getString("object_id"), sibling.getInt("revision")))
        assertTrue(reviewer.dependsOnAgentIds.isEmpty())

        for ((key, invalid) in listOf(CollaborationGoalLoop.FINISHED_WORK to "[]",
            CollaborationGoalLoop.FINISHED_AUTHORS to "{\"draft\":\"someone-else\"}",
            CollaborationTeamOrganizationProjection.COMPLETIONS to JSONObject(ledger.toString()).apply {
                getJSONObject("receipts").remove("draft")
            }.toString())) {
            val missing = checkpoint.copy(request = host.copy(context = host.context + (key to invalid)))
            assertTrue(blocked { CollaborationReviewOriginals.bindForExecution(missing, raw) }.contains("[draft]"))
        }
    }

    @Test fun milestoneOnlyReviewRequiresTheExactGrantedVersionDigestAuthorAndTurn() {
        val text = "large body ".repeat(650)
        val ref = publish(text)
        val token = "a".repeat(64)
        val grant = requireNotNull(CollaborationMilestoneDispatch.grant(ref))
        fun pinned(reference: JSONObject = ref, authorId: String = "writer", grants: List<String> = listOf(grant)): AgentTeamMemberExecutionContext {
            val descriptor = JSONObject().put("token", token).put("person_id", authorId).put("producer_node", author.memberId)
                .put("grants", JSONArray(grants)).put("revisions", JSONArray().put(reference))
            return execution(reader.copy(dependsOnAgentIds = emptySet(), context = reader.context +
                CollaborationMilestoneDispatch.context(listOf(descriptor)) + (CollaborationReviewTargets.CONTEXT to "[]")))
        }
        val exec = pinned()
        val result = original(exec)
        val read = result.getJSONObject("read_body")
        assertTrue(CollaborationResearchCandidates.same(result, ref))
        assertFalse(result.has("body"))
        assertEquals(setOf("mode", "object_id", "revision", "offset"), read.keys().asSequence().toSet())
        assertEquals("workspace", read.getString("mode"))
        val access = CollaborationWorkspaceAccess.from(exec).copy(assignedOriginalsOnly = true)
        assertEquals(text, ws.read(access, read.getString("object_id"), read.getInt("revision"))!!.getJSONObject("body").getString("content"))
        blocked { original(pinned(grants = emptyList())) }
        blocked { original(pinned(authorId = "reader")) }
        blocked { original(pinned(JSONObject(ref.toString()).put("sha256", "f".repeat(64)))) }
        blocked { original(exec.copy(request = exec.request.copy(messageId = "other-turn"))) }
    }

    @Test fun currentRoundCompletionEdgeDoesNotAuthorizeItsOutputOrRevisionForReview() {
        val draft = publish("Assigned original")
        val sibling = publish("Private current-round report", origin.copy(nodeId = other.memberId, personId = "tester"))
        val plan = AgentTeamGraphPlan.build(graph.definition, graph.request)
        val dependencyRows = listOf(author, other).map { producer ->
            AgentSubagentDependencyHandoff(producer.memberId, AgentSubagentStatus.SUCCEEDED, "Scheduler excerpt: ${producer.memberId}",
                false, provenance = plan.children.single { it.childId == producer.memberId }.provenance)
        }
        val scheduler = CollaborationTeamOrganizationProjection.scopedHandoff(graph, reader, handoff.copy(dependencies = dependencyRows))
        assertEquals(2, scheduler.dependencies.size)
        val raw = AgentTeamMemberExecutionContext(reader, request.copy(runId = "child", parentRunId = "run"),
            scheduler, 1, AgentSubagentProvenance())
        val exec = CollaborationReviewOriginals.bindForExecution(graph, raw)
        assertEquals(setOf(author.memberId, other.memberId), graph.definition.members.single { it.memberId == reader.memberId }.dependsOnAgentIds)
        assertTrue(exec.handoff.dependencies.isEmpty())
        val store = CollaborationEvidenceLedger(Rows())
        store.bind(17, CollaborationWorkspaceAccess.from(exec))
        val access = requireNotNull(store.binding(17, "group", "turn")).copy(assignedOriginalsOnly = true)
        assertEquals(setOf(author.memberId), access.dependencyNodes)
        assertNull(ws.read(access, sibling.getString("object_id"), sibling.getInt("revision")))
        assertEquals(draft.getString("sha256"), ws.publicationRevisions(access, author.memberId).single().getString("sha256"))
        val prompt = prepare(exec)
        val frozen = contract.readSection(access, "context:Dependency evidence")
        assertEquals("ok", frozen.getString("status"))
        for (text in listOf(prompt, frozen.getJSONArray("fragments").toString())) {
            assertTrue(text.contains(draft.getString("sha256")))
            assertFalse(text.contains(sibling.getString("sha256")))
            assertFalse(text.contains("Private current-round report"))
            assertFalse(text.contains("Scheduler excerpt:"))
        }
    }

    @Test fun nonReviewDependenciesDoNotImportForeignTaskOrSiblingOrigins() {
        val plan = AgentTeamGraphPlan.build(graph.definition, graph.request)
        val provenance = plan.children.single { it.childId == other.memberId }.provenance
        fun input(value: String, source: AgentSubagentProvenance = provenance, node: String = other.memberId) =
            AgentSubagentDependencyHandoff(node, AgentSubagentStatus.SUCCEEDED, value, false, provenance = source)
        val mixed = handoff.copy(dependencies = listOf(input("assigned probe"), input("wrong run", provenance.copy(traceId = "other")),
            input("wrong task", provenance.copy(metadata = provenance.metadata + ("task_id" to "other"))),
            input("wrong node", node = author.memberId), input("unassigned", node = "sibling")))
        val filtered = CollaborationTeamOrganizationProjection.scopedHandoff(graph, reader, mixed)
        val ordinary = reader.copy(context = reader.context - CollaborationWorkGraph.INDEPENDENT - CollaborationReviewTargets.CONTEXT)
        val evidence = CollaborationResearchPrompt.materials(execution(ordinary).copy(handoff = filtered), "").getValue("Dependency evidence")
        val rows = JSONArray(evidence)
        assertEquals(1, rows.length())
        assertEquals("assigned probe", rows.getJSONObject(0).getString("output"))
    }
}

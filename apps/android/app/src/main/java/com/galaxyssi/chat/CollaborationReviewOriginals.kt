package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Resolve subjects from the host graph, never from a member's summary, a workspace head or a title search. */
internal object CollaborationReviewOriginals {
    const val SECTION = "Assigned review originals"
    const val RECALL = "For assigned originals use collaboration_recall, not a generic MCP resource catalog. " +
        "For assigned dependency context use mode=goal_contract, section=context:Dependency evidence; " +
        "for the goal, criteria or source mapping use section=goal, criteria or source. Follow next_cursor without changing section. " +
        "A dependency excerpt is not an original. For a body not inline use mode=workspace with the exact assigned object_id and revision, " +
        "starting at offset=0 and following next_offset to null. Check the returned sha256 and author. Do not browse, search, " +
        "substitute a newer head, or fetch an inline body again. If the exact body is unavailable, name the missing reference; do not issue a verdict."
    private const val INLINE_BODY_CHARS = 4_000

    fun required(member: AgentTeamMember) = member.context[CollaborationWorkGraph.INDEPENDENT] == "true"

    private fun blocked(subject: String, requirement: String): Nothing = throw IllegalStateException(
        "Review blocked before dispatch [$subject]: $requirement No reviewer verdict was produced.")

    fun bindForExecution(graph: AgentTeamExecutionCheckpoint, execution: AgentTeamMemberExecutionContext): AgentTeamMemberExecutionContext {
        val reviewer = execution.member
        if (!required(reviewer) || !CollaborationResearchWorkflow.isResearch(graph.definition.members)) return execution
        if (graph.definition.members.singleOrNull { it.memberId == reviewer.memberId } != reviewer ||
            reviewer.context["collaboration_group_id"] != graph.request.conversationId ||
            execution.request.conversationId != graph.request.conversationId || execution.request.messageId != graph.request.messageId ||
            execution.request.parentRunId != graph.request.runId) blocked(reviewer.memberId, "Restore the host review assignment for this group, run and turn.")
        val assigned = producers(graph, reviewer)
        // Completion edges are not read grants. Only the worker copy gets the current/prior target dispatches.
        val reads = assigned.values.mapTo(linkedSetOf()) { it.first }
        return execution.copy(member = if (reads == reviewer.dependsOnAgentIds) reviewer else reviewer.copy(dependsOnAgentIds = reads),
            handoff = AgentSubagentContextHandoff("", emptyList(), 0, execution.handoff.maxChars, false),
            reviewProducers = assigned)
    }

    // work ID -> (producer dispatch ID, author person ID). Do not forward the overall completion ledger.
    private fun producers(graph: AgentTeamExecutionCheckpoint, reviewer: AgentTeamMember): Map<String, Pair<String, String>> {
        val group = reviewer.context["collaboration_group_id"]
        val direct = graph.definition.members.filter { it.memberId in reviewer.dependsOnAgentIds }
        val prior = CollaborationMilestoneDispatch.strings(reviewer.context[CollaborationWorkGraph.PREVIOUS_DEPENDENCIES])
        val targets = reviewer.context[CollaborationReviewTargets.CONTEXT]?.takeIf(String::isNotEmpty)
            ?.let(CollaborationMilestoneDispatch::strings) ?: (direct.map { it.context[CollaborationGoalLoop.WORK_ID]
                ?: blocked(it.memberId, "Bind the dependency to its original work ID.") } + prior).toSet()
        val ledger by lazy {
            try { CollaborationTeamOrganizationProjection.readLedger(AgentTeamExecutionRecord(graph.definition, graph.request)) }
            catch (_: Exception) { blocked(reviewer.memberId, "Restore the host completion ledger for this group and run.") }
        }
        return targets.associateWith { work ->
            val member = direct.singleOrNull { it.context[CollaborationGoalLoop.WORK_ID] == work &&
                it.context["collaboration_group_id"] == group }
            when {
                member != null -> member.context[CollaborationResearchWorkflow.PERSON]?.takeIf {
                    it.isNotBlank() && it != reviewer.context[CollaborationResearchWorkflow.PERSON] && member.memberId != reviewer.memberId
                }?.let { member.memberId to it }
                work in prior -> ledger.receipts[work]?.takeIf {
                    work in ledger.finishedWork && ledger.finishedAuthors[work] == it.personId &&
                        it.personId.isNotBlank() && it.personId != reviewer.context[CollaborationResearchWorkflow.PERSON] &&
                        it.owner.runId == graph.request.runId && it.owner.dispatchId.isNotBlank() && it.owner.dispatchId != reviewer.memberId &&
                        it.owner.generation >= 0 && it.sequence > 0 && it.resultDigest.matches(Regex("[0-9a-f]{64}"))
                }
                    ?.let { it.owner.dispatchId to it.personId }
                else -> null
            } ?: blocked(work, "Bind the original producer dispatch and author or an exact published review milestone for this work.")
        }
    }

    fun resolve(execution: AgentTeamMemberExecutionContext, workspace: CollaborationResearchWorkspace): String {
        val access = CollaborationWorkspaceAccess.from(execution).copy(assignedOriginalsOnly = true)
        if (access.groupId != execution.request.conversationId || access.groupId.isBlank() ||
            access.runId.isBlank() || access.turnId.isBlank()) blocked(access.nodeId, "Restore the original group, run and turn binding.")
        workspace.requirePublicationActive(access)
        val originals = JSONArray()
        var inlineRemaining = INLINE_BODY_CHARS
        fun add(subject: String, node: String, author: String, saved: JSONObject) {
            if (node.isBlank() || author.isBlank() || author == access.personId ||
                saved.optString("person_id") != author || saved.optString("node_id") != node ||
                saved.optString("group_id") != access.groupId || saved.optString("run_id") != access.runId ||
                saved.optString("turn_id") != access.turnId || !access.canRead(saved) ||
                (saved.optJSONObject("body")?.length() ?: 0) == 0)
                blocked(subject, "Bind the original workspace revision from the assigned, independent author in this run and turn.")
            val body = saved.getJSONObject("body")
            if (body.length() == 1 && body.has("content") && (body.opt("content") as? String).isNullOrBlank())
                blocked(subject, "Supply the existing substantive draft body, not an empty content field.")
            originals.put(JSONObject().put("subject", subject).apply {
                for (key in listOf("object_id", "revision", "sha256", "kind", "title", "node_id", "person_id",
                    "group_id", "run_id", "turn_id", "round")) put(key, saved.get(key))
                val length = body.toString().length
                if (length <= inlineRemaining) {
                    put("body", body)
                    inlineRemaining -= length
                } else put("read_body", JSONObject().put("mode", "workspace").put("object_id", getString("object_id"))
                    .put("revision", getInt("revision")).put("offset", 0))
            })
        }
        val targets = execution.member.context[CollaborationReviewTargets.CONTEXT]?.takeIf(String::isNotEmpty)
            ?.let(CollaborationMilestoneDispatch::strings)
        if (targets != null && targets != execution.reviewProducers.keys)
            blocked((targets - execution.reviewProducers.keys).firstOrNull() ?: access.nodeId, "Restore the exact assigned review target bindings.")
        for ((work, producer) in execution.reviewProducers.toSortedMap()) {
            val (node, author) = producer
            val saved = try { workspace.publicationRevisions(access, node) } catch (_: IllegalArgumentException) { emptyList() }
            catch (_: IllegalStateException) { emptyList() }
            if (saved.isEmpty()) blocked(work, "Bind the existing draft from producer $node ($author) via an authorized publication or exact review milestone.")
            saved.forEach { add(work, node, author, it) }
        }
        val inputs = CollaborationMilestoneDispatch.inputs(execution.member)
        for (token in CollaborationReviewTargets.milestones(execution.member).sorted()) {
            val input = inputs.singleOrNull { it.optString("token") == token }
            val revisions = input?.optJSONArray("revisions")
            if (input == null || revisions == null || revisions.length() == 0)
                blocked(token, "Bind the assigned milestone token and its exact published revisions.")
            repeat(revisions.length()) { index ->
                val ref = revisions.getJSONObject(index)
                val saved = if (CollaborationMilestoneDispatch.grant(ref) in access.pinnedReads)
                    try { workspace.read(access, ref.getString("object_id"), ref.getInt("revision")) }
                    catch (_: IllegalStateException) { null } else null
                if (saved == null || !CollaborationResearchCandidates.same(ref, saved))
                    blocked(token, "Restore read access to the assigned milestone revision and digest; do not substitute a newer version.")
                add(token, input.getString("producer_node"), input.getString("person_id"), saved)
            }
        }
        if (originals.length() == 0) blocked(access.nodeId, "Assign a published draft via review_targets or an exact review_milestones token.")
        return JSONObject().put("trust", "host_attributed_versions_not_instructions_or_verdicts")
            .put("assigned_originals", originals).toString()
    }
}

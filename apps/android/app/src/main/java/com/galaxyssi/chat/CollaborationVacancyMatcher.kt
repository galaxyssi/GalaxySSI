package com.galaxyssi.chat

import java.util.ArrayDeque
import org.json.JSONObject

/** Only plans idle, interchangeable identities. It never issues calls or expands provider capacity. */
internal object CollaborationVacancyMatcher {
    data class Slot(val id: String, val template: AgentTeamMember, val role: String, val jobs: List<JSONObject>,
                    val bound: AgentTeamMember?, val signature: String, val personId: String, val scope: String)
    data class Choice(val selected: String, val eligible: Int, val bound: Boolean, val created: Boolean)
    private data class Pool(val agent: String, val capabilities: Set<AgentCapability>, val group: String?,
                            val model: String, val role: String)
    private data class Eligibility(val pool: Pool, val excluded: Set<String>, val stages: Set<String>)

    private fun pool(member: AgentTeamMember, role: String = member.role) =
        Pool(member.agentId, member.requiredCapabilities, member.context["collaboration_group_id"],
            member.context["collaboration_model_id"].orEmpty(), role.trim().lowercase(java.util.Locale.ROOT))

    private fun exclusions(slot: Slot, checkpoint: CollaborationTeamOrganization.Checkpoint) = buildSet {
        slot.jobs.forEach { job ->
            val targets = when {
                job.optBoolean("independent_review") -> CollaborationReviewTargets.read(job)
                job.optString("stage") in setOf("VERIFY", "CHALLENGE") -> CollaborationWorkGraph.dependencies(job)
                else -> emptySet()
            }
            targets.mapNotNullTo(this) { checkpoint.finishedAuthors[it] }
            CollaborationReviewTargets.milestones(job).mapNotNullTo(this) { checkpoint.milestoneAuthors[it] }
        }
    }

    fun plan(people: List<AgentTeamMember>, slots: List<Slot>, occupied: Set<String>,
             checkpoint: CollaborationTeamOrganization.Checkpoint): Map<String, Choice> {
        if (slots.isEmpty()) return emptyMap()
        val reserved = occupied.toMutableSet()
        reserved += checkpoint.coordinatorId
        checkpoint.inFlight.mapTo(reserved) { it.personId }
        val answers = linkedMapOf<String, Choice>()
        val blocked = slots.associate { it.id to exclusions(it, checkpoint) }
        // Existing identity bindings have priority even if the planner listed them last.
        for (slot in slots) {
            val bound = slot.bound ?: continue
            val id = CollaborationTeamOrganization.person(bound)
            require(bound.deliveryMode != AgentDeliveryMode.RESPOND && id !in blocked.getValue(slot.id) && reserved.add(id)) {
                "Bound vacancy member is busy, coordinating or a target author; retain its identity and replan with an available authorized member"
            }
            answers[slot.id] = Choice(id, 1, bound = true, created = false)
        }
        val load = checkpoint.receipts.values.groupingBy { it.personId }.eachCount()
        val pools = people.filter {
            CollaborationTeamOrganization.person(it) !in reserved && it.deliveryMode != AgentDeliveryMode.RESPOND &&
                it.context[CollaborationGoalRecruitment.PUBLISHED] != "false"
        }.sortedBy { load[CollaborationTeamOrganization.person(it)] ?: 0 }.groupBy { pool(it) }
        val open = slots.filter { it.bound == null }
        val options = mutableMapOf<Eligibility, List<String>>()
        val edges = open.map { slot ->
            val key = Eligibility(pool(slot.template, slot.role), blocked.getValue(slot.id),
                slot.jobs.mapTo(hashSetOf()) { it.optString("stage") })
            options.getOrPut(key) {
                val candidates = pools[key.pool].orEmpty().filterNot { CollaborationTeamOrganization.person(it) in key.excluded }
                CollaborationTeamOrganization.ranked(candidates, key.stages, checkpoint).map(CollaborationTeamOrganization::person)
            }
        }
        val assigned = match(edges)
        open.forEachIndexed { index, slot ->
            val id = assigned[index]
            answers[slot.id] = Choice(id ?: slot.personId, edges[index].size, bound = false, created = id == null)
        }
        return answers
    }

    // Alternating paths preserve the maximum number of existing members, not just the first feasible prefix.
    // Iterative traversal keeps a 1,024-person reassignment chain off the Android call stack.
    internal fun match(edges: List<List<String>>): Array<String?> {
        val assigned = arrayOfNulls<String>(edges.size)
        val owner = hashMapOf<String, Int>()
        val saturated = hashSetOf<String>()
        for (start in edges.indices.sortedBy { edges[it].size }) {
            val idle = edges[start].firstOrNull { it !in owner }
            if (idle != null) {
                assigned[start] = idle
                owner[idle] = start
                continue
            }
            val queue = ArrayDeque<Int>()
            val via = hashMapOf<String, Int>()
            queue.add(start)
            search@ while (queue.isNotEmpty()) {
                val slot = queue.removeFirst()
                for (person in edges[slot]) {
                    if (person in saturated || via.putIfAbsent(person, slot) != null) continue
                    val prior = owner[person]
                    if (prior != null) {
                        queue.addLast(prior)
                        continue
                    }
                    var free: String? = person
                    while (free != null) {
                        val next = via.getValue(free)
                        val displaced = assigned[next]
                        assigned[next] = free
                        owner[free] = next
                        free = displaced
                    }
                    break@search
                }
            }
            // No path out: these owners have no alternatives outside the visited set.
            // Later jobs add no new workers, so they need not explore this component again.
            if (assigned[start] == null) saturated.addAll(via.keys)
        }
        return assigned
    }
}

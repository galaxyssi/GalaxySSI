package com.galaxyssi.chat

import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Recruitment changes identities and assignments, never provider authority or execution concurrency. */
internal object CollaborationGoalRecruitment {
    const val VACANCY = "collaboration_research_vacancy"
    const val SIGNATURE = "collaboration_research_vacancy_signature"
    const val TEMPLATE = "collaboration_research_recruit_template"
    const val PUBLISHED = "collaboration_research_recruit_published"
    const val FEEDBACK = "collaboration_research_recruit_feedback"
    private const val BINDINGS = "collaboration_research_recruit_bindings"
    // Alias history belongs to a person. It must not consume another person's roster capacity.
    private const val MAX_ALIASES_PER_PERSON = 1024
    data class Plan(val people: List<AgentTeamMember>, val aliases: Map<String, String>, val error: String = "",
                    val organization: CollaborationTeamOrganization.Decision? = null,
                    val choices: Map<String, CollaborationVacancyMatcher.Choice> = emptyMap())

    data class Batch(val requests: JSONArray?, val work: JSONArray)
    private fun capacity(people: List<AgentTeamMember>): Int =
        people.firstOrNull()?.context?.get(CollaborationGoalInput.LIMIT)?.let {
            CollaborationGoalInput.parseSize(it) ?: people.size
        } ?: CollaborationGroup.MAX_MEMBERS
    private val simpleFields = setOf("id", "member", "assignment", "stage", "depends_on",
        "dependency_policy", "independent_review")

    /** Excess independent research becomes vacancies, never additional calls or new work IDs.
     * Explicit recruitment, specialist assignments and graphs with handoffs remain planner-owned. */
    fun balanceExploration(people: List<AgentTeamMember>, batch: Batch,
                           checkpoint: CollaborationTeamOrganization.Checkpoint?): Batch {
        if (checkpoint?.settled != true || checkpoint.inFlight.isNotEmpty() || batch.work.length() < 2 ||
            (batch.requests?.length() ?: 0) != 0 || people.any { it.context[CollaborationDecisionCouncil.ADAPTIVE] != "1" })
            return batch
        val roster = people.associateBy(CollaborationTeamOrganization::person)
        val jobs = List(batch.work.length()) { batch.work.optJSONObject(it) ?: return batch }
        if (jobs.any { item ->
                item.opt("member") !is String || item.optString("member") !in roster ||
                    item.opt("id") !is String || item.optString("id").isBlank() ||
                    item.optString("id") in checkpoint.finishedWork || item.optString("stage") != "EXPLORE" ||
                    item.optBoolean("independent_review") || item.keys().asSequence().any { it !in simpleFields } ||
                    item.has("depends_on") && item.optJSONArray("depends_on")?.length() != 0
            }) return batch
        val seen = hashSetOf<String>()
        val vacancies = JSONArray()
        val spread = JSONArray()
        val idle = roster.keys - jobs.map { it.getString("member") }.toSet() - checkpoint.coordinatorId
        var room = capacity(people) - people.size + idle.count { roster.getValue(it).role == "research contributor" }
        for (item in jobs) {
            val member = item.getString("member")
            val source = roster.getValue(member)
            if (seen.add(member) || room <= 0 || source.role != "research contributor" ||
                member == checkpoint.coordinatorId || source.context[PUBLISHED] == "false") {
                spread.put(item)
                continue
            }
            val key = UUID.nameUUIDFromBytes(JSONArray().put(member).put(item.getString("id")).toString().toByteArray())
            val vacancy = "parallel-$key"
            vacancies.put(JSONObject().put("id", vacancy).put("template_member", member)
                .put("role", source.role).put("scope", "Independent work $key: " + item.optString("assignment").take(1200))
                .put("reason", "Concurrent independent research assigned to the same contributor"))
            spread.put(JSONObject(item.toString()).put("member", "recruit:$vacancy"))
            room--
        }
        return if (vacancies.length() == 0) batch else Batch(vacancies, spread)
    }

    fun plan(people: List<AgentTeamMember>, requests: JSONArray?, work: JSONArray, names: List<String>,
             checkpoint: CollaborationTeamOrganization.Checkpoint? = null): Plan {
        if (checkpoint == null && (requests == null || requests.length() == 0)) return Plan(people, emptyMap())
        return runCatching {
            val roster = people.toMutableList()
            val templates = people.associateBy { it.context.getValue(CollaborationResearchWorkflow.PERSON) }
            val aliases = linkedMapOf<String, String>()
            val jobs = (0 until work.length()).map { work.getJSONObject(it) }
            val occupied = jobs.filter { CollaborationWorkGraph.id(it) !in checkpoint?.finishedWork.orEmpty() }
                .mapTo(hashSetOf()) { it.optString("member") }
            val byAlias = jobs.groupBy { it.optString("member") }
            val boundById = mutableMapOf<String, AgentTeamMember>()
            val bySignature = mutableMapOf<String, AgentTeamMember>()
            val fullHistories = hashSetOf<String>()
            if ((requests?.length() ?: 0) > 0) people.forEach { member ->
                member.context[VACANCY]?.let { boundById[it] = member }
                member.context[SIGNATURE]?.let { bySignature[it] = member }
                val saved = bindings(member)
                if (saved.length() >= MAX_ALIASES_PER_PERSON) fullHistories += CollaborationTeamOrganization.person(member)
                saved.keys().forEach { boundById[it] = member }
            }
            val slots = mutableListOf<CollaborationVacancyMatcher.Slot>()
            val seen = hashSetOf<String>()
            repeat(requests?.length() ?: 0) { index ->
                val item = requests!!.getJSONObject(index)
                val id = item.getString("id").trim()
                require(id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Recruitment needs a stable vacancy ID" }
                require(seen.add(id)) { "Duplicate vacancy ID" }
                val vacancyWork = byAlias["recruit:$id"].orEmpty()
                require(vacancyWork.isNotEmpty()) {
                    "A recruit must have concrete assigned work in this batch"
                }
                val template = requireNotNull(templates[item.getString("template_member")]) { "Use an existing authorized member as template" }
                val role = item.getString("role").trim()
                val scope = item.getString("scope").trim()
                require(role.isNotBlank() && role.length <= 240 && scope.isNotBlank() && scope.length <= 2000 &&
                    item.getString("reason").isNotBlank()) { "Recruitment needs a role, distinct scope and reason" }
                val signature = fingerprint(listOf(template.agentId, template.context["collaboration_model_id"].orEmpty(), role, scope))
                val personId = UUID.nameUUIDFromBytes(
                    "${template.context["collaboration_group_id"]}:recruit:$signature".toByteArray()).toString()
                val sameId = boundById[id]
                require(sameId == null || (if (sameId.context[VACANCY] == id) sameId.context[SIGNATURE]
                    else bindings(sameId).optString(id)) == signature) { "A vacancy ID cannot be reused for a different role or scope" }
                val existing = sameId ?: bySignature[signature] ?: templates[personId]
                require(existing == null || existing.agentId == template.agentId && existing.role.equals(role, true) &&
                    existing.requiredCapabilities == template.requiredCapabilities &&
                    existing.context["collaboration_group_id"] == template.context["collaboration_group_id"] &&
                    existing.context["collaboration_model_id"].orEmpty() == template.context["collaboration_model_id"].orEmpty()) {
                    "Existing member was edited; reuse its current role or choose a distinct scope"
                }
                slots += CollaborationVacancyMatcher.Slot(id, template, role, vacancyWork, existing, signature, personId, scope)
            }
            val choices = checkpoint?.let {
                // A full history can still serve explicit assignments and all of its old aliases.
                val reusable = if (fullHistories.isEmpty()) people else people.filterNot { member ->
                    CollaborationTeamOrganization.person(member) in fullHistories
                }
                CollaborationVacancyMatcher.plan(reusable, slots, occupied, it)
            }.orEmpty()
            val positions = people.mapIndexed { index, member -> CollaborationTeamOrganization.person(member) to index }.toMap()
            slots.forEach { slot ->
                val (id, template, role, _, bound, signature, personId, scope) = slot
                val existing = bound ?: bySignature[signature]
                require(checkpoint == null || bound != null || existing == null) {
                    "Duplicate recruitment scope; reuse one vacancy or specify distinct responsibilities"
                }
                val reused = choices[id]?.takeIf { !it.created && !it.bound }?.let { templates.getValue(it.selected) }
                val person = existing ?: reused ?: run {
                    require(roster.size < capacity(people)) { "Group directory is full; reassign existing members instead" }
                    template.copy(instanceId = personId, deliveryMode = AgentDeliveryMode.IGNORE,
                        role = role, objective = scope, dependsOnAgentIds = emptySet(),
                        context = (template.context - CollaborationGoalLoop.WORK_ID - BINDINGS) + mapOf(
                            CollaborationGoalLoop.ROSTER to "true", CollaborationResearchWorkflow.PERSON to personId,
                            "collaboration_name" to CollaborationNamePolicy.allocate(names, roster.map { it.context["collaboration_name"].orEmpty() }),
                            "_galaxyssi_role_hint" to role, "collaboration_receive_results" to "false",
                            VACANCY to id, SIGNATURE to signature, TEMPLATE to template.context.getValue(CollaborationResearchWorkflow.PERSON),
                            PUBLISHED to "false"
                        )).also {
                            roster.add(it)
                            bySignature[signature] = it
                        }
                }
                aliases["recruit:$id"] = person.context.getValue(CollaborationResearchWorkflow.PERSON)
                if (reused != null) {
                    val position = positions.getValue(CollaborationTeamOrganization.person(reused))
                    roster[position] = reused.copy(context = reused.context + (BINDINGS to bindings(reused).put(id, signature).toString()))
                }
            }
            val identities = roster.mapTo(hashSetOf()) { it.context.getValue(CollaborationResearchWorkflow.PERSON) }
            require((0 until work.length()).all { index -> work.getJSONObject(index).let {
                (aliases[it.optString("member")] ?: it.optString("member")) in identities &&
                    it.optString("assignment").isNotBlank() &&
                    !CollaborationResourceRecovery.isReservedWorkId(it.optString("id")) &&
                    it.optString("stage") in setOf("EXECUTE", "EXPLORE", "CHALLENGE", "VERIFY", "REVISE")
            } }) { "Recruitment and all assignments must form a valid plan" }
            val resolved = jobs.map { item -> JSONObject(item.toString()).also {
                it.put("member", aliases[item.optString("member")] ?: item.optString("member"))
            } }
            if (checkpoint != null) CollaborationTeamOrganization.validateWork(resolved, checkpoint)
            val organization = checkpoint?.let { CollaborationTeamOrganization.allocate(roster, resolved, it) }
            Plan(organization?.people ?: roster, aliases, organization = organization, choices = choices)
        }.getOrElse { Plan(people, emptyMap(), it.message ?: "Invalid recruitment request") }
    }

    private fun fingerprint(parts: List<String>) = UUID.nameUUIDFromBytes(parts.joinToString("\u001f") {
        it.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    }.toByteArray()).toString()

    private fun bindings(member: AgentTeamMember): JSONObject =
        runCatching { JSONObject(member.context[BINDINGS] ?: "{}") }.getOrDefault(JSONObject())

    /** Idempotent projection into the editable group directory; never overwrite user changes. */
    fun project(group: CollaborationGroup, recruits: List<AgentTeamMember>, names: List<String>): Pair<CollaborationGroup, Map<String, String>> {
        val members = group.members.toMutableList()
        val admitted = linkedMapOf<String, String>()
        recruits.forEach { person ->
            val id = person.context.getValue(CollaborationResearchWorkflow.PERSON)
            val template = members.firstOrNull { it.id == person.context[TEMPLATE] } ?: return@forEach
            if (template.agentId != person.agentId || template.modelId != person.context["collaboration_model_id"].orEmpty() ||
                !template.observeMessages || template.participation == CollaborationParticipation.MENTION_ONLY) return@forEach
            val existing = members.firstOrNull { it.id == id }
            if (existing != null) {
                if (existing.agentId == person.agentId && existing.modelId == template.modelId && existing.role == person.role && existing.observeMessages &&
                    existing.participation != CollaborationParticipation.MENTION_ONLY) admitted[id] = existing.name
                return@forEach
            }
            if (members.size >= CollaborationGroup.MAX_MEMBERS) return@forEach
            val proposed = person.context.getValue("collaboration_name")
            val name = if (members.none { it.name.equals(proposed, true) }) proposed else
                CollaborationNamePolicy.allocate(names, members.map { it.name })
            members += CollaborationMember(id = id, name = name, agentId = person.agentId,
                providerLabel = person.context["collaboration_provider"].orEmpty(), role = person.role,
                modelId = template.modelId, receiveResults = false, independentReview = true)
            admitted[id] = name
        }
        return group.copy(members = members).validate() to admitted
    }

    fun applyProjection(record: AgentTeamExecutionRecord, names: Map<String, String>): AgentTeamExecutionRecord {
        val pending = record.definition.members.filter { it.context[CollaborationGoalLoop.ROSTER] == "true" && it.context[PUBLISHED] == "false" }
        val pendingIds = pending.mapTo(hashSetOf()) { it.context.getValue(CollaborationResearchWorkflow.PERSON) }
        val rejected = pendingIds - names.keys
        val removedNodes = record.definition.members.filter { it.context[CollaborationResearchWorkflow.PERSON] in rejected }
            .mapTo(hashSetOf()) { it.memberId }
        // Never run a dependent assignment after deleting the producer it requires.
        do {
            val size = removedNodes.size
            record.definition.members.filter { it.memberId != record.definition.primaryMemberId &&
                it.dependsOnAgentIds.any(removedNodes::contains) }.mapTo(removedNodes) { it.memberId }
        } while (removedNodes.size != size)
        if (record.events.any { it.childId in removedNodes && (it.result != null ||
                it.childStatus?.let { status -> status != AgentSubagentStatus.QUEUED } == true) }) {
            return record.copy(request = record.request.copy(context = record.request.context + (FEEDBACK to
                "Recruitment projection deferred: affected work has already started or returned a result. " +
                    "Retain its identity and history; reconcile authorization at a settled checkpoint without cancelling work.")))
        }
        val members = record.definition.members.filterNot { it.memberId in removedNodes }.map { member ->
            val id = member.context[CollaborationResearchWorkflow.PERSON]
            member.copy(dependsOnAgentIds = member.dependsOnAgentIds - removedNodes,
                context = if (id in pendingIds && id in names) member.context + mapOf(
                    "collaboration_name" to names.getValue(id!!), PUBLISHED to "true") else member.context)
        }
        return record.copy(definition = record.definition.copy(members = members), request = record.request.copy(
            context = record.request.context + (FEEDBACK to if (rejected.isEmpty()) "" else
                "Recruitment was not admitted for $rejected: template was removed/changed or directory capacity exhausted. Reassign authorized existing members or state the missing permission; do not bypass it.") +
                if (rejected.isNotEmpty()) mapOf(CollaborationTeamOrganizationContext.SUMMARY to "") else emptyMap()))
    }
}

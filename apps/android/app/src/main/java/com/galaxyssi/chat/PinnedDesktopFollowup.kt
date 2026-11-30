package com.galaxyssi.chat

import java.util.UUID

/** A confirmed Desktop group owns one run. A later chat turn is not authority to replace that run. */
internal object PinnedDesktopFollowup {
    enum class Action { UNAVAILABLE, FINISHED, RUNNING, RESUME, PAUSE, STOP, QUEUE }

    fun intent(text: String): AgentTeamUserControl? = AgentTeamControlIntent.parse(text)
        ?: AgentTeamUserControl.STOP.takeIf { AutoGoalTeamCommand.parse(text) == AutoGoalTeamCommand.Stop }

    fun decide(group: CollaborationGroup, checkpoint: AgentTeamExecutionCheckpoint?, snapshot: AgentTeamExecutionSnapshot?,
               route: PinnedDesktopTeam.Route?, control: AgentTeamUserControl, intent: AgentTeamUserControl?,
               hasLiveHandle: Boolean): Action {
        val originalTurn = group.confirmedDesktopTurn
        val team = PinnedDesktopTeam.teamId(group.conversationId)
        val run = AgentTeamDispatchIds.supervisorRunId(team)
        if (originalTurn.isBlank() || group.workflow != CollaborationWorkflow.RESEARCH ||
            checkpoint == null || snapshot == null) return Action.UNAVAILABLE
        val request = checkpoint.request
        val definition = checkpoint.definition
        val people = group.members.map { it.id }.toSet()
        if (request.runId != run || request.conversationId != group.conversationId || request.taskId != originalTurn ||
            request.messageId != originalTurn || definition.teamId != team || snapshot.teamId != team ||
            snapshot.supervisorRunId != run || snapshot.conversationId != group.conversationId || snapshot.taskId != originalTurn ||
            snapshot.primaryAgentId != definition.primaryAgentId || snapshot.primaryMemberId != definition.primaryMemberId ||
            !CollaborationResearchWorkflow.isResearch(definition.members) ||
            !ownsRoster(group, definition) ||
            definition.members.singleOrNull { it.memberId == definition.primaryMemberId }
                ?.context?.get(CollaborationResearchWorkflow.PERSON) != group.coordinatorId) return Action.UNAVAILABLE
        val digest = request.context[PinnedDesktopTeam.PIN] as? String
        if (digest.isNullOrBlank() || definition.members.any { member ->
                val person = group.members.singleOrNull { it.id == member.context[CollaborationResearchWorkflow.PERSON] }
                person == null || member.context["collaboration_group_id"] != group.conversationId ||
                    member.agentId != person.agentId || member.context["collaboration_model_id"] != person.modelId
            }) return Action.UNAVAILABLE

        if (control == AgentTeamUserControl.STOP ||
            snapshot.state.isTerminal && snapshot.state != AgentTeamExecutionState.INTERRUPTED) return Action.FINISHED
        // Local stop/pause do not disclose data and remain useful even if the paired endpoint went offline.
        if (intent == AgentTeamUserControl.STOP) return Action.STOP
        if (intent == AgentTeamUserControl.PAUSE) return Action.PAUSE
        if (snapshot.recoveryScopeMissing || route == null || route.digest != digest ||
            request.context["agent_reasoning_effort"] != route.effort.wireValue ||
            people.any { !PinnedDesktopTeam.memberMatches(group, it, route) }) return Action.UNAVAILABLE
        if (intent == AgentTeamUserControl.RUN) return if (!hasLiveHandle || control == AgentTeamUserControl.PAUSE ||
            snapshot.paused || snapshot.recoveryFailureCount >= AgentTeamRecoveryPolicy.MAX_FAILURES ||
            snapshot.state == AgentTeamExecutionState.INTERRUPTED || snapshot.goalDisposition in setOf("continue", "blocked"))
            Action.RESUME else Action.RUNNING
        return Action.QUEUE
    }

    private fun ownsRoster(group: CollaborationGroup, definition: AgentTeamDefinition): Boolean {
        if (group.members.size !in 2..CollaborationGroup.MAX_MEMBERS) return false
        val rows = definition.members.filter { it.context[CollaborationGoalLoop.ROSTER] == "true" }
        val roster = rows.associateBy { it.memberId }
        if (roster.size != rows.size || roster.size != group.members.size ||
            roster.keys != group.members.map { it.id }.toSet() ||
            rows.any { it.memberId != it.context[CollaborationResearchWorkflow.PERSON] }) return false

        // Work and assessment nodes are not additional people. Only published roster rows extend the launch pair.
        val (roots, recruits) = rows.partition { row -> with(CollaborationGoalRecruitment) {
            listOf(VACANCY, TEMPLATE, SIGNATURE, PUBLISHED).none(row.context::containsKey)
        } }
        if (roots.size != 2 || roots.none { it.memberId == group.coordinatorId }) return false
        val byTemplate = recruits.groupBy { it.context[CollaborationGoalRecruitment.TEMPLATE] }
        val admitted = java.util.ArrayDeque(roots)
        var count = 0
        while (admitted.isNotEmpty()) {
            val template = admitted.removeFirst()
            count++
            for (person in byTemplate[template.memberId].orEmpty()) {
                val signature = person.context[CollaborationGoalRecruitment.SIGNATURE]
                if (signature.isNullOrBlank() || person.context[CollaborationGoalRecruitment.VACANCY].isNullOrBlank() ||
                    person.context[CollaborationGoalRecruitment.PUBLISHED] != "true" ||
                    person.agentId != template.agentId || person.requiredCapabilities != template.requiredCapabilities ||
                    person.context["collaboration_model_id"] != template.context["collaboration_model_id"] ||
                    UUID.nameUUIDFromBytes("${group.conversationId}:recruit:$signature".toByteArray(Charsets.UTF_8)).toString() != person.memberId)
                    return false
                admitted.addLast(person)
            }
        }
        return count == rows.size // Reject orphan and circular template chains.
    }
}

package com.galaxyssi.chat

/** Projects only this call's admitted run. Neither a finished batch nor a member reply is acceptance. */
internal class VoiceTeamProgress(val item: VoiceProposal, val chat: String, private val turn: String) {
    val run = AgentTeamDispatchIds.supervisorRunId(PinnedDesktopTeam.teamId(chat))
    data class Change(val label: Int, val notice: String? = null, val final: Boolean = false) {
        fun controlState() = when (label) {
            R.string.voice_team_started -> "team_created"
            R.string.voice_team_working -> "team_working"
            R.string.voice_team_next -> "team_next"
            R.string.voice_team_verified -> "team_verified"
            R.string.agent_status_cancelled -> "cancelled"
            R.string.agent_status_paused -> "paused"
            R.string.agent_status_waiting_response -> "waiting"
            R.string.collaboration_goal_blocked, R.string.agent_status_blocked -> "blocked"
            else -> "unknown"
        }
    }
    private var last: Change? = null
    private var latest = 0L

    fun update(team: AgentTeamExecutionSnapshot): Change? {
        if (last?.final == true || team.conversationId != chat || team.taskId != turn ||
            team.supervisorRunId != run || team.teamId != PinnedDesktopTeam.teamId(chat) ||
            team.updatedAtMillis < latest) return null
        latest = team.updatedAtMillis
        val change = when {
            team.state == AgentTeamExecutionState.CANCELLED ->
                Change(R.string.agent_status_cancelled, "stopped", true)
            team.paused -> Change(R.string.agent_status_paused)
            team.goalDisposition == "blocked" || team.recoveryScopeMissing ->
                Change(R.string.collaboration_goal_blocked, "waiting")
            team.goalDisposition == "continue" -> Change(R.string.voice_team_next)
            team.state == AgentTeamExecutionState.SUCCEEDED && team.goalDisposition == "achieved" ->
                Change(R.string.voice_team_verified, "answered", true)
            team.state == AgentTeamExecutionState.INTERRUPTED -> Change(R.string.agent_status_waiting_response)
            team.state.isTerminal -> Change(R.string.agent_status_blocked, "stopped", true)
            team.state == AgentTeamExecutionState.QUEUED -> Change(R.string.voice_team_started)
            else -> Change(R.string.voice_team_working)
        }
        if (change == last) return null
        last = change
        return change
    }
}

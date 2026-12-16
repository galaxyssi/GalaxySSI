package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** A local choice is enough to *propose* the exact receive action without another model round trip. */
internal object VoicePickedDocument {
    private const val COMPARE = AgentDesktopRemoteNativeTools.FILE_COMPARE
    private const val RECEIVE = AgentDesktopRemoteNativeTools.FILE_RETURN
    private val fields = setOf("candidate_id", "root", "relative_path", "size_bytes")

    fun next(actions: List<AgentAction>, result: AgentActionResult, chat: String, turn: String):
        Pair<AgentAction, String>? {
        if (chat.isBlank() || !VoiceTaskRoute.owns(turn) || VoiceTaskRoute.isQuestion(turn) ||
            actions.size != 2 || !result.success || result.metadata["native_tool_id"] != COMPARE ||
            result.metadata["awaiting_response"] == "true") return null
        val comparison = actions.singleOrNull { it.kind == AgentActionKind.CALL_NATIVE_TOOL &&
            it.id == result.actionId && it.status == AgentActionStatus.COMPLETED &&
            it.parameters["tool_id"] == COMPARE } ?: return null
        val reviewer = actions.singleOrNull { it.isSupervisedProjectConnector() &&
            it.status in setOf(AgentActionStatus.PROPOSED, AgentActionStatus.PENDING_CONFIRMATION) &&
            it.dependencyIds() == listOf(comparison.id) && it.outputSourceIds() == listOf(comparison.id) } ?: return null
        if (actions.any { it.parameters[INTERNAL_TURN_ID] != turn ||
                it.parameters[INTERNAL_CONVERSATION_ID] != chat }) return null
        return runCatching {
            val input = JSONObject(comparison.parameters.getValue("input_json"))
            val output = JSONObject(comparison.evidence)
            require(input.opt("offer_pick") == true && output.opt("phone_picked") == true &&
                output.opt("return_eligible") == true && output.opt("partial") == false &&
                comparison.evidence == result.metadata["native_tool_output"])
            val file = output.getJSONObject("return_file")
            require(file.keys().asSequence().toSet() == fields)
            val step = JSONObject().put("kind", "CALL_NATIVE_TOOL").put("ref", "receive")
                .put("target", RECEIVE).put("description", "Receive the file chosen on this phone")
                .put("completes_goal", false).put("depends_on", JSONArray()).put("use_outputs_from", JSONArray())
                .put("parameters", JSONObject().put("tool_id", RECEIVE).put("arguments", file))
            val proposal = JSONObject().put("execution_location", "phone").put("execution_location_evidence", "")
                .put("summary", "Review the selected file").put("expected_result", "Verified phone storage receipt")
                .put("rollback_strategy", "").put("actions", JSONArray().put(step))
            reviewer to proposal.toString()
        }.getOrNull()
    }
}

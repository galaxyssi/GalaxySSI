package com.galaxyssi.chat

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test

/** Android JSON / evidence handoff with synthetic candidates. No document access or remote request. */
class VoiceDocumentPickDeviceTest {
    @Test fun onlyThePickedFileReachesTheReceiveProposal() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val tools = AgentDesktopRemoteNativeTools
        val ids = listOf("a", "b").map { it.repeat(32) }
        val names = listOf("报价/客户一/报价单.pdf", "报价/客户二/报价单.pdf")
        val files = names.mapIndexed { i, name -> mapOf("root" to "documents", "relative_path" to name,
            "candidate_id" to ids[i], "size_bytes" to 1024) }
        val input = mapOf("files" to files, "required_terms" to listOf("Q-121"), "offer_pick" to true)
        val rows = ids.mapIndexed { i, id -> mapOf("checked_id" to id, "status" to "matches_text",
            "units" to 3, "required_hits" to listOf(i + 1), "excluded_hits" to emptyList<Int>(),
            "candidate_id" to i.toString().repeat(32), "sha256" to i.toString().repeat(64)) }
        val response = mapOf("files" to rows, "checked" to 2, "matched" to 2, "partial" to false,
            "pick_group" to "c".repeat(32))
        val refused = requireNotNull(DesktopDocumentComparison.resolve(input, response) { -1 })
        check(DesktopDocumentComparison.returnFile(input, refused) == null)
        val picked = requireNotNull(DesktopDocumentComparison.resolve(input, response) { choices ->
            check(choices.map { it.index } == listOf(0, 1))
            1
        })
        val file = requireNotNull(DesktopDocumentComparison.returnFile(input, picked))
        check(file["relative_path"] == names[1] && file["candidate_id"] == rows[1]["candidate_id"])
        val visible = response - "pick_group" + mapOf("return_file" to file, "return_eligible" to true,
            "phone_picked" to true, "files" to listOf(rows[0] - "candidate_id", rows[1]))
        val evidence = AgentNativeJsonCodec.stringify(visible)
        val turn = "rtvoice-synthetic"
        val chat = "choice-proof"
        val scope = mapOf(INTERNAL_TURN_ID to turn, INTERNAL_CONVERSATION_ID to chat)
        val compare = AgentAction("check", AgentActionKind.CALL_NATIVE_TOOL, tools.FILE_COMPARE, AgentRisk.HIGH,
            AgentActionStatus.COMPLETED, "compare", scope + mapOf("tool_id" to tools.FILE_COMPARE,
                "input_json" to AgentNativeJsonCodec.stringify(input)), evidence = evidence)
        val reviewer = AgentAction("next", AgentActionKind.CALL_CONNECTOR, "test", AgentRisk.LOW,
            AgentActionStatus.PENDING_CONFIRMATION, "review", scope + mapOf(
                "connector_task_mode" to PHONE_SUPERVISED_PROJECT_CONNECTOR_MODE,
                "depends_on" to "check", "use_outputs_from" to "check"))
        fun proposal(text: String) = VoicePickedDocument.next(listOf(compare.copy(evidence = text), reviewer),
            AgentActionResult("check", true, "match", mapOf("native_tool_id" to tools.FILE_COMPARE,
                "native_tool_output" to text)), chat, turn)
        val request = JSONObject(requireNotNull(proposal(evidence)).second)
        val step = request.getJSONArray("actions").getJSONObject(0).getJSONObject("parameters")
        check(step.getString("tool_id") == tools.FILE_RETURN)
        val args = step.getJSONObject("arguments")
        check(args.length() == 4 && args.getString("relative_path") == names[1])
        val malicious = JSONObject(evidence)
        malicious.getJSONObject("return_file").put("recipient", "different")
        check(proposal(malicious.toString()) == null)
        inst.runOnMainSync {
            val context = inst.targetContext
            val list = android.widget.ListView(context)
            val adapter = VoiceReviewChoices(context, names)
            val view = adapter.getView(1, null, list) as android.widget.TextView
            check(view.text.toString() == names[1] && view.ellipsize == null)
        }
    }
}

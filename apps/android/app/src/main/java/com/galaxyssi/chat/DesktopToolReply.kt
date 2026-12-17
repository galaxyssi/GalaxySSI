package com.galaxyssi.chat

import org.json.JSONObject

/** Link authenticates the sender. Match its nested tool receipt to this pending operation, too. */
internal class DesktopToolReply(
    private val call: String, private val tool: String, private val version: String,
    private val input: String, private val idempotency: String, private val projectProposal: String? = null
) {
    enum class Kind { PENDING, RESULT, REPLAY, FAILED, INVALID }

    fun binding() = AgentNativeJsonCodec.sha256(listOf(call, tool, version, input, idempotency.trim()))

    // Never reuse the execution payload. A lookup cannot carry an operation, arguments or a grant.
    fun lookup(task: String, chat: String) = lookup(call, task, chat, binding())

    fun matchesInput(payload: JSONObject) =
        !payload.has("request_sha256") || payload.opt("request_sha256") == input

    fun classify(payload: JSONObject): Kind {
        if (payload.opt("type") != "desktop_tool_call_result" || payload.opt("call_id") != call ||
            payload.opt("invocation_id") != call || !matchesInput(payload)) return Kind.INVALID
        val result = payload.optJSONObject("result") ?: return Kind.INVALID
        val receipt = result.optJSONObject("receipt") ?: return Kind.INVALID
        val source = result.optJSONObject("provenance") ?: return Kind.INVALID
        val status = result.optString("status")
        val replay = receipt.opt("replayed") as? Boolean ?: return Kind.INVALID
        val invocation = receipt.opt("invocation_id") as? String ?: return Kind.INVALID
        if (receipt.opt("status") != status || source.opt("location") != "desktop" ||
            source.opt("tool_version") != version || invocation.isBlank()) return Kind.INVALID
        if (status == "failed" && !replay && invocation == call && source.opt("tool_id") == "unknown" &&
            result.optJSONObject("error") != null) return Kind.FAILED // Rejected before tool admission.
        if (source.opt("tool_id") != tool) return Kind.INVALID
        // The Desktop replaces workspace_id with its paired namespace before computing input_sha256.
        if (tool !in AgentDesktopRemoteNativeTools.workspaceToolIds && receipt.opt("input_sha256") != input)
            return Kind.INVALID
        val key = if (receipt.isNull("idempotency_key")) ""
            else receipt.opt("idempotency_key") as? String ?: return Kind.INVALID
        if (key != idempotency.trim()) return Kind.INVALID
        if (replay) {
            if (receipt.opt("original_invocation_id") != invocation || (invocation != call && key.isBlank()))
                return Kind.INVALID
        } else if (invocation != call) return Kind.INVALID
        if (tool == VoiceProjectTask.TOOL && status == "failed" &&
            result.optJSONObject("error")?.optString("code").orEmpty() in VoiceProjectTask.recoveredErrors) {
            if (!replay || invocation != call || payload.opt("request_sha256") != input ||
                VoiceProjectTask.observedFailure(result) == null ||
                projectProposal != null && result.optJSONObject("output")?.opt("proposal") != projectProposal)
                return Kind.INVALID
            return Kind.FAILED
        }
        return when (status) {
            "succeeded" -> when {
                result.optJSONObject("output") == null || !result.isNull("error") -> Kind.INVALID
                replay -> Kind.REPLAY
                else -> Kind.RESULT
            }
            "cancelled", "failed" -> when {
                replay || result.optJSONObject("error") == null -> Kind.INVALID
                result.getJSONObject("error").optString("code") == "desktop_tool_in_progress" -> Kind.PENDING
                else -> Kind.FAILED
            }
            else -> Kind.INVALID
        }
    }

    companion object {
        const val LOOKUP = "desktop_tool_receipt_request"

        fun lookup(call: String, task: String, chat: String, binding: String): JSONObject = JSONObject()
            .put("type", LOOKUP).put("call_id", call).put("task_id", task).put("conversation_id", chat)
            .put("binding", binding)

        fun awaitReceipt(recover: Boolean, remaining: () -> Long, await: (Long) -> Boolean,
                         lookup: () -> Unit): Boolean {
            val budget = remaining()
            if (recover && budget >= 6_000L) {
                if (await(budget - minOf(6_000L, budget / 3))) return true
                if (remaining() >= 1_000L) lookup()
            }
            // Transport time also counts against the original invocation deadline.
            return await(remaining().coerceAtLeast(0L))
        }

        // After the waiter is gone only a fingerprint remains. Never infer a match from call_id alone.
        fun classifyBound(payload: JSONObject, call: String, tool: String, binding: String): Kind {
            val digest = payload.opt("request_sha256") as? String ?: return Kind.INVALID
            val receipt = payload.optJSONObject("result")?.optJSONObject("receipt") ?: return Kind.INVALID
            val expected = DesktopToolReply(call, tool, AgentDesktopRemoteNativeTools.VERSION, digest,
                receipt.opt("idempotency_key") as? String ?: "")
            return if (binding == expected.binding()) expected.classify(payload) else Kind.INVALID
        }
    }
}

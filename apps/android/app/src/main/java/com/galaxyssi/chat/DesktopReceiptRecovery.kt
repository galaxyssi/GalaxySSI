package com.galaxyssi.chat

import java.util.UUID
import org.json.JSONObject

/** A short-lived, encrypted locator. It cannot recreate a tool invocation or an approval. */
internal data class DesktopReceiptRecovery(
    val chat: String, val turn: String, val call: String, val binding: String,
    val created: Long, val deadline: Long, val process: String = instance,
    val attempts: Int = 0, val next: Long = created
) {
    val callKey get() = AgentNativeJsonCodec.sha256(call)
    val key get() = prefix(chat) + callKey
    private val project get() = turn.startsWith(VoiceProjectTask.PREFIX)
    val expires get() = created + if (project) 86_400_000L else 180_000L
    val live get() = process == instance

    // The waiter has gone away without a terminal receipt. Do not make a new invocation.
    fun detach(now: Long): DesktopReceiptRecovery? =
        if (live && project && !expired(now)) copy(process = "detached", next = now) else null

    fun encode(): String = JSONObject().put("chat", chat).put("turn", turn).put("call", call)
        .put("binding", binding).put("created", created).put("deadline", deadline)
        .put("process", process).put("attempts", attempts).put("next", next).toString()

    fun pending(row: JSONObject, destination: InboxDestination): String? {
        if (!VoicePriorTask.matches(row, destination) || row.optString("voice_phase") in closed) return null
        return DesktopStepReceipt.pendingTool(row, callKey, binding, created)
    }

    fun expired(now: Long) = now < created || now >= expires || (!project && attempts >= 2 && now >= next)

    fun probe(now: Long): Pair<DesktopReceiptRecovery, JSONObject>? {
        if (live || now < next || expired(now)) return null
        // An early lookup can miss a still-running handler. Let the original deadline pass first.
        val wake = when {
            project -> now + minOf(300_000L, 15_000L shl attempts.coerceIn(0, 5))
            attempts == 0 -> maxOf(deadline + 1_000L, now + 8_000L)
            else -> now + 8_000L
        }
        return copy(attempts = attempts + 1, next = minOf(expires, wake)) to
            DesktopToolReply.lookup(call, turn, chat, binding)
    }

    companion object {
        private val instance = UUID.randomUUID().toString()
        private val closed = setOf(AgentPhase.COMPLETED.name, AgentPhase.CANCELLED.name, AgentPhase.FAILED.name,
            AgentPhase.BLOCKED.name)
        const val PREFIX = "desktop-recheck:"
        fun prefix(chat: String) = PREFIX + AgentNativeJsonCodec.sha256(chat) + ":"

        fun decode(key: String, encoded: String): DesktopReceiptRecovery? = if (encoded.isBlank()) null else runCatching {
            val data = JSONObject(encoded)
            DesktopReceiptRecovery(data.getString("chat"), data.getString("turn"), data.getString("call"),
                data.getString("binding"), data.getLong("created"), data.getLong("deadline"),
                data.getString("process"), data.getInt("attempts"), data.getLong("next")).takeIf {
                it.key == key && it.chat.isNotBlank() && it.call.isNotBlank() && it.process.isNotBlank() &&
                    VoiceTaskRoute.owns(it.turn) && !VoiceTaskRoute.isQuestion(it.turn) &&
                    it.created > 0 && it.deadline >= it.created && it.attempts in 0..(if (it.project) 300 else 2) &&
                    it.next in it.created..it.expires
            }
        }.getOrNull()

        // Only an interrupted, unobserved native operation is unsafe to send back for replanning.
        fun interrupted(plan: AgentPlan, turn: String): Boolean = plan.actions.any { action ->
            action.kind == AgentActionKind.CALL_NATIVE_TOOL && action.evidence == AGENT_INTERRUPTED_EXECUTION_EVIDENCE &&
                action.parameters["tool_id"] in AgentDesktopRemoteNativeTools.toolIds &&
                VoiceTaskRoute.owns(action.parameters[INTERNAL_TURN_ID].orEmpty().ifBlank { turn })
        }
    }
}

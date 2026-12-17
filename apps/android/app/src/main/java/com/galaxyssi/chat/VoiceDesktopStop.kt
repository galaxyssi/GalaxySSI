package com.galaxyssi.chat

import android.content.Context
import org.json.JSONObject

/** Hold a stop only while the phone is registering and publishing that exact delivery. */
internal class VoiceDispatchStops {
    private val submitting = mutableMapOf<Pair<String, String>, Boolean>()

    @Synchronized fun begin(chat: String, turn: String) {
        submitting.putIfAbsent(chat to turn, false)
    }

    @Synchronized fun defer(chat: String, turn: String): Boolean =
        submitting.replace(chat to turn, true) != null

    @Synchronized fun finish(chat: String, turn: String) = submitting.remove(chat to turn) == true
}

/** A cancelled waiter cannot vouch for a remote effect. Reconcile only the exact original invocation. */
internal object VoiceDesktopStop {
    enum class State(val label: Int) {
        REQUESTED(R.string.voice_desktop_stop_requested),
        TIMEOUT(R.string.voice_desktop_timeout),
        RECEIVED(R.string.voice_desktop_stop_received),
        NOT_STARTED(R.string.voice_desktop_not_started),
        EXPIRED(R.string.voice_desktop_expired),
        INTERRUPTED(R.string.voice_desktop_interrupted),
        FINISHED(R.string.voice_desktop_late_result),
        UNCONFIRMED(R.string.voice_desktop_unknown)
    }

    private const val LIFETIME = 86_400_000L
    val submissions = VoiceDispatchStops()

    internal fun matches(delivery: AgentPendingDelivery, expected: AgentPendingDelivery) =
        VoiceTaskRoute.isDirect(expected.turnId) && expected.recoverySuccessorSourceMessageId == 0L &&
            delivery.copy(taskId = expected.taskId) == expected &&
            (delivery.taskId == expected.taskId || delivery.taskId == expected.turnId)

    // Called on a worker by both the live call and the conversation timeline.
    fun requestDirect(context: Context, chat: String, turn: String, proof: VoiceDirectObservation? = null): Boolean {
        if (chat.isBlank() || !VoiceTaskRoute.isDirect(turn)) return false
        if (proof == null && submissions.defer(chat, turn)) return true
        val source = VoiceTaskRoute.directSource(turn)
        val pending = AgentPendingDeliveryStore.find(context, source) ?: return false
        val contact = pending.contactId
        val delivery = VoiceTaskRoute.delivery(chat, turn, contact)
        if (!matches(pending, delivery) || AgentTerminalDeliveryStore.isTerminal(context, source) ||
            AgentConnectorResponseStore.hasReceivedDelivery(context, source, contact) ||
            !VoiceTaskRoute.allowsPlanner(context, chat, turn, contact)) return false
        if (proof != null) {
            // A previous-call stop must never attach to a new submission or discard its outbox.
            val row = AgentTurnReceipt.fileRow(context, chat, turn)
            if (row.opt("voice_recall") != true || VoiceDirectObservation.read(row) != proof ||
                proof.terminal || proof.state == VoicePriorTask.State.STOP) return false
        } else {
            // Remove unsent copies of the instruction, never the binding for the outcome.
            GalaxySSILinkDeliveryStore.discardClientSourceMessages(context, listOf(source))
        }
        return GalaxySSIMqttClient.publishAgentTaskCancel(delivery.taskId, contact, source, chat, turn,
            AppStore.outgoingTopicForContact(context, contact), expectedGeneration = proof?.version?.generation)
    }

    fun direct(turn: String, status: String, disposition: String): State? {
        if (status != "cancelled" || !VoiceTaskRoute.isDirect(turn)) return null
        return when (disposition) {
            "withdrawn_before_dispatch" -> State.NOT_STARTED
            "stop_requested" -> State.INTERRUPTED
            else -> null
        }
    }

    fun recordDirect(context: Context, response: AgentConnectorResponse) {
        val turn = response.turnId
        val state = direct(turn, response.taskStatus, response.taskDisposition) ?: return
        val chat = response.conversationId
        AgentTurnReceipt.voiceObservation(context, response) ?: return
        VoiceDesktopProgress.notify(chat, turn, state.label)
    }

    private fun binding(desktop: String, route: String, chat: String, task: String, call: String) =
        AgentNativeJsonCodec.sha256(listOf(desktop, route, chat, task, call))

    fun beforeDispatch(context: Context, chat: String, turn: String) {
        if (!VoiceTaskRoute.owns(turn)) return
        val app = context.applicationContext
        // This branch runs before the execution worker sends anything. Do not invent a remote sequence.
        AgentTurnReceipt.voiceNotDispatched(app, chat, turn)
        AgentTurnReceipt.desktopStop(app, chat, turn) { _, _ ->
            val store = AgentTranscriptStore(app)
            if (store.firstEntryForTurn(chat, turn) == null) return@desktopStop
            store.append(AgentTranscriptRole.PROCESS, app.getString(R.string.voice_desktop_not_started),
                "voice-stop:$turn", conversationId = chat, turnId = turn, taskId = turn)
            VoiceDesktopProgress.notify(chat, turn, State.NOT_STARTED.label)
        }
    }

    fun requested(context: Context, desktop: String, route: String, chat: String, turn: String,
                  task: String, call: String, tool: String, timeout: Boolean, expected: DesktopToolReply) {
        if (!VoiceTaskRoute.owns(turn)) return
        val app = context.applicationContext
        val state = if (timeout) State.TIMEOUT else State.REQUESTED
        AgentTurnReceipt.desktopStep(app, chat, turn, call, tool,
            if (timeout) DesktopStepReceipt.Event.TIMEOUT else DesktopStepReceipt.Event.STOP_REQUESTED, expected)
        AgentTurnReceipt.desktopStop(app, chat, call) { db, key ->
            if (db.contains(key)) return@desktopStop
            val row = JSONObject().put("binding", binding(desktop, route, chat, task, call))
                .put("request", expected.binding())
                .put("tool", tool).put("turn", turn).put("expires", System.currentTimeMillis() + LIFETIME)
            update(app, db, key, row, chat, task, state)
        }
    }

    internal fun detached(app: Context, db: AgentEncryptedDatabase, key: String, desktop: String, route: String,
                          ticket: DesktopReceiptRecovery) {
        val row = JSONObject().put("binding", binding(desktop, route, ticket.chat, ticket.turn, ticket.call))
            .put("request", ticket.binding).put("tool", VoiceProjectTask.TOOL).put("turn", ticket.turn)
            .put("expires", ticket.expires)
        update(app, db, key, row, ticket.chat, ticket.turn, State.REQUESTED)
        check(db.contains(key))
    }

    /** Do not retain a late tool response, its arguments, mail or file contents in the journal. */
    fun observe(context: Context, desktop: String, route: String, payload: JSONObject) {
        val chat = payload.optString("conversation_id")
        val call = payload.optString("call_id")
        val task = payload.optString("task_id")
        if (task.isBlank() || call.isBlank() || chat.isBlank() || payload.optString("invocation_id") != call ||
            payload.optString("desktop_id") != desktop || payload.optString("client_route_id", route) != route) return
        val app = context.applicationContext
        val expected = binding(desktop, route, chat, task, call)
        val ack = payload.optString("type") == "desktop_tool_cancel_ack"
        if (ack && payload.opt("stage") != "cancel_received") return
        val result = payload.optJSONObject("result")
        val tool = result?.optJSONObject("provenance")?.optString("tool_id")
        val state = if (ack) State.RECEIVED else outcome(call, result) ?: return
        AgentTurnReceipt.desktopStop(app, chat, call) { db, key ->
            val row = JSONObject(db.readString(key, "{}"))
            if (row.optString("binding") != expected || (!ack && row.optString("tool") != tool)) return@desktopStop
            if (!ack && DesktopToolReply.classifyBound(payload, call, row.optString("tool"),
                    row.optString("request")) !in setOf(DesktopToolReply.Kind.RESULT, DesktopToolReply.Kind.FAILED))
                return@desktopStop
            if (row.optLong("expires") <= System.currentTimeMillis()) {
                db.remove(key)
                return@desktopStop
            }
            val previous = State.valueOf(row.getString("state"))
            if (!accepts(previous, state)) return@desktopStop
            val link = GalaxySSILinkProtocol.serverLink(app, desktop, route)
            if (link?.paired != true || !link.fullDesktopExecutor || link.routes.clientRouteId != route) return@desktopStop
            update(app, db, key, row, chat, task, state)
            if (ack) AgentTurnReceipt.desktopStep(app, chat, row.getString("turn"), call,
                row.getString("tool"), DesktopStepReceipt.Event.STOP_RECEIVED)
        }
    }

    fun accepts(previous: State, next: State): Boolean = when (previous) {
        State.REQUESTED, State.TIMEOUT -> next != State.REQUESTED && next != State.TIMEOUT
        State.RECEIVED -> next != State.REQUESTED && next != State.TIMEOUT && next != State.RECEIVED
        State.UNCONFIRMED -> next == State.NOT_STARTED || next == State.EXPIRED ||
            next == State.INTERRUPTED || next == State.FINISHED
        else -> false
    }

    fun outcome(call: String, result: JSONObject?): State? {
        val receipt = result?.optJSONObject("receipt") ?: return null
        val status = result.optString("status")
        if (receipt.optString("invocation_id") != call || receipt.optString("status") != status ||
            receipt.optBoolean("replayed")) return null
        val started = result.optJSONObject("metadata")?.opt("execution_started")
        val code = result.optJSONObject("error")?.optString("code")
        return when {
            status == "cancelled" && code == "cancelled" && started == false -> State.NOT_STARTED
            status == "failed" && code == "project_checkpoint_unavailable" && started == false -> State.NOT_STARTED
            status == "failed" && code == "dispatch_expired" && started == false -> State.EXPIRED
            status == "cancelled" && code == "cancelled" && started == true -> State.INTERRUPTED
            status == "succeeded" -> State.FINISHED
            status == "failed" || status == "cancelled" -> State.UNCONFIRMED
            else -> null
        }
    }

    private fun update(app: Context, db: AgentEncryptedDatabase, key: String, row: JSONObject,
                       chat: String, task: String, state: State) {
        val turn = row.getString("turn")
        val store = AgentTranscriptStore(app)
        if (store.conversation(chat) == null || store.firstEntryForTurn(chat, turn) == null) return
        db.writeString(key, row.put("state", state.name).toString())
        store.upsert(AgentTranscriptRole.PROCESS, app.getString(state.label),
            "desktop-stop:" + key.substringAfterLast(':'), conversationId = chat, turnId = turn, taskId = task)
        VoiceDesktopProgress.notify(chat, turn, state.label)
    }
}

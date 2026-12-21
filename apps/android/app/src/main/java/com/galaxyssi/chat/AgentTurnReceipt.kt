package com.galaxyssi.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** Only observations about this turn. Never store message text, endpoint names or tool arguments. */
internal object AgentTurnReceipt {
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "turn-receipts").apply { isDaemon = true } }
    private val scanQueued = AtomicBoolean()
    private var nextScan: ScheduledFuture<*>? = null
    private val sequence = AtomicLong()
    private data class Key(val chat: String, val turn: String)
    private data class Live(val start: Long, val voice: Boolean, var painted: Boolean = false,
                            var lastVoicePhase: AgentPhase? = null)
    private val live = LinkedHashMap<Key, Live>()
    private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9_./:+@-]{0,119}")
    private fun id(value: Any?) = (value as? String)?.takeIf(identifier::matches).orEmpty()
    private fun prefix(chat: String) = AgentNativeJsonCodec.sha256(chat) + ":"
    private fun database(c: Context) = AgentEncryptedDatabase(c, "agent_turn_receipts_v1")
    private fun later(block: () -> Unit) = io.execute { runCatching(block) }

    private fun change(context: Context, chat: String, turn: String, create: Boolean = false,
        block: (JSONObject) -> Unit) {
        if (chat.isBlank() || turn.isBlank()) return
        val c = context.applicationContext
        later {
            val db = database(c)
            val prefix = prefix(chat)
            val key = prefix + AgentNativeJsonCodec.sha256(turn)
            val before = db.readString(key, "")
            if (before.isEmpty() && (!create || db.contains(prefix + "deleted"))) return@later
            val value = if (before.isEmpty()) JSONObject() else JSONObject(before)
            block(value)
            val after = value.toString()
            if (after != before) db.writeString(key, after)
        }
    }

    fun begin(c: Context, chat: String, turn: String, choice: AgentModelSelection, voice: Boolean = false,
              voiceRoute: VoiceTaskRoute? = null, allowVoiceRecall: Boolean = false, projectProposal: String? = null,
              agentInput: String = "") {
        val key = Key(chat, turn)
        val wall = System.currentTimeMillis()
        synchronized(live) {
            if (key in live) return
            if (live.size >= 256) live.remove(live.keys.first())
            live[key] = Live(SystemClock.elapsedRealtime(), voice)
        }
        change(c, chat, turn, create = true) { row ->
            if (agentInput.isNotBlank() && !row.has("sent") && voiceRoute == null)
                row.put("agent_input_digest", AgentNativeJsonCodec.sha256(agentInput))
            if (voiceRoute != null && !row.has("sent")) {
                row.put("voice_route", voiceRoute.toJson())
                if (turn.startsWith(VoiceProjectTask.PREFIX) && projectProposal != null)
                    row.put("project_proposal_digest", AgentNativeJsonCodec.sha256(projectProposal))
                if (voiceRoute.target == "desktop" && !voiceRoute.answerOnly) {
                    row.put("voice_recall", voice && allowVoiceRecall)
                    VoiceDesktopRevision.begin(row)
                }
                if (voiceRoute.target == "phone" && !voiceRoute.answerOnly && voice && allowVoiceRecall)
                    row.put("voice_timer_alert_v1", true)
            }
            if (!row.has("sent")) row.put("sent", wall).put("voice_input", voice).put("mode", choice.mode.name)
                .put("request", id(choice.modelId)).put("effort", choice.reasoningEffort.wireValue)
        }
    }

    internal fun voiceNotDispatched(context: Context, chat: String, turn: String) {
        if (!VoiceTaskRoute.isDirect(turn)) return
        change(context, chat, turn) { row ->
            if (row.opt("voice_recall") == true && !VoiceDesktopRevision.retired(row) &&
                !row.has("voice_withdrawal") && VoiceDirectObservation.read(row) == null)
                row.put("voice_withdrawal", "withdrawn_before_dispatch")
        }
    }

    internal fun voiceObservation(context: Context, response: AgentConnectorResponse,
                                  disposition: String = response.taskDisposition): VoiceDirectObservation? {
        val observation = VoiceDirectObservation.from(response, disposition) ?: return null
        val expected = VoiceTaskRoute.delivery(response.conversationId, response.turnId, response.contactId)
        if (response.taskId != expected.taskId || response.sourceMessageId != expected.sourceMessageId) return null
        change(context, response.conversationId, response.turnId) { row ->
            if (row.opt("voice_recall") == true && !VoiceDesktopRevision.retired(row) &&
                row.optJSONObject("voice_route")?.optString("contact") == response.contactId)
                observation.record(row)
        }
        return observation
    }

    internal fun voicePhase(context: Context, chat: String, turn: String, phase: AgentPhase) {
        if (!VoiceTaskRoute.owns(turn) || VoiceTaskRoute.isQuestion(turn)) return
        if (phase == AgentPhase.COMPLETED || phase == AgentPhase.CANCELLED ||
            phase == AgentPhase.FAILED || phase == AgentPhase.BLOCKED) VoiceWindowFrames.shared.forget(turn)
        synchronized(live) {
            val current = live[Key(chat, turn)]
            if (current?.lastVoicePhase == phase) return
            current?.lastVoicePhase = phase
            change(context, chat, turn) { row ->
                if (row.opt("voice_recall") == true && !VoiceDesktopRevision.retired(row))
                    row.put("voice_phase", phase.name)
            }
        }
    }

    /** A restored speech task must not silently fall back to direct text-mode sending. Off the UI thread. */
    fun voiceInput(c: Context, chat: String, turn: String): Boolean? {
        synchronized(live) { live[Key(chat, turn)]?.let { return it.voice } }
        return runCatching {
            val row = JSONObject(database(c).readString(prefix(chat) + AgentNativeJsonCodec.sha256(turn), "{}"))
            row.optBoolean("voice_input").takeIf { row.has("voice_input") }
        }.getOrNull()
    }

    fun observeBody(chat: String, turn: String): Boolean =
        synchronized(live) { live[Key(chat, turn)]?.painted == false }

    // begin() precedes the asynchronous first transcript append, including in other windows.
    fun hasSubmittedTurn(chat: String) = synchronized(live) { live.keys.any { it.chat == chat } }

    fun isReplyText(entry: AgentTranscriptEntry) = entry.role == AgentTranscriptRole.ASSISTANT &&
        entry.text.isNotBlank() && !AgentReplyWaitingIndicatorPolicy.isIndicator(entry) &&
        !entry.isDesktopStorageReceipt &&
        !entry.id.startsWith("agent-stream-preview-") && !entry.dedupeKey.startsWith("delivery-failed:")

    fun painted(c: Context, chat: String, turn: String) {
        val elapsed = synchronized(live) {
            val state = live[Key(chat, turn)] ?: return
            if (state.painted) return
            state.painted = true
            SystemClock.elapsedRealtime() - state.start
        }
        val wall = System.currentTimeMillis()
        change(c, chat, turn) { if (!it.has("body")) it.put("body", wall).put("body_ms", elapsed) }
    }

    fun outbound(c: Context, chat: String, turn: String, task: String, model: String, effort: AgentModelReasoningEffort) =
        change(c, chat, turn) {
            val key = AgentNativeJsonCodec.sha256(task)
            if (key != it.optString("task")) {
                for (k in listOf("attempt", "generation", "provider", "submitted", "submitted_effort", "result")) it.remove(k)
                it.put("task", key)
            }
            it.put("wire", id(model)).put("wire_effort", effort.wireValue)
        }

    data class Desktop(val received: Long, val generation: Long, val attempt: Int, val provider: String,
        val model: String, val effort: String, val terminal: Boolean)

    fun desktopEvidence(payload: JSONObject): Desktop {
        val trace = payload.optJSONArray("delivery_trace")
        val received = (0 until minOf(trace?.length() ?: 0, 128)).mapNotNull { index ->
            trace?.optJSONObject(index)?.takeIf { it.optString("stage") == "desktop_mqtt_received" }
                ?.optLong("at")?.takeIf { it > 0 }
        }.minOrNull() ?: 0L
        val task = payload.optString("task_id")
        val generation = payload.optLong("execution_generation", 1)
        val receipt = payload.optJSONObject("turn_receipt")?.takeIf { it.optLong("generation") == generation }
        val candidates = buildList {
            payload.optJSONObject("progress_event")?.let(::add)
            val events = payload.optJSONArray("events")
            for (i in 0 until minOf(events?.length() ?: 0, 256)) events?.optJSONObject(i)?.let(::add)
        }
        val meta = candidates.mapNotNull { event ->
            val m = event.optJSONObject("metadata") ?: return@mapNotNull null
            val a = m.optInt("attempt")
            m.takeIf { a > 0 && event.optString("kind") in setOf("agent", "model") &&
                event.optString("event_id") == "provider:$task:${a - 1}" &&
                m.optLong("execution_generation", 1) == generation && id(m.opt("provider")).isNotBlank() }
        }.maxByOrNull { it.optInt("attempt") }
        val at = received.takeIf { it > 0 } ?: receipt?.optLong("desktop_received_at")?.coerceAtLeast(0) ?: 0L
        val replay = receipt?.optJSONObject("submission")
        if (replay != null && replay.optInt("attempt") > 0 && replay.optInt("attempt") >= (meta?.optInt("attempt") ?: 0) &&
            id(replay.opt("provider")).isNotEmpty())
            return Desktop(at, generation, replay.getInt("attempt"), id(replay.opt("provider")),
                id(replay.opt("model")), id(replay.opt("effort")), payload.optString("type") == "text")
        return Desktop(at, generation, meta?.optInt("attempt") ?: 0, id(meta?.opt("provider")),
            id(meta?.opt("model")), id(meta?.opt("reasoning_effort")), payload.optString("type") == "text")
    }

    fun authenticated(c: Context, payload: JSONObject) {
        val d = desktopEvidence(payload)
        if (d.received == 0L && d.attempt == 0 && !d.terminal && d.generation <= 1) return
        val task = AgentNativeJsonCodec.sha256(payload.optString("task_id"))
        val at = System.currentTimeMillis()
        change(c, payload.optString("conversation_id"), payload.optString("turn_id")) { row ->
            if (row.has("task") && row.optString("task") != task) return@change
            if (d.received > 0 && !row.has("desktop_received")) row.put("desktop_received", d.received)
            if (row.optLong("generation") < d.generation) {
                row.put("task", task).put("generation", d.generation)
                for (k in listOf("attempt", "provider", "submitted", "submitted_effort", "result")) row.remove(k)
            }
            if (row.optLong("generation") != d.generation) return@change
            if (d.attempt > 0 && d.attempt >= row.optInt("attempt")) {
                row.put("attempt", d.attempt).put("provider", d.provider)
                    .put("submitted", d.model).put("submitted_effort", d.effort)
            }
            if (d.terminal && !row.has("result")) row.put("result", at)
        }
    }

    fun cloudStarted(c: Context, r: AgentModelRequest, model: String): Long {
        val attempt = sequence.incrementAndGet()
        change(c, r.conversationId, r.turnId) {
            it.put("cloud_attempt", attempt).put("cloud_request", id(model)).remove("cloud_actual")
            it.remove("cloud_effort")
        }
        return attempt
    }

    fun cloudResponse(c: Context, r: AgentModelRequest, attempt: Long, actual: Any?, effort: Any?) =
        change(c, r.conversationId, r.turnId) {
            if (attempt == it.optLong("cloud_attempt")) it.put("cloud_actual", id(actual)).put("cloud_effort", id(effort))
        }

    fun localModel(c: Context, r: AgentModelRequest, profile: Any?) =
        change(c, r.conversationId, r.turnId) { it.put("local_profile", id(profile)) }

    fun toolFinished(c: Context, ctx: AgentNativeToolInvocationContext, tool: String, result: AgentNativeToolResult) {
        if (!result.isSuccess || result.receipt.status != result.status || result.receipt.replayed ||
            result.provenance.toolId != tool || result.receipt.invocationId != ctx.invocationId) return
        val key = when (result.provenance.location) {
            AgentNativeToolLocation.PHONE, AgentNativeToolLocation.ANDROID_SYSTEM,
            AgentNativeToolLocation.ACCESSIBILITY_SERVICE -> "phone_executed"
            AgentNativeToolLocation.DESKTOP -> "desktop_executed"
            else -> return
        }
        change(c, ctx.conversationId, ctx.turnId) { it.put(key, true) }
    }

    // Commit permission before publishing. A concurrent edit either wins the turn or is refused.
    private fun updateDispatch(app: Context, chat: String, turn: String, recovery: DesktopReceiptRecovery? = null,
                               tool: String = "", edit: (JSONObject) -> Boolean): Boolean {
        if (chat.isBlank() || !VoiceTaskRoute.owns(turn)) return false
        val db = database(app)
        val key = prefix(chat) + AgentNativeJsonCodec.sha256(turn)
        val before = db.readString(key, "")
        if (before.isEmpty()) return false
        val row = JSONObject(before)
        if (!edit(row)) return false
        if (recovery != null && row.opt("voice_recall") == true && row.opt("voice_input") == true &&
            row.optJSONObject("voice_route")?.has("peer_digest") == true) {
            require(recovery.turn == turn && recovery.chat == chat)
            DesktopStepReceipt.add(row, recovery.callKey, tool, DesktopStepReceipt.Event.DISPATCH,
                recovery.created, recovery.binding)
            if (DesktopStepReceipt.pendingTool(row, recovery.callKey, recovery.binding, recovery.created) != tool)
                return false
            // If Android exits immediately after dispatch, the query and its binding survive together.
            db.mutateStrings(mapOf(key to row.toString(), recovery.key to recovery.encode()))
            return true
        }
        val after = row.toString()
        if (after != before) db.writeString(key, after)
        return true
    }

    internal fun allowDesktopDispatch(context: Context, chat: String, turn: String, desktop: String,
                                     route: String, tool: String, stage: String? = null,
                                     recovery: DesktopReceiptRecovery? = null): Boolean {
        if (!VoiceTaskRoute.owns(turn)) return true
        check(Looper.myLooper() != Looper.getMainLooper())
        val app = context.applicationContext
        return io.submit<Boolean> {
            updateDispatch(app, chat, turn, recovery, tool) { VoiceDesktopRevision.dispatch(it, desktop, route, tool, stage) }
        }.get(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    internal fun releaseDesktopRecovery(context: Context, ticket: DesktopReceiptRecovery, detached: Boolean = false) {
        val app = context.applicationContext
        later {
            val db = database(app)
            val next = if (detached) ticket.detach(System.currentTimeMillis()) else null
            if (next == null) db.remove(ticket.key)
            else if (DesktopReceiptRecovery.decode(ticket.key, db.readString(ticket.key, "")) == ticket) {
                // Never resurrect a ticket settled, cancelled or deleted while the waiter was unwinding.
                db.mutateStrings(mapOf(ticket.key to next.encode()))
                recoverDesktop(app)
            }
        }
    }

    internal fun stopDetachedProject(context: Context, chat: String, turn: String) {
        if (!turn.startsWith(VoiceProjectTask.PREFIX)) return
        val app = context.applicationContext
        later {
            val db = database(app)
            val prefix = prefix(chat)
            val key = prefix + AgentNativeJsonCodec.sha256(turn)
            if (db.contains(prefix + "deleted")) return@later
            val ticket = db.keysAfter(DesktopReceiptRecovery.prefix(chat), "", 64)
                .mapNotNull { DesktopReceiptRecovery.decode(it, db.readString(it, "")) }
                .singleOrNull { it.chat == chat && it.turn == turn && !it.live } ?: return@later
            val now = System.currentTimeMillis()
            val stopKey = prefix + "stop:" + ticket.callKey
            if (ticket.expired(now) || db.contains(stopKey) || DesktopReceiptReconciler.owner(app, chat, turn) == null)
                return@later
            val row = JSONObject(db.readString(key, "{}"))
            val route = row.getJSONObject("voice_route")
            val desktop = route.getString("desktop")
            val channel = route.getString("route")
            val peer = GalaxySSILinkProtocol.serverLink(app, desktop, channel) ?: return@later
            if (!peer.paired || !peer.fullDesktopExecutor || peer.desktopId != desktop ||
                peer.routes.clientRouteId != channel || peer.desktopFingerprint.isBlank() ||
                ticket.pending(row, InboxDestination(desktop, channel, peer.desktopFingerprint)) != VoiceProjectTask.TOOL)
                return@later
            // Serialize with lateDesktopStep. A stop supersedes readback but does not prove an interruption.
            VoiceDesktopStop.detached(app, db, stopKey, desktop, channel, ticket)
            DesktopStepReceipt.add(row, ticket.callKey, VoiceProjectTask.TOOL, DesktopStepReceipt.Event.STOP_REQUESTED, now)
            db.mutateStrings(mapOf(key to row.toString()), listOf(ticket.key))
            if (!GalaxySSIMqttClient.publishDesktopToolCancel(desktop, ticket.call, turn, chat, channel))
                VoiceDesktopProgress.notify(chat, turn, R.string.voice_desktop_unknown)
        }
    }

    internal fun recoverDesktop(context: Context) {
        if (!scanQueued.compareAndSet(false, true)) return
        val app = context.applicationContext
        later {
            scanQueued.set(false)
            val wake = DesktopReceiptReconciler.scan(app, database(app))
            nextScan?.cancel(false)
            nextScan = if (wake == null) null else io.schedule({ recoverDesktop(app) },
                (wake - System.currentTimeMillis()).coerceAtLeast(250L), TimeUnit.MILLISECONDS)
        }
    }

    internal fun retireDesktopPlan(context: Context, chat: String, turn: String, destination: InboxDestination,
                                   result: (Boolean) -> Unit) {
        val app = context.applicationContext
        io.execute {
            val retired = runCatching {
                updateDispatch(app, chat, turn) {
                    VoiceTaskRoute.samePeer(it.getJSONObject("voice_route"), destination.fingerprint) &&
                        VoiceDesktopRevision.retire(it, destination.desktop, destination.route)
                }
            }.getOrDefault(false)
            Handler(Looper.getMainLooper()).post { result(retired) }
        }
    }

    internal fun desktopDocuments(context: Context, chat: String, turn: String, call: String, tool: String,
                                  expected: DesktopToolReply, docs: DesktopStepReceipt.Documents) {
        if (!VoiceTaskRoute.owns(turn) || call.isBlank()) return
        change(context, chat, turn) { row ->
            DesktopStepReceipt.attach(row, AgentNativeJsonCodec.sha256(call), tool, expected.binding(), docs)
        }
    }

    internal fun desktopStep(context: Context, chat: String, turn: String, call: String, tool: String,
                             event: DesktopStepReceipt.Event, expected: DesktopToolReply? = null, replyMs: Long? = null,
                             timing: DesktopStepTiming? = null) {
        if (!VoiceTaskRoute.owns(turn) || call.isBlank()) return
        val at = System.currentTimeMillis()
        change(context, chat, turn) { row ->
            if (row.has("voice_route"))
                DesktopStepReceipt.add(row, AgentNativeJsonCodec.sha256(call), tool, event, at,
                    expected?.binding().orEmpty(), replyMs, timing)
        }
    }

    fun lateDesktopStep(context: Context, desktop: String, route: String, payload: JSONObject) {
        val turn = payload.optString("task_id")
        val chat = payload.optString("conversation_id")
        val call = payload.optString("call_id")
        if (!VoiceTaskRoute.owns(turn) || chat.isBlank() || call.isBlank()) return
        val app = context.applicationContext
        val at = System.currentTimeMillis()
        later {
            val db = database(app)
            val key = prefix(chat) + AgentNativeJsonCodec.sha256(turn)
            val before = db.readString(key, "")
            if (before.isEmpty()) return@later
            val row = JSONObject(before)
            val binding = row.optJSONObject("voice_route") ?: return@later
            val link = GalaxySSILinkProtocol.serverLink(app, desktop, route) ?: return@later
            if (!link.paired || !link.fullDesktopExecutor || link.routes.clientRouteId != route ||
                !VoiceTaskRoute.samePeer(binding, link.desktopFingerprint)) return@later
            val callKey = AgentNativeJsonCodec.sha256(call)
            val ticketKey = DesktopReceiptRecovery.prefix(chat) + callKey
            val destination = InboxDestination(desktop, route, link.desktopFingerprint)
            // The real result may reach a new process before its startup scan runs.
            val cold = DesktopReceiptRecovery.decode(ticketKey, db.readString(ticketKey, ""))?.let {
                !it.live && it.turn == turn && it.pending(row, destination) != null
            } == true
            val recovering = cold || DesktopStepReceipt.recovering(row, callKey)
            val project = turn.startsWith(VoiceProjectTask.PREFIX) &&
                !DesktopStepReceipt.settled(row, callKey) && VoicePriorTask.matches(row, destination) &&
                !db.contains(prefix(chat) + "deleted") && !db.contains(prefix(chat) + "stop:" + callKey)
            DesktopStepReceipt.reconcile(row, desktop, route, payload, at)
            val label = DesktopStepReceipt.recoveryLabel(row, callKey)
            val observedFailure = label == R.string.voice_desktop_failed &&
                payload.optJSONObject("result")?.let(VoiceProjectTask::observedFailure) != null
            if (project && (observedFailure || label in setOf(R.string.voice_desktop_returned, R.string.voice_desktop_replayed))) {
                val result = payload.optJSONObject("result") ?: return@later
                if (VoiceProjectTask.recordLate(app, chat, turn, row, result)) {
                    row.put("voice_phase", if (observedFailure) AgentPhase.FAILED.name else AgentPhase.COMPLETED.name)
                    db.mutateStrings(mapOf(key to row.toString()), listOf(ticketKey))
                    VoiceDesktopProgress.notify(chat, turn, if (observedFailure) R.string.voice_desktop_failed
                        else R.string.voice_desktop_late_result)
                }
                // An unverified or unsaved answer must not consume this locator.
                return@later
            }
            val after = row.toString()
            if (after == before) return@later
            val settled = recovering && DesktopStepReceipt.settled(row, callKey)
            db.mutateStrings(mapOf(key to after), if (settled) listOf(ticketKey) else emptyList())
            if (settled && VoicePriorTask.matches(row, destination))
                DesktopReceiptReconciler.report(app, chat, turn, row, callKey)
        }
    }

    fun read(context: Context, chat: String, turn: String, result: (JSONObject) -> Unit) {
        val c = context.applicationContext
        io.execute {
            val value = runCatching { JSONObject(database(c).readString(prefix(chat) +
                AgentNativeJsonCodec.sha256(turn), "{}")) }.getOrElse { JSONObject() }
            Handler(Looper.getMainLooper()).post { result(value) }
        }
    }

    internal fun fileChange(c: Context, key: AgentFileKey, edit: (JSONObject) -> Unit) =
        change(c, key.chat, key.turn) { row ->
            val before = row.toString()
            edit(row)
            if (before != row.toString()) AgentFileReceipt.notifyRow(key.chat, key.turn)
        }

    fun bindFileRead(c: Context, source: AgentFileKey, child: String) {
        change(c, source.chat, child) { it.put("file_source_turn", source.turn).put("file_source_digest", source.digest) }
        fileChange(c, source) { AgentFileReceipt.startRead(it, source, child) }
    }

    /** Ordered after pending observations; only used from transport and tool workers. */
    internal fun fileInfo(c: Context, key: AgentFileKey): JSONObject? {
        check(Looper.myLooper() != Looper.getMainLooper())
        return AgentFileReceipt.item(fileRow(c, key.chat, key.turn), key)
    }

    internal fun fileRow(c: Context, chat: String, turn: String): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper())
        return io.submit<JSONObject> { JSONObject(database(c).readString(prefix(chat) +
            AgentNativeJsonCodec.sha256(turn), "{}")) }.get(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    // Use the same serial writer and deletion boundary as the originating conversation.
    internal fun desktopStop(context: Context, chat: String, call: String,
                             edit: (AgentEncryptedDatabase, String) -> Unit) {
        if (chat.isBlank() || call.isBlank()) return
        val app = context.applicationContext
        later {
            val db = database(app)
            val prefix = prefix(chat)
            if (!db.contains(prefix + "deleted")) edit(db, prefix + "stop:" + AgentNativeJsonCodec.sha256(call))
        }
    }

    fun delete(context: Context, chat: String) {
        VoiceWindowFrames.shared.clear(chat)
        synchronized(live) { live.keys.removeAll { it.chat == chat } }
        val c = context.applicationContext
        later { val db = database(c); val prefix = prefix(chat)
            db.mutateStrings(mapOf(prefix + "deleted" to "true"),
                db.keys(prefix) + db.keys(DesktopReceiptRecovery.prefix(chat))) }
    }

    fun clear(context: Context) {
        VoiceWindowFrames.shared.clear()
        synchronized(live) { live.clear() }
        val c = context.applicationContext
        later { database(c).clear() }
    }
}

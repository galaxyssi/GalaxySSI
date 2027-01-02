package com.galaxyssi.chat

import android.content.Context
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.json.JSONArray

/** Transient paired signalling, including receipts for text displayed in this call. */
internal class CodexVoiceLink(
    val desktop: String,
    val route: String,
    val contact: String,
    val label: String,
    val fingerprint: String,
    private val language: String,
    private val onEvent: (JSONObject) -> Unit,
    private val projectChat: String? = null,
    private val composer: String? = null,
    private val privateChat: Boolean = false
) {
    private val id = UUID.randomUUID().toString().replace("-", "")
    private var offered = false
    @Volatile private var progressReceipts = false
    @Volatile var directCodex = false
        private set
    @Volatile var replyContext = false
        private set
    @Volatile private var progressResume = false
    @Volatile private var meetingReceipts = false
    private var meetingPulse: PhoneMeetingHeartbeat? = null
    @Volatile private var skydiveSession = false
    private var skydivePulse: java.util.concurrent.ScheduledFuture<*>? = null
    private val replies = VoiceCallerReplies(
        schedule = { delay, action -> sender.schedule(Runnable { action() }, delay, TimeUnit.MILLISECONDS) },
        clock = android.os.SystemClock::elapsedRealtime
    ) { token, request -> send("task_answer", response = token to request) }
    private val receipts = VoiceProgressReceipts(
        schedule = { delay, action -> sender.schedule(Runnable { action() }, delay, TimeUnit.MILLISECONDS) },
        clock = android.os.SystemClock::elapsedRealtime
    ) { notice, receipt ->
        send("task_progress", task = notice.token to notice.status, localReadout = notice.local,
            mailIssue = notice.mail, progressId = receipt, directTurn = notice.directTurn)
    }

    fun offer(sdp: String, meeting: Boolean = false, phone: Boolean = false, skydive: Boolean = false,
              global: Boolean = false, video: Boolean = false, history: () -> JSONArray? = { null }): Boolean {
        if (offered || !sdp.startsWith("v=0") || sdp.length > 32000 || !active.compareAndSet(null, this)) return false
        offered = true
        skydiveSession = skydive
        send("start", sdp, meeting, history = history, phone = phone, skydive = skydive, global = global, video = video)
        return true
    }

    fun heartbeat() = send("alive")

    fun startSkydiveHeartbeat() {
        if (meetingReceipts) return startMeetingHeartbeat()
        sender.execute {
            if (active.get() !== this || skydivePulse != null) return@execute
            skydivePulse = sender.scheduleWithFixedDelay({
                if (active.get() === this) heartbeat()
            }, 15L, 15L, TimeUnit.SECONDS)
        }
    }

    fun privateMessage(chat: String, message: VoiceMessageContext.Message) {
        if (composer == null && VoiceTaskRoute.isMessage(message.reference)) {
            send("private_message", privateMessage = JSONObject().put("conversation", chat)
                .put("turn", message.reference).put("question", message.question).put("reply", message.reply)
                .apply { if (message.attachmentOnly) put("attachment_only", true) })
        }
    }

    fun composerProgress(token: String, status: String, reply: String? = null) {
        if (composer != null) send("composer_progress", task = token to status, composerReply = reply)
    }

    fun startMeetingHeartbeat() {
        sender.execute {
            if (active.get() !== this || meetingPulse != null) return@execute
            meetingPulse = PhoneMeetingHeartbeat(meetingReceipts,
                { ms, tick -> sender.schedule(Runnable { tick() }, ms, TimeUnit.MILLISECONDS) },
                ::publishMeetingPulse).also { it.start() }
        }
    }

    private fun publishMeetingPulse(seq: Long, alternate: Boolean): Boolean {
        if (active.get() !== this) return false
        return runCatching {
            val context = GalaxySSIMqttClient.applicationContext() ?: return false
            val paired = peer(context) ?: return false
            if (alternate) GalaxySSIMqttClient.recoverMeetingControl(context, paired)
            val data = JSONObject().put("type", "codex_voice").put("session_id", id)
                .put("client_route_id", route).put("op", "alive").put("pulse_v1", seq)
            if (alternate) data.put("alternate_v1", true)
            if (active.get() !== this) return false
            val sent = GalaxySSIMqttClient.publishDesktopControlPayload(desktop, data, durable = false,
                clientRouteId = route, transient = true)
            if (alternate || !sent) android.util.Log.i("GalaxySSIVoice",
                "Meeting heartbeat seq=$seq alternate=$alternate submitted=$sent receipts=$meetingReceipts")
            sent
        }.getOrElse {
            android.util.Log.w("GalaxySSIVoice", "Meeting heartbeat failed: " + it.javaClass.simpleName)
            false
        }
    }

    fun limits(request: String) = send("limits", limitsRequest = request)

    fun displayed(token: String) = send("displayed", displayId = token)

    fun skydiveResult(token: String, result: JSONObject, live: (() -> Boolean)? = null) =
        send("skydive_result", screenReply = token to result, live = live)

    fun controlReceipt(id: String, state: String) = send("task_control_receipt", control = id to state)

    fun answer(token: String, request: String, text: String?) {
        if (active.get() === this) replies.offer(token, request, text)
    }

    fun withdrawAnswer(token: String) = replies.retire(token)

    fun revise(control: String, token: String, delivery: AgentPendingDelivery, text: String,
               stopped: java.util.concurrent.atomic.AtomicBoolean) {
        send("task_revision", revision = Revision(control, token, delivery, text, stopped))
    }

    private class Revision(val control: String, val token: String, val delivery: AgentPendingDelivery,
                           val text: String, val stopped: java.util.concurrent.atomic.AtomicBoolean)

    fun taskStatus(token: String, status: String, localReadout: Boolean = false,
                   mailIssue: VoiceMailReview.Issue? = null, directTurn: String? = null) {
        if (!progressReceipts) return send("task_progress", task = token to status,
            localReadout = localReadout, mailIssue = mailIssue)
        sender.execute {
            if (active.get() === this) receipts.offer(
                VoiceProgressReceipts.Notice(token, status, localReadout, mailIssue, directTurn), resume = progressResume)
        }
    }

    private fun peer(context: Context) = GalaxySSILinkProtocol.serverLink(context, desktop, route)?.takeIf {
        it.paired && (composer == null || it.fullDesktopExecutor) && it.routes.clientRouteId == route &&
            fingerprint.isNotBlank() && it.desktopFingerprint == fingerprint
    }

    fun paired(context: Context): Boolean = active.get() === this &&
        peer(context)?.let { GalaxySSILinkProtocol.isCryptographicallyReady(context, it) } == true

    fun close() {
        if (active.compareAndSet(this, null)) {
            replies.clear()
            sender.execute {
                skydivePulse?.cancel(false)
                skydivePulse = null
                meetingPulse?.close()
                meetingPulse = null
                receipts.close()
            }
            send("stop")
        }
    }

    private fun send(op: String, sdp: String? = null, meeting: Boolean = false, displayId: String? = null,
                     task: Pair<String, String>? = null, history: (() -> JSONArray?)? = null,
                     localReadout: Boolean = false, control: Pair<String, String>? = null,
                     limitsRequest: String? = null, mailIssue: VoiceMailReview.Issue? = null,
                     progressId: String? = null, directTurn: String? = null,
                     response: Pair<String, String>? = null, revision: Revision? = null, phone: Boolean = false,
                     composerReply: String? = null, privateMessage: JSONObject? = null,
                     skydive: Boolean = false, global: Boolean = false, video: Boolean = false,
                     screenReply: Pair<String, JSONObject>? = null, live: (() -> Boolean)? = null,
                     retryReceipt: Boolean = false) {
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        // A phone observation must not sit behind history, heartbeats or pending task updates.
        val executor = if (screenReply != null) screenSender else sender
        executor.execute {
            if (op != "stop" && active.get() !== this) return@execute
            val sent = runCatching {
                val data = JSONObject().put("type", "codex_voice").put("session_id", id).put("op", op)
                    .put("client_route_id", route)
                if (sdp != null) data.put("sdp", sdp)
                if (meeting) data.put("mode", "meeting")
                if (meeting && phone) data.put("meeting_keepalive_v1", true)
                if (op == "start" && composer != null) {
                    data.put("composer_v1", composer)
                    if (privateChat) data.put("private_chat", true)
                    history?.invoke()?.let { data.put("voice_history_v1", it) }
                } else if (op == "start" && !meeting && skydive) {
                    data.put("display_text", true).put("skydive_v1", true).put("skydive_pointer_v1", true)
                        .put("language", language).put("skydive_keepalive_v1", true)
                    if (global) data.put("skydive_phone_v1", true).put("skydive_controls_v1", true)
                        .put("skydive_back_v1", true).put("skydive_calls_v1", true)
                        .put("skydive_samsung_text_v1", true)
                    if (global && android.os.Build.VERSION.SDK_INT >= 34)
                        data.put("skydive_window_tap_v1", true)
                    if (video) {
                        data.put("skydive_video_v1", true).put("skydive_context_v1", true)
                        if (global && android.os.Build.VERSION.SDK_INT >= 34) data.put("skydive_visual_tap_v1", true)
                    }
                    runCatching { history?.invoke() }.getOrNull()?.let { data.put("voice_history_v1", it) }
                } else if (op == "start" && !meeting) {
                    data.put("display_text", true).put("agent_tasks", true).put("language", language)
                    if (projectChat != null) data.put("project_chat_v1", projectChat).put("project_only_v2", true)
                    data.put("task_control_v1", true).put("direct_codex_v1", true).put("caller_questions_v1", true)
                        .put("direct_revisions_v1", true)
                        .put("agent_refs_v1", true).put("reply_context_v1", true)
                        .put("result_questions_v1", true).put("prior_tasks_v1", true).put("prior_stop_v1", true)
                        .put("usage_v1", true).put("progress_receipts_v1", true).put("progress_resume_v1", true)
                        .put("phone_results_v1", true).put("private_messages_v1", true)
                    runCatching { history?.invoke() }.getOrNull()?.let { data.put("voice_history_v1", it) }
                    if (active.get() !== this) return@execute
                }
                task?.let { data.put("proposal_id", it.first).put("status", it.second) }
                if (composerReply != null) data.put("text", composerReply)
                if (progressId != null) data.put("progress_id", progressId)
                if (directTurn != null && task?.second == "submitted" && VoiceTaskRoute.isDirect(directTurn))
                    data.put("direct_turn_id", directTurn)
                if (mailIssue != null && (task?.second == "stopped" || task?.second == "unconfirmed"))
                    data.put("mail_issue", mailIssue.wire)
                if (localReadout) data.put("local_readout", true)
                control?.let { data.put("control_id", it.first).put("state", it.second) }
                if (displayId != null) data.put("display_id", displayId)
                if (limitsRequest != null) data.put("request_id", limitsRequest)
                val paired = GalaxySSIMqttClient.applicationContext()?.let(::peer) ?: return@runCatching false
                screenReply?.let { (token, result) ->
                    if (active.get() !== this) return@execute
                    result.optJSONObject("live_frame_v1")?.let { sample ->
                        val age = android.os.SystemClock.elapsedRealtime() - sample.optLong("captured_ms")
                        sample.remove("captured_ms")
                        if (age !in 0L..500L || live?.invoke() != true) result.remove("live_frame_v1")
                        else sample.put("age_ms", age)
                    }
                    result.put("phone_queue_ms", android.os.SystemClock.elapsedRealtime() - queuedAt)
                    data.put("request_id", token).put("result", result)
                }
                if (privateMessage != null) {
                    if (!paired.fullDesktopExecutor || active.get() !== this) return@execute
                    data.put("message", privateMessage)
                }
                revision?.let {
                    if (!paired.fullDesktopExecutor || active.get() !== this || it.stopped.get()) return@execute
                    data.put("control_id", it.control).put("proposal_id", it.token)
                        .put("task_id", it.delivery.taskId).put("turn_id", it.delivery.turnId)
                        .put("correction", it.text)
                }
                response?.let { (token, request) ->
                    if (!paired.fullDesktopExecutor || active.get() !== this) return@execute
                    val reply = replies.current(token, request) ?: return@execute
                    data.put("proposal_id", token).put("question_id", request).put("answer", reply.text)
                }
                GalaxySSIMqttClient.publishDesktopControlPayload(desktop, data, durable = false,
                    clientRouteId = route, transient = true)
            }.getOrDefault(false)
            if (screenReply != null) {
                android.util.Log.i("GalaxySSIVoice",
                    "Skydive receipt submitted=$sent elapsed_ms=${android.os.SystemClock.elapsedRealtime() - queuedAt} retry=$retryReceipt")
                if (!sent && !retryReceipt && active.get() === this && skydiveSession) {
                    val retry = screenReply.first to SkydiveReceipt.retry(screenReply.second)
                    sender.schedule({
                        if (active.get() === this && skydiveSession)
                            send("skydive_result", screenReply = retry, retryReceipt = true)
                    }, 250, TimeUnit.MILLISECONDS)
                }
            }
            if (!sent && op == "start" && active.get() === this)
                onEvent(JSONObject().put("op", "error").put("reason", "offline"))
            if (!sent && limitsRequest != null && active.get() === this)
                onEvent(JSONObject().put("op", "limits").put("request_id", limitsRequest)
                    .put("snapshot", JSONObject().put("state", "offline")))
        }
    }

    companion object {
        private val sender = Executors.newSingleThreadScheduledExecutor()
        private val screenSender = Executors.newSingleThreadExecutor()
        private val active = AtomicReference<CodexVoiceLink?>()
        val skydiveActive get() = active.get()?.skydiveSession == true
        val inUse get() = active.get() != null

        fun receive(context: Context, desktop: String, payload: JSONObject) {
            val link = active.get() ?: return
            if (link.desktop != desktop || payload.optString("session_id") != link.id) return
            val peer = link.peer(context) ?: return
            when (payload.optString("op")) {
                "task_question", "task_question_closed" -> {
                    if (!link.directCodex || !peer.fullDesktopExecutor) return
                    if (payload.optString("op") == "task_question_closed")
                        link.replies.retire(payload.optString("proposal_id"), payload.optString("question_id"))
                }
                "answer" -> {
                    link.meetingReceipts = if (link.skydiveSession) payload.opt("skydive_keepalive_v1") == true
                        else payload.opt("meeting_keepalive_v1") == true
                    link.directCodex = payload.opt("direct_codex_v1") == true
                    link.replyContext = link.directCodex && payload.opt("reply_context_v1") == true
                    link.progressReceipts = payload.opt("progress_receipts_v1") == true
                    link.progressResume = link.progressReceipts && payload.opt("progress_resume_v1") == true
                }
                "alive_ack" -> {
                    val seq = payload.optLong("pulse_v1", 0)
                    if (link.meetingReceipts && seq > 0) sender.execute {
                        if (active.get() === link) link.meetingPulse?.acknowledge(seq)
                    }
                    return
                }
                "task_progress_ack" -> {
                    val receipt = payload.opt("progress_id") as? String ?: return
                    val token = payload.opt("proposal_id") as? String ?: return
                    if (link.progressReceipts && receipt.length == 32 && token.length == 32) sender.execute {
                        if (active.get() === link) link.receipts.acknowledge(receipt, token)
                    }
                    return
                }
            }
            if (payload.optString("op") == "limits" && !peer.fullDesktopExecutor) {
                link.onEvent(JSONObject().put("op", "limits_denied").put("request_id", payload.optString("request_id")))
                return
            }
            link.onEvent(payload)
        }

        fun composer(target: PairedTarget, kind: String, privateChat: Boolean, onEvent: (JSONObject) -> Unit) =
            CodexVoiceLink(target.desktop, target.route, target.contact, target.label,
                target.fingerprint, "", onEvent, composer = kind, privateChat = privateChat)

        fun candidates(context: Context, conversation: String, allowProject: Boolean = false,
                       onEvent: (JSONObject) -> Unit): List<CodexVoiceLink> {
            val preferred = AgentModelSelectionSettings.selection(context, conversation).targetId
            return pairedTargets(context, preferred).map { target ->
                CodexVoiceLink(target.desktop, target.route, target.contact, target.label,
                    target.fingerprint, context.resources.configuration.locales[0].language, onEvent,
                    if (allowProject && target.fullExecutor && conversation.isNotBlank())
                        VoiceProjectTask.scope(conversation) else null)
            }
        }

        internal data class PairedTarget(
            val desktop: String, val route: String, val contact: String, val label: String,
            val fingerprint: String, val fullExecutor: Boolean
        ) {
            fun directRoute(): VoiceTaskRoute? {
                if (!fullExecutor || desktop.isBlank() || route.isBlank() || contact.isBlank() || fingerprint.isBlank()) return null
                return VoiceTaskRoute(desktop, route, "desktop", contact, fingerprint = fingerprint)
            }
        }

        fun pairedTargets(context: Context, preferred: String): List<PairedTarget> {
            val registry = AppStoreAgentConnectorRegistry(context)
            val contacts = AgentConnectorContactSnapshot.from(AppStore.contacts(context))
            val blocked = EncryptedAgentDataDisclosureStore(context).blockedDestinationIds()
            return registry.availableTargets().filter { candidate ->
                candidate.kind == AgentConnectorKind.AGENT && (candidate.id == "codex" || candidate.id.endsWith(":codex")) &&
                    (!preferred.endsWith(":codex") || candidate.id == preferred)
            }.flatMap { candidate -> contacts.matchingContactIds(candidate.id) }.distinct().mapNotNull { contact ->
                if (contact in blocked || !AppStore.usesPcConnectorTunnel(context, contact) ||
                    AppStore.agentIdForContact(context, contact) != "codex" || !registry.contactReady(contact, contacts))
                    return@mapNotNull null
                val desktop = AppStore.desktopIdForContact(context, contact)
                val link = GalaxySSILinkProtocol.serverLink(context, desktop)?.takeIf {
                    it.paired && it.desktopFingerprint.isNotBlank()
                }
                    ?: return@mapNotNull null
                val name = contacts.contactById(contact)?.optString("desktop_name").orEmpty().ifBlank { "Desktop" }
                PairedTarget(desktop, link.routes.clientRouteId, contact, name.take(60) + " · " + desktop.takeLast(6),
                    link.desktopFingerprint, link.fullDesktopExecutor)
            }.distinctBy { it.desktop }
        }
    }
}

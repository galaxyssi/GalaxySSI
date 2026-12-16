package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.ImageView
import com.galaxyssi.chat.DesktopStepReceipt.Event
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Separate from native full-access confirmations. No model argument can accept a prompt. */
internal object AgentWindowReview {
    const val WIRE_TOOL = "desktop.window.review"
    private val replies = ConcurrentHashMap<String, ArrayBlockingQueue<JSONObject>>()
    private val busy = AtomicBoolean()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val handle = Regex("[a-f0-9]{64}")

    fun receive(action: String, receipt: JSONObject) {
        replies[action]?.offer(receipt)
    }

    private data class Target(val id: String, val label: String, val session: String, val route: String,
                              val locate: Boolean, val activate: Boolean, val tabs: Boolean)
    internal data class Choice(val token: String, val title: String, val foreground: Boolean,
                               val browser: String? = null) {
        val label get() = if (browser == null) title else (if (browser == "msedge") "Edge" else "Chrome") + " · " + title
    }
    private class ReviewFailure(val code: String) : Exception()
    private class FrameBlocked(val reason: Int) : Exception()

    internal fun validQuery(value: String) = value.length in 2..64 && value.count { it.isLetterOrDigit() } >= 2 &&
        value == value.trim() && value == clean(value) && value.none { it.category == CharCategory.FORMAT }

    private fun targets(context: Context): List<Target> = GalaxySSILinkProtocol.allServerLinks(context)
        .filter { it.paired && it.fullDesktopExecutor && GalaxySSILinkProtocol.isCryptographicallyReady(context, it) }
        .mapNotNull { link ->
            val pc = DesktopRemoteControl.snapshot(context, link.desktopId)
            val auth = pc.currentAuthorization ?: return@mapNotNull null
            if (!pc.enabled || auth.status != "active" || WIRE_TOOL !in auth.allowedTools ||
                auth.desktopSessionId.isBlank() || auth.desktopSessionExpiresAt <= System.currentTimeMillis()
            ) return@mapNotNull null
            Target(pc.desktopId, clean(pc.desktopName) + " · " + link.desktopFingerprint.takeLast(8),
                auth.desktopSessionId, link.routes.clientRouteId, DesktopRemoteControl.SURFACE_LIST in auth.allowedTools,
                DesktopRemoteControl.WINDOW_ACTIVATE in auth.allowedTools,
                DesktopRemoteControl.PERCEIVE in auth.allowedTools && DesktopRemoteControl.WINDOW_SWITCH in auth.allowedTools)
        }

    private fun clean(value: String) = value.filterNot {
        it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
    }.take(100)

    fun availability(context: Context): AgentNativeToolAvailability {
        val ready = GalaxySSIMqttClient.isConnected() && GalaxySSIMqttClient.isSecureReady() && targets(context).isNotEmpty()
        return AgentNativeToolAvailability(
            if (ready) AgentNativeToolAvailabilityStatus.AVAILABLE else AgentNativeToolAvailabilityStatus.REQUIRES_SETUP,
            if (ready) "Window review requires a foreground phone confirmation"
            else "Connect an authorized PC with window review enabled", System.currentTimeMillis())
    }

    fun invoke(context: Context, call: AgentNativeToolInvocation): AgentNativeToolExecutionResult {
        if (Looper.myLooper() == Looper.getMainLooper() || !busy.compareAndSet(false, true))
            return rejected()
        var scrollSent = false
        var switchSent = false
        var lastFrameAction: String? = null
        fun blocked(label: Int, code: String): AgentNativeToolExecutionResult {
            if (VoiceTaskRoute.owns(call.context.turnId))
                VoiceDesktopProgress.notify(call.context.conversationId, call.context.turnId, label)
            return AgentNativeToolExecutionResult.failure(code, context.getString(label))
        }
        try {
            val host = AppForegroundTracker.singleAgentHost() ?: return rejected()
            val turn = call.context.turnId
            val op = call.input["operation"] as? String ?: return rejected()
            val query = call.input["window_title"] as? String
            if (query != null && (!VoiceTaskRoute.owns(turn) || !validQuery(query))) return rejected()
            val source = VoiceDelegationLexicon.sourceKey(query.orEmpty()).takeIf { it.isNotEmpty() }
            var requestedDays: VoiceChatWindow.Days? = null
            var captureDay: java.time.LocalDate? = null
            var dateObserved = false
            val expectedTarget = if (VoiceTaskRoute.owns(turn)) {
                val binding = AgentTurnReceipt.fileRow(context, call.context.conversationId, turn)
                    .optJSONObject("voice_route") ?: return rejected()
                if (binding.has("window_source_v1") &&
                    !binding.getString("window_source_v1").equals(query, ignoreCase = true)) return rejected()
                if (binding.has(VoiceChatWindow.BINDING)) {
                    if (source != "wechat") return rejected()
                    requestedDays = VoiceChatWindow.decode(binding.optString(VoiceChatWindow.BINDING))
                        ?: return blocked(R.string.voice_window_date_unverified, "window_date_unverified")
                }
                if (binding.has(VoiceWindowGate.BINDING)) {
                    val target = binding.getString(VoiceWindowGate.BINDING)
                    if (source == null || !handle.matches(target))
                        return blocked(R.string.voice_window_one_record, "window_target_unresolved")
                    target
                } else null
            } else null
            if (turn.isBlank() || op !in setOf("inspect", "scroll_up", "scroll_down")) return rejected()
            val requested = VoiceTaskRoute.desktop(context, call.context, call.input["desktop_id"] as? String ?: "")
            val choices = targets(context).filter { requested.isBlank() || it.id == requested }
            if (choices.isEmpty()) return rejected()
            val selected = if (VoiceTaskRoute.owns(turn) && requested.isNotBlank() && choices.size == 1) 0
                else ask(host, call, R.string.window_choose, choices = choices.map { it.label })
            val pc = choices.getOrNull(selected) ?: return rejected()
            if (query != null && !pc.locate) return AgentNativeToolExecutionResult.failure(
                "window_search_unavailable", "This Desktop session does not allow listing open windows.")

            val scope = if (VoiceTaskRoute.owns(turn)) VoiceWindowFrames.Scope(
                call.context.conversationId, turn, pc.id, pc.route, pc.session, query) else null
            val prior = scope?.let { VoiceWindowFrames.shared.take(it, SystemClock.elapsedRealtime()) }
            if (scope != null && (prior != null && op == "inspect" || prior == null &&
                    VoiceDesktopRevision.windowStarted(AgentTurnReceipt.fileRow(context, scope.chat, turn)))) {
                return expired()
            }
            var frameDeadline = 0L
            fun record(action: String, event: Event, elapsed: Long? = null) {
                if (VoiceTaskRoute.owns(turn)) AgentTurnReceipt.desktopStep(context, call.context.conversationId,
                    turn, action, AgentDesktopRemoteNativeTools.WINDOW_REVIEW, event, replyMs = elapsed)
            }
            fun exchange(stage: String, window: String, revision: String): JSONObject {
                call.checkpoint()
                check(pc in targets(context) && AppForegroundTracker.isActivityForeground(host) &&
                    host.agentTranscriptStore.activeConversation().id == call.context.conversationId)
                VoiceTaskRoute.desktop(context, call.context, pc.id, pc.route)
                check(AgentTurnReceipt.allowDesktopDispatch(context, call.context.conversationId, turn, pc.id,
                    pc.route, AgentDesktopRemoteNativeTools.WINDOW_REVIEW, stage))
                call.checkpoint()
                if (prior != null && SystemClock.elapsedRealtime() >= prior.expires)
                    throw ReviewFailure("window_selection_expired")
                val action = UUID.randomUUID().toString()
                val waiting = ArrayBlockingQueue<JSONObject>(1)
                replies[action] = waiting
                var observation = Event.UNKNOWN
                var elapsed: Long? = null
                try {
                    val input = JSONObject().put("stage", stage)
                    if (stage == "locate") input.put("query", requireNotNull(query))
                    else input.put("window", window).put("revision", revision)
                    val start = SystemClock.elapsedRealtime()
                    record(action, when (stage) {
                        "locate", "identify" -> Event.LOCATE_WINDOW
                        "locate_tabs" -> Event.LOCATE_TABS
                        "open_tab" -> Event.PREVIEW_TAB
                        "preview", "open_preview" -> Event.PREVIEW_WINDOW
                        "scroll_up", "scroll_down" -> Event.SCROLL_WINDOW
                        else -> error("Unknown review stage")
                    })
                    if (stage.startsWith("scroll_")) scrollSent = true
                    if (!DesktopRemoteControl.reviewWindow(pc.id, action, input, pc.session, pc.route)) {
                        observation = Event.SEND_FAILED
                        throw ReviewFailure("window_not_sent")
                    }
                    val receipt = await(waiting, call)
                    check(receipt.getString("tool_id") == WIRE_TOOL)
                    elapsed = SystemClock.elapsedRealtime() - start
                    if (receipt.optString("status") != "succeeded") {
                        if (scrollSent && receipt.optString("status") == "failed" &&
                            receipt.optJSONObject("error")?.optString("code") == "window_preview_stale") {
                            observation = Event.NOT_STARTED
                            throw ReviewFailure("window_preview_stale")
                        }
                        if (!scrollSent && !switchSent && receipt.optString("status") == "failed") observation = Event.FAILED
                        throw ReviewFailure(receipt.optJSONObject("error")?.optString("code").orEmpty())
                    }
                    check(pc in targets(context))
                    val output = receipt.getJSONObject("output")
                    check(output.getString("stage") == stage)
                    if (source != null && stage in setOf("locate", "locate_tabs") &&
                        output.opt("outcome") == "matched" && output.opt("source_check_v1") != source) {
                        throw ReviewFailure("window_source_unsupported")
                    }
                    if (window.isNotEmpty()) {
                        check(output.getString("window") == window)
                        if (stage != "locate_tabs") {
                            lastFrameAction = action
                            frameDeadline = start + VoiceWindowFrames.LIFE_MS
                            captureDay = (output.opt("capture_day_v1") as? String)?.let {
                                runCatching { java.time.LocalDate.parse(it) }.getOrNull()
                            }
                        }
                    }
                    observation = Event.RETURNED
                    return output
                } finally {
                    replies.remove(action)
                    DesktopRemoteControl.finishWindowReview(action)
                    record(action, if (call.isTimedOut && elapsed == null) Event.TIMEOUT else observation, elapsed)
                }
            }

            val located = if (prior != null || query == null) null else {
                val windows = exchange("locate", "", "")
                val search = windows.opt("tab_search_v1") as? String
                val output = if (windows.opt("outcome") == "not_found" && pc.tabs && pc.activate &&
                    search != null && handle.matches(search)) {
                    if (ask(host, call, R.string.window_tab_lookup, pc.label + "\n" + query,
                            R.string.window_tab_lookup_once) != 0) return rejected()
                    exchange("locate_tabs", search, "")
                } else windows
                val tabs = output.opt("stage") == "locate_tabs"
                when (output.getString("outcome")) {
                    "not_found" -> return if (source != null)
                        blocked(R.string.voice_window_not_found, "window_not_found")
                    else AgentNativeToolExecutionResult.failure("window_not_found",
                        if (tabs) "No eligible application window or accessible browser tab matched. No account history was searched. Ask the user to open the intended page."
                        else "No eligible open window matched. Hidden chats and inactive browser tabs were not searched. Ask the user to open the intended page.")
                    "narrow" -> return ambiguous()
                    "matched" -> Unit
                    else -> return rejected()
                }
                val matches = parseChoices(output)
                val labels = matches.map { if (it.foreground) host.getString(R.string.window_active_title, it.title) else it.label }
                if (labels.distinct().size != labels.size) return ambiguous()
                val index = if (matches.size == 1) 0 else ask(host, call,
                    if (tabs) R.string.window_tab_match else R.string.window_match, choices = labels)
                val chosen = matches.getOrNull(index) ?: return rejected()
                if (!chosen.foreground && !pc.activate) return AgentNativeToolExecutionResult.failure(
                    "window_activation_unavailable", "A matching window is not in front and switching is not authorized.")
                chosen
            }
            val result = review(op, { stage, token, revision ->
                if (stage == "open_tab" || stage == "open_preview" && located?.foreground == false) switchSent = true
                exchange(stage, token, revision)
            }, { title, prompt, accept, image ->
                val windowTitle = located?.label ?: clean(title)
                val label = buildString {
                    append(pc.label)
                    if (windowTitle.isNotBlank()) append("\n").append(windowTitle)
                    if (source != null && image == null) append("\n").append(host.getString(R.string.window_source_check))
                }
                val scrolling = prompt == R.string.window_up || prompt == R.string.window_down
                val until = when {
                    scrolling -> prior?.expires ?: frameDeadline
                    source != null && image != null -> frameDeadline
                    else -> Long.MAX_VALUE
                }
                val approved = ask(host, call, prompt, label, accept, image, expires = until) == 0
                if (SystemClock.elapsedRealtime() >= until)
                    throw ReviewFailure("window_selection_expired")
                approved
            }, located, prior, requiredSource = source, screen = { image ->
                call.checkpoint()
                val budget = minOf(5_000L, call.remainingTimeMillis, frameDeadline - SystemClock.elapsedRealtime())
                val observed = if (budget <= 0L) null else runCatching {
                    AgentAndroidMlKitContentOcr(context).recognizeBytes(image.jpegBytes, AgentOcrRequest("",
                        AgentOcrSourceKind.CAPTURED, DESKTOP_SCREENSHOT_BYTE_LIMIT.toLong(), budget,
                        AgentOcrScript.CHINESE))
                }.getOrNull()
                call.checkpoint()
                if (SystemClock.elapsedRealtime() >= frameDeadline || pc !in targets(context))
                    throw ReviewFailure("window_selection_expired")
                if (observed == null) throw FrameBlocked(R.string.voice_window_unreadable)
                VoiceWindowGate.obstacle(observed.lines.map { it.text })?.let { throw FrameBlocked(it) }
                VoiceWindowGate.recordIssue(requireNotNull(source), expectedTarget, observed)?.let { throw FrameBlocked(it) }
                // Only the latest image may supply a reference, even after an approved scroll.
                if (requestedDays != null)
                    dateObserved = VoiceChatWindow.messages(observed, requestedDays, captureDay).isNotEmpty()
            }, remember = { window, digest, image ->
                val now = SystemClock.elapsedRealtime()
                if (scope == null || now >= frameDeadline) false else {
                    val frame = VoiceWindowFrames.Frame(window, digest, image, frameDeadline, captureDay)
                    VoiceWindowFrames.shared.keep(scope, frame, now)
                    main.postDelayed({ VoiceWindowFrames.shared.prune(SystemClock.elapsedRealtime()) },
                        frameDeadline - now)
                    true
                }
            }) { image ->
                call.checkpoint()
                if (source != null && SystemClock.elapsedRealtime() >= frameDeadline)
                    throw ReviewFailure("window_selection_expired")
                check(pc in targets(context) && AppForegroundTracker.isActivityForeground(host) &&
                    host.agentTranscriptStore.activeConversation().id == call.context.conversationId)
                attach(context, turn, image)
                lastFrameAction?.let { record(it, Event.ATTACHED_WINDOW) }
            }
            return if (requestedDays != null && result.output["image_shared"] == true)
                result.copy(output = result.output + (VoiceChatWindow.OBSERVED to dateObserved))
            else result
        } catch (e: Exception) {
            call.checkpoint()
            if (e is FrameBlocked) return blocked(e.reason, "window_record_unverified")
            if (e is ReviewFailure) when (e.code) {
                "window_source_unsupported" -> return blocked(R.string.voice_window_update, e.code)
                "window_source_unverified" -> if (!scrollSent) return blocked(R.string.voice_window_check_failed, e.code)
            }
            if (e is ReviewFailure && e.code == "window_preview_stale")
                return AgentNativeToolExecutionResult.failure(e.code,
                    "The window or its contents changed before scrolling. No scroll was sent. Do not retry.")
            if (e is ReviewFailure && !scrollSent) {
                val detail = when (e.code) {
                    "desktop_locked" -> "The computer is locked. No preview was shared."
                    "authorization_required", "tool_not_allowed", "desktop_executor_disabled" ->
                        "The computer no longer permits this window operation."
                    "window_selection_expired" -> "The selected window reference expired. No scroll was sent."
                    "window_selection_changed" -> "The selected window changed. It was not captured."
                    "window_tab_unavailable" -> "The computer could not verify the browser tab list. No page content was shared."
                    "window_search_incomplete", "window_search_unavailable" ->
                        "The computer could not list all open windows. No matching result was verified."
                    else -> null
                }
                if (detail != null) return AgentNativeToolExecutionResult.failure(e.code,
                    detail + (if (switchSent && (lastFrameAction != null ||
                        e.code !in setOf("window_selection_expired", "window_selection_changed")))
                        " A window may have switched." else "") + " Do not repeat the operation.")
            }
            if (switchSent && !scrollSent) return AgentNativeToolExecutionResult.failure("window_switch_uncertain",
                "The window may have switched but the preview was not verified. Do not retry.")
            return rejected(scrollSent)
        } finally {
            busy.set(false)
        }
    }

    private fun expired() = AgentNativeToolExecutionResult.failure("window_review_ended",
        "The previous window review is no longer available. No new window was selected. Ask for a fresh request.")

    private fun ambiguous() = AgentNativeToolExecutionResult.failure("window_ambiguous",
        "Open windows could not be distinguished. Ask for one more specific title or ask the user to bring the intended window to the front.")

    internal fun parseChoices(output: JSONObject): List<Choice> {
        val rows = output.getJSONArray("choices")
        val tabs = output.opt("stage") == "locate_tabs"
        require(rows.length() in 1..6)
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val title = row.get("title") as String
            val token = row.get("window") as String
            require(title.isNotBlank() && title.length < 500 && displaySafe(title) &&
                title.none { it.category == CharCategory.FORMAT } && token.matches(Regex("[0-9a-f]{64}")))
            val foreground = row.get("foreground") as Boolean
            val browser = if (tabs) row.get("browser") as String else null
            if (tabs) require(!foreground && browser in setOf("chrome", "msedge"))
            else require(!row.has("browser"))
            Choice(token, title, foreground, browser)
        }.also { require(it.distinctBy(Choice::token).size == it.size && it.count(Choice::foreground) <= 1) }
    }

    internal fun review(
        op: String,
        exchange: (String, String, String) -> JSONObject,
        approve: (String, Int, Int, DesktopControlScreenshot?) -> Boolean,
        located: Choice? = null,
        prior: VoiceWindowFrames.Frame? = null,
        remember: (String, String, DesktopControlScreenshot) -> Boolean = { _, _, _ -> false },
        requiredSource: String? = null,
        screen: (DesktopControlScreenshot) -> Unit = {},
        share: (DesktopControlScreenshot) -> Unit
    ): AgentNativeToolExecutionResult {
        require(op in setOf("inspect", "scroll_up", "scroll_down"))
        require(prior == null || located == null && op != "inspect")
        val chosen = prior?.let { Choice(it.window, "", true) } ?: located ?: exchange("identify", "", "").let {
            check(it.getString("stage") == "identify")
            Choice(it.getString("window"), it.getString("title"), true)
        }
        val window = chosen.token
        val title = chosen.title
        check(handle.matches(window))
        val prompt = when {
            chosen.browser != null -> R.string.window_tab_preview
            chosen.foreground -> R.string.window_preview
            else -> R.string.window_switch_preview
        }
        if (prior == null && !approve(title, prompt,
                if (chosen.foreground) R.string.window_preview_once else R.string.window_switch_once, null)) return rejected()
        fun load(stage: String, revision: String): Pair<JSONObject, DesktopControlScreenshot> {
            val output = exchange(stage, window, revision)
            check(output.getString("stage") == stage && output.getString("window") == window)
            if (requiredSource != null && output.opt("checked_source_v1") != requiredSource)
                throw ReviewFailure("window_source_unverified")
            val image = requireNotNull(DesktopRemoteControl.screenshotFrom(output.getJSONObject("screenshot")))
            if (requiredSource != null || output.has("next_window")) {
                val digest = GalaxySSIMqttWireChunking.sha256(image.jpegBytes)
                if (digest != output.opt("revision")) throw ReviewFailure("window_source_unverified")
                if (requiredSource != null && stage.startsWith("scroll_") &&
                    output.opt("frame_changed") != (digest != revision))
                    throw ReviewFailure("window_source_unverified")
            }
            if (output.has("next_window")) {
                val next = output.get("next_window") as String
                check(handle.matches(next))
                if (stage.startsWith("scroll_"))
                    check(next != window && output.opt("frame_changed") == true && revision != output.opt("revision"))
                else check(next == window)
            }
            if (requiredSource != null) screen(image)
            return output to image
        }
        val preview = prior?.let {
            if (requiredSource != null && GalaxySSIMqttWireChunking.sha256(it.image.jpegBytes) != it.revision)
                throw ReviewFailure("window_source_unverified")
            JSONObject().put("revision", it.revision) to it.image
        }
            ?: load(when {
                located == null -> "preview"
                chosen.browser != null -> "open_tab"
                else -> "open_preview"
            }, "")
        val scroll = op != "inspect"
        val (frame, image) = if (scroll) {
            val prompt = if (op == "scroll_up") R.string.window_up else R.string.window_down
            if (!approve(title, prompt, R.string.window_scroll_once, preview.second)) return rejected()
            load(op, preview.first.getString("revision"))
        } else preview
        val changed = scroll && frame.getBoolean("frame_changed")
        val shared = approve(title, R.string.window_share, R.string.window_share_once, image)
        if (shared) share(image) else if (!scroll) return rejected()
        val canScroll = shared && (!scroll || changed) && frame.has("next_window") &&
            remember(frame.getString("next_window"), frame.getString("revision"), image)
        return AgentNativeToolExecutionResult.success(
            buildMap<String, Any> {
                put("image_shared", shared)
                put("scroll_dispatched", scroll)
                put("frame_changed", changed)
                put("scroll_available", canScroll)
                if (requiredSource != null) put("checked_source_v1", requiredSource)
            },
            "Only a visual change can be observed, not task completion. Do not retry without a new user request.",
            metadata = mapOf("remote_verification_status" to if (!scroll || changed) "passed" else "skipped",
                "remote_verification_evidence" to mapOf("signed_frame" to true, "changed" to changed)))
    }

    // Only the last deliberately shared, session-bound frame is eligible. OCR is local;
    // never persist or send the observed lines as a second source of instructions.
    fun matchFileClue(context: Context, call: AgentNativeToolInvocation, desktop: String, route: String,
                      binding: JSONObject): Boolean {
        val clue = call.input["query"] as? String ?: return false
        val chat = VoiceDelegationLexicon.sourceKey(binding.optString("window_source_v1")) == "wechat"
        val days = if (binding.has(VoiceChatWindow.BINDING)) {
            if (!chat) return false
            VoiceChatWindow.decode(binding.optString(VoiceChatWindow.BINDING)) ?: return false
        } else null
        val pc = targets(context).singleOrNull { it.id == desktop && it.route == route } ?: return false
        val frame = VoiceWindowFrames.shared.takeForLookup(call.context.conversationId, call.context.turnId,
            desktop, route, pc.session, SystemClock.elapsedRealtime()) ?: return false
        call.checkpoint()
        val budget = call.remainingTimeMillis.coerceAtMost(5_000L)
        if (budget <= 0L || GalaxySSIMqttWireChunking.sha256(frame.image.jpegBytes) != frame.revision) return false
        val observed = runCatching {
            AgentAndroidMlKitContentOcr(context).recognizeBytes(frame.image.jpegBytes, AgentOcrRequest("",
                AgentOcrSourceKind.CAPTURED, DESKTOP_SCREENSHOT_BYTE_LIMIT.toLong(), budget,
                if (chat || clue.any { it.code > 127 }) AgentOcrScript.CHINESE else AgentOcrScript.LATIN))
        }.getOrNull()
        call.checkpoint()
        if (observed == null || SystemClock.elapsedRealtime() >= frame.expires || pc !in targets(context)) return false
        val lines = if (chat) VoiceChatWindow.messages(observed, days, frame.captureDay)
            else observed.lines.map { it.text }
        return VoiceFileClue.matches(clue, lines)
    }

    fun confirmDocument(context: Context, call: AgentNativeToolInvocation, desktop: String, evidence: String? = null): Boolean {
        val path = call.input["relative_path"] as? String ?: return false
        val size = (call.input["size_bytes"] as? Number)?.toLong() ?: return false
        val description = call.input["root"].toString() + "/" + path + "\n" + AgentInputAttachment.humanSize(size) +
            "\n\n" + (evidence ?: context.getString(R.string.desktop_comparison_unchecked))
        return confirmRead(context, call, desktop, R.string.desktop_receive_title, description, R.string.desktop_receive_once)
    }

    fun confirmRead(context: Context, call: AgentNativeToolInvocation, desktop: String,
                    title: Int, description: String, accept: Int): Boolean =
        foregroundReview(context, call, desktop, title, description, accept, emptyList()) == 0

    fun voiceMail(context: Context, call: AgentNativeToolInvocation, destination: InboxDestination,
                  scope: VoiceMailReview.Scope, timing: VoiceMailReview.Timing): VoiceMailReview.Decision {
        val unavailable = VoiceMailReview.Decision.UNAVAILABLE
        if (Looper.myLooper() == Looper.getMainLooper() || !displaySafe(call.input)) return unavailable
        var acquired = false
        try {
            val period = when (call.input["period"]) {
                "today" -> R.string.agent_session_today
                "yesterday" -> R.string.agent_session_yesterday
                "last_7_days" -> R.string.voice_mail_week
                "last_week" -> R.string.voice_mail_last_week
                else -> return unavailable
            }
            val question = buildList {
                val account = call.input["account"] as? String
                add(if (account != null) context.getString(R.string.voice_mail_account, account)
                    else context.getString(R.string.voice_mail_current))
                call.input["sender"]?.let { add(context.getString(R.string.voice_mail_sender, it)) }
                call.input["keywords"]?.let { add(context.getString(R.string.voice_mail_keywords, it)) }
                call.input["gmail_label"]?.let {
                    add(context.getString(VoiceInboxRead.Label.parse(it)?.message ?: return unavailable))
                }
                if (scope == VoiceMailReview.Scope.DOCUMENTS) {
                    val folder = if (call.input["root"] == "project") context.getString(R.string.voice_project_folder)
                        else call.input["root"]
                    add(context.getString(R.string.voice_mail_files, folder, call.input["extension"]))
                    (call.input["exclude_fragments"] as? List<*>)?.takeIf { it.isNotEmpty() }?.let {
                        add(context.getString(R.string.voice_mail_exclude, it.joinToString(", ")))
                    }
                }
                add(context.getString(R.string.voice_mail_ask, context.getString(scope.questionId,
                    context.getString(period)), context.getString(scope.phraseId)))
            }.joinToString(" ")
            if (question != AgentObservationRedaction.redact(question)) return unavailable
            timing.mark(VoiceMailReview.Stage.SCOPED)
            val review = VoiceMailReview(call.context.turnId, destination, scope, question,
                SystemClock.elapsedRealtime() + minOf(45_000L, call.remainingTimeMillis),
                phraseLanguage = if (MeetingTranscript.chineseSource(context.getString(scope.phraseId)) == true)
                    "zh" else "en", timing = timing)
            try {
                acquired = review.acquire(busy, call::checkpoint, SystemClock::elapsedRealtime)
                if (!acquired) return review.result ?: if (review.expired(SystemClock.elapsedRealtime()))
                    VoiceMailReview.Decision.EXPIRED else VoiceMailReview.Decision.BUSY
                timing.mark(VoiceMailReview.Stage.SLOT)
                var owner: MainActivity? = null
                main.post(object : Runnable {
                    override fun run() {
                        if (review.result != null) return
                        if (call.isCancellationRequested || call.isTimedOut) return review.abort()
                        val host = AppForegroundTracker.singleAgentHost()
                        val voice = host?.agentVoiceConversation
                        val reason = when {
                            host == null || voice == null -> VoiceMailReview.Decision.NOT_VISIBLE
                            owner != null && owner !== host -> VoiceMailReview.Decision.CALL_CHANGED
                            else -> {
                                owner = host
                                timing.mark(VoiceMailReview.Stage.CALL)
                                runCatching { voice.askMail(call.context.conversationId, review) }.getOrElse {
                                    android.util.Log.w("GalaxySSIVoice", "mail_prompt_error type=" + it.javaClass.simpleName)
                                    unavailable
                                }
                            }
                        } ?: return
                        if (review.defer(reason, SystemClock.elapsedRealtime())) main.postDelayed(this, 350)
                        else review.abort(reason)
                    }
                })
                val decision = review.await(call::checkpoint, SystemClock::elapsedRealtime)
                if (decision != VoiceMailReview.Decision.APPROVE) return decision
                val host = owner ?: return unavailable
                if (AppForegroundTracker.singleAgentHost() !== host) return VoiceMailReview.Decision.NOT_VISIBLE
                if (destination.resolve(host) == null ||
                    VoiceTaskRoute.desktop(context, call.context, destination.desktop, destination.route) != destination.desktop)
                    return VoiceMailReview.Decision.TARGET_CHANGED
                timing.mark(VoiceMailReview.Stage.RECHECKED)
                return decision
            } finally {
                review.abort()
            }
        } catch (error: Exception) {
            call.checkpoint()
            android.util.Log.w("GalaxySSIVoice", "mail_review_error type=" + error.javaClass.simpleName)
            return unavailable
        } finally {
            if (acquired) busy.set(false)
        }
    }

    fun chooseDocument(context: Context, call: AgentNativeToolInvocation, desktop: String,
                       choices: List<String>): Int {
        if (choices.size !in 2..4 || choices.distinct().size != choices.size) return -1
        return foregroundReview(context, call, desktop, R.string.desktop_compare_choose,
            "", 0, choices)
    }

    private fun foregroundReview(context: Context, call: AgentNativeToolInvocation, desktop: String,
                                 title: Int, description: String, accept: Int, choices: List<String>): Int {
        if (Looper.myLooper() == Looper.getMainLooper() || !busy.compareAndSet(false, true)) return -1
        return try {
            val host = AppForegroundTracker.singleAgentHost() ?: return -1
            val link = GalaxySSILinkProtocol.serverLink(context, desktop) ?: return -1
            val route = link.routes.clientRouteId
            if (!displaySafe(call.input)) return -1
            val label = clean(DesktopRemoteControl.snapshot(context, desktop).desktopName) +
                " · " + link.desktopFingerprint.takeLast(8) + "\n\n" + description
            val index = ask(host, call, title, label, accept, choices = choices)
            val current = GalaxySSILinkProtocol.serverLink(context, desktop, route)
            if (index >= 0 && current?.paired == true && current.fullDesktopExecutor &&
                current.desktopFingerprint == link.desktopFingerprint &&
                VoiceTaskRoute.desktop(context, call.context, desktop) == desktop) index else -1
        } catch (_: Exception) {
            call.checkpoint()
            -1
        } finally {
            busy.set(false)
        }
    }

    private fun displaySafe(value: Any?): Boolean = when (value) {
        is String -> value.none { it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' }
        is Map<*, *> -> value.values.all(::displaySafe)
        is Iterable<*> -> value.all(::displaySafe)
        else -> true
    }

    private fun rejected(uncertain: Boolean = false) = AgentNativeToolExecutionResult.failure(
        if (uncertain) "window_operation_uncertain" else "window_review_unavailable",
        if (uncertain) "Scroll may have happened. Do not repeat."
        else "Window review was declined or unavailable. Do not retry or use a different tool.")

    private fun <T> await(queue: ArrayBlockingQueue<T>, call: AgentNativeToolInvocation): T {
        repeat(300) {
            call.checkpoint()
            queue.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
        }
        error("Review expired")
    }

    private fun ask(host: MainActivity, call: AgentNativeToolInvocation, prompt: Int,
                    label: String = "", accept: Int = 0, image: DesktopControlScreenshot? = null,
                    choices: List<String> = emptyList(), expires: Long = Long.MAX_VALUE): Int {
        val result = ArrayBlockingQueue<Int>(1)
        val open = AtomicBoolean(true)
        var dialog: AlertDialog? = null
        fun valid() = open.get() && SystemClock.elapsedRealtime() < expires && !call.isCancellationRequested && !call.isTimedOut &&
            AppForegroundTracker.singleAgentHost() === host && !host.isFinishing && !host.isDestroyed &&
            !host.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            host.agentVoiceConversation?.canReviewWindow() == true &&
            host.agentTranscriptStore.activeConversation().id == call.context.conversationId
        fun decide(index: Int) { result.offer(if (valid()) index else -1) }
        main.post {
            if (!valid()) { result.offer(-1); return@post }
            val builder = AlertDialog.Builder(host).setTitle(prompt).setNegativeButton(android.R.string.cancel, null)
            if (choices.isNotEmpty()) builder.setAdapter(VoiceReviewChoices(host, choices)) { _, i -> decide(i) }
            else builder.setMessage(label).setPositiveButton(accept) { _, _ -> decide(0) }
            if (image != null) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(image.jpegBytes, 0, image.jpegBytes.size, options)
                if (options.outWidth !in 1..4096 || options.outHeight !in 1..4096 ||
                    options.outWidth * options.outHeight > 4_000_000) { result.offer(-1); return@post }
                val bitmap = BitmapFactory.decodeByteArray(image.jpegBytes, 0, image.jpegBytes.size)
                    ?: run { result.offer(-1); return@post }
                builder.setView(ImageView(host).apply { adjustViewBounds = true; setImageBitmap(bitmap) })
            }
            dialog = builder.create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { result.offer(-1) }
                show()
                val current = this
                main.post(object : Runnable {
                    override fun run() {
                        if (!current.isShowing) return
                        if (!valid()) current.dismiss() else main.postDelayed(this, 250)
                    }
                })
                getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
                listView?.filterTouchesWhenObscured = true
            }
        }
        return try { await(result, call) } finally {
            open.set(false)
            main.post { dialog?.dismiss() }
        }
    }

    private fun attach(context: Context, turn: String, image: DesktopControlScreenshot) {
        val dir = File(context.filesDir, "agent-link-outgoing-attachments-v2/window-review")
        dir.mkdirs()
        val file = File.createTempFile("window-", ".jpg", dir)
        file.writeBytes(image.jpegBytes)
        val uri = LocalAttachmentUris.forFile(context, file, file.name, "image/jpeg")
        val attachment = AgentInputAttachment("window:$turn", uri, file.name, "image/jpeg", file.length())
        AgentTurnAttachmentRegistry.put(turn, AgentTurnAttachmentRegistry.get(turn)
            .filterNot { it.id == attachment.id } + attachment)
    }
}

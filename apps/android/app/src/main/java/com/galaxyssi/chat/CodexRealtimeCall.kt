package com.galaxyssi.chat

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Chat and phone captions keep the same call owner while replacing a lost transport. */
internal class CodexRealtimeCall(
    private val activity: MainActivity,
    val conversation: String,
    private val meeting: MeetingCaptionsDialog,
    private val skydive: SkydiveSession? = null,
    private val onEnd: () -> Unit
) {
    // A peer's audio policy must not change when the user selects a different scene.
    private val chat = meeting.chat
    private val phone = meeting.phone
    private var phoneStream: Job? = null
    private val recovery = PhoneMeetingRecovery()
    private val phoneCaptions = PhoneMeetingCaptionWatchdog()
    private var captionChanges = 0L
    private val reconnect = Runnable { startPeer() }
    private var link: CodexVoiceLink? = null
    private var peer: WebView? = null
    private var tryVideo = skydive != null && chat
    private val video = skydive?.takeIf { chat }?.let { session ->
        SkydiveVideo(activity) { !ended && connected && videoAccepted && session.canShareScreen() }
    }
    private var videoAccepted = false
    private val videoRecovery = SkydiveVideoRecovery()
    private var retryVideo = false
    private val videoTimeout = Runnable { recoverVideo("timeout") }

    fun videoPermission(code: Int, result: Int, data: android.content.Intent?): Boolean =
        video?.permission(code, result, data) == true

    private fun recoverVideo(cause: String) {
        if (ended || connected || !tryVideo) return
        retryVideo = videoRecovery.retry(cause)
        android.util.Log.i("GalaxySSIVoice", "Skydive negotiation: cause=$cause retry_video=$retryVideo")
        if (!retryVideo) {
            video?.close()
            tryVideo = false
            RealtimeVoiceService.skydiveVideoStatus(activity, R.string.skydive_video_fallback)
        }
        finish(R.string.codex_voice_failed, transportLost = true)
    }
    private var lookup: Job? = null
    private var ended = false
    private var connected = false
    private var historyItems = 0
    private var historyStatus = 0
    private var muted = false
    private var ownsService = false
    private var chooser: AlertDialog? = null
    private var handoff: VoiceTaskHandoff? = null
    @Volatile private var readout: VoiceResultSpeech? = null
    private val timeout = Runnable { finish(R.string.codex_voice_timeout) }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (ended) return
            link?.heartbeat()
            activity.handler.postDelayed(this, 15_000)
        }
    }

    fun start() {
        if (!chat && !phone) return startPeer()
        ownsService = RealtimeVoiceService.acquire(activity, ::startPeer, phone) {
            finish()
            meeting.dismiss()
        }
        if (!ownsService) finish(R.string.codex_voice_failed)
    }

    fun returned() = handoff?.returned()

    // Ordinary meetings acquire a foreground microphone lease only on explicit minimization.
    fun prepareCaptionOverlay(title: Int, ready: () -> Unit): Boolean {
        if (ended || !connected) return false
        if (ownsService) {
            ready()
            return true
        }
        ownsService = RealtimeVoiceService.acquire(activity, {
            if (!ended && ownsService) {
                RealtimeVoiceService.markConnected(conversation)
                ready()
            }
        }, false, title) {
            finish()
            meeting.dismiss()
        }
        return ownsService
    }

    fun releaseCaptionOverlay() {
        if (chat || phone || !ownsService) return
        ownsService = false
        RealtimeVoiceService.release(activity)
    }

    private fun startPeer() {
        if (ended) return
        if (chat && recovery.target != null && ((activity.runtimePlaintextCleared && skydive?.inApp != true) ||
                activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED))
            return finish(R.string.codex_voice_failed)
        val attempt = recovery.generation
        activity.handler.postDelayed(timeout, 45_000)
        lookup = activity.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val targets = withContext(Dispatchers.IO) {
                runCatching {
                    val current = activity.agentTranscriptStore.activeConversation()
                    CodexVoiceLink.candidates(activity.applicationContext, conversation,
                        allowProject = chat && conversation == current.id && VoicePriorTask.allowed(current)) { message ->
                        activity.handler.post { if (attempt == recovery.generation) receive(message) }
                    }
                }.getOrDefault(emptyList())
            }
            if (ended || attempt != recovery.generation) return@launch
            if (recovery.target != null) {
                val previous = targets.singleOrNull { recovery.target == it.recoveryTarget() }
                return@launch if (previous == null) finish(R.string.codex_voice_offline) else connect(previous)
            }
            if (targets.isEmpty()) return@launch finish(R.string.codex_voice_offline)
            // candidates() already applies conversation preference, pairing, disclosure and readiness.
            if (targets.size == 1 || skydive != null) return@launch connect(targets.first())
            activity.handler.removeCallbacks(timeout)
            chooser = AlertDialog.Builder(activity).setTitle(R.string.voice_task_device)
                .setItems(targets.map { it.label }.toTypedArray()) { _, index -> connect(targets[index]) }
                .setOnCancelListener { finish() }.show()
        }
    }

    private fun CodexVoiceLink.recoveryTarget() = PhoneMeetingRecovery.Target(desktop, route, contact, fingerprint)

    private fun connect(target: CodexVoiceLink) {
        if (ended) return
        if (phone || tryVideo) recovery.pin(target.recoveryTarget())
        activity.handler.removeCallbacks(timeout)
        activity.handler.postDelayed(timeout, 45_000)
        link = target
        runCatching { createPeer() }.onFailure { finish(R.string.codex_voice_failed) }
    }

    fun timerResult(turn: String, result: AgentActionResult) = handoff?.timerResult(turn, result)
    fun taskPhase(turn: String, phase: AgentPhase) = handoff?.phase(turn, phase)
    fun taskEntries(entries: List<AgentTranscriptEntry>) = handoff?.entries(entries)
    internal fun askMail(review: VoiceMailReview): VoiceMailReview.Decision? {
        val owner = handoff ?: return VoiceMailReview.Decision.CALL_CHANGED
        if (!connected || ended || !chat) return VoiceMailReview.Decision.CALL_CHANGED
        return owner.askMail(review)
    }

    @Suppress("SetJavaScriptEnabled")
    private fun createPeer() {
        val view = WebView(activity)
        peer = view
        if (chat && skydive == null) {
            val client = PairedVoiceTaskClient(activity, conversation, requireNotNull(link))
            val speech = VoiceResultSpeech(activity, meeting, view) {
                connected && !ended && !activity.runtimePlaintextCleared && client.current() &&
                    activity.agentTranscriptStore.conversation(conversation)?.let { !it.privateMode && !it.trackingPaused } == true &&
                    !activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            }
            readout = speech
            handoff = VoiceTaskHandoff(activity, conversation, meeting, client, speech)
        } else if (chat && skydive != null) {
            skydive.prompt.announce = { notice ->
                readout?.close()
                val speech = VoiceResultSpeech(activity, meeting, view, noticeOnly = true) {
                    connected && !ended && peer === view && skydive.prompt.active &&
                        !activity.isFinishing && !activity.isDestroyed &&
                        activity.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false
                }
                readout = speech
                speech.announce(notice)
                val release: () -> Unit = {
                    if (readout === speech) {
                        readout = null
                        speech.close()
                    }
                }
                release
            }
        }
        view.settings.apply {
            javaScriptEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        val url = when {
            tryVideo -> CodexVoicePage.SKYDIVE
            phone -> CodexVoicePage.SPEAKERPHONE
            chat -> CodexVoicePage.URL
            else -> CodexVoicePage.MEETING
        }
        val screen = if (tryVideo) SkydiveFrames() else null
        view.webViewClient = object : CodexVoicePage(url) {
            override fun screenFrame(seq: Long) = screen?.take(seq)
            override fun readoutBytes(id: String) = readout?.take(id)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) view.post { if (view === peer) finish(R.string.codex_voice_failed) }
            }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                if (view === peer) finish(R.string.codex_voice_failed, transportLost = true)
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!phone && !ended && peer === view && request.origin.toString().trimEnd('/') == CodexVoicePage.ORIGIN &&
                    request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) &&
                    activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                else request.deny()
            }
        }
        view.addJavascriptInterface(Bridge(view, screen), "GalaxyVoice")
        view.isFocusable = false
        view.importantForAccessibility = WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (screen == null) meeting.attachPeer(view)
        else {
            // The minimized voice dialog is not attached to a window. Canvas capture needs a live render host.
            view.isClickable = false
            activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
        }
        view.loadUrl(url)
    }

    private fun captureSpeakerphone() {
        val view = peer ?: return
        val previous = phoneStream
        previous?.cancel()
        phoneStream = activity.voiceAssistantScope.launch(Dispatchers.Main) {
            previous?.join()
            val streamJob = coroutineContext[Job]
            var pendingSince: Long? = null
            var stalledSince: Long? = null
            var retryMs = 300L
            var nextReport = SystemClock.elapsedRealtime() + 15_000
            var changesAtReport = captionChanges
            var accepted = 0
            var voiced = 0
            var captured = 0
            fun current() = !ended && connected && !muted && peer === view &&
                phoneStream === streamJob && streamJob?.isActive == true
            while (current()) {
                try {
                    phoneCaptions.resetInput()
                    PhoneMeetingAudio.stream(activity) { pcm, signal, speech ->
                        if (!current()) return@stream
                        retryMs = 300L
                        val now = SystemClock.elapsedRealtime()
                        if (now >= nextReport) {
                            android.util.Log.i("GalaxySSIVoice", "Meeting input=$signal frames=$captured bridge=$accepted " +
                                "speech=$voiced captions=${captionChanges - changesAtReport}")
                            captured = 0
                            accepted = 0
                            voiced = 0
                            changesAtReport = captionChanges
                            nextReport = now + 15_000
                        }
                        if (pcm == null) {
                            stalledSince = null
                            phoneCaptions.resetInput()
                            meeting.phoneSignal(signal)
                            return@stream
                        }
                        // A busy or suspended WebView must not accumulate a queue of stale audio.
                        captured++
                        val since = stalledSince ?: pendingSince
                        if (since != null && now - since >= 5000) {
                            android.util.Log.i("GalaxySSIVoice", "Phone meeting restoring: audio bridge stalled")
                            finish(R.string.codex_voice_failed)
                            return@stream
                        }
                        if (pendingSince != null) return@stream
                        pendingSince = now
                        view.evaluateJavascript("phoneFrame(" + JSONObject.quote(pcm) + ")") { result ->
                            pendingSince = null
                            if (current()) {
                                if (result == "true") {
                                    stalledSince = null
                                    accepted++
                                    if (speech) voiced++
                                    if (phoneCaptions.shouldRecover(now, speech)) {
                                        android.util.Log.i("GalaxySSIVoice", "Phone meeting restoring: speech without captions " +
                                            "bridge=$accepted speech=$voiced")
                                        finish(R.string.codex_voice_failed)
                                        return@evaluateJavascript
                                    }
                                    meeting.phoneSignal(signal)
                                } else {
                                    if (stalledSince == null) stalledSince = now
                                    meeting.phoneSignal(PhoneMeetingAudio.Input.RESTORING)
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!current()) return@launch
                    if (failure is SecurityException ||
                        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                        return@launch finish(R.string.voice_call_permission)
                    // The dialer may invalidate AudioRecord while moving from earpiece to speaker.
                    android.util.Log.i("GalaxySSIVoice", "Reopening meeting microphone: " + failure.javaClass.simpleName)
                    meeting.phoneSignal(PhoneMeetingAudio.Input.RESTORING)
                    delay(retryMs)
                    retryMs = (retryMs * 2).coerceAtMost(4000L)
                }
            }
        }
    }

    private fun offer(view: WebView, sdp: String) {
        val target = link ?: return finish(R.string.codex_voice_failed)
        lookup = activity.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            // The last caption block may still be waiting for the journal's debounced write.
            historyItems = 0
            historyStatus = 0
            val saved = !chat || meeting.flushDialogue()
            val (history, owner) = if (chat) withContext(Dispatchers.IO) {
                val job = coroutineContext[Job]
                try {
                    val checked = mutableMapOf<String, Boolean>()
                    VoiceConversationHistory.snapshot(activity.agentTranscriptStore, conversation, includeMessage = { turn ->
                        checked.getOrPut(turn) {
                            checked.size < 16 && runCatching {
                                VoiceMessageContext.samePeer(AgentTurnReceipt.fileRow(activity, conversation, turn),
                                    target.desktop, target.route, target.contact, target.fingerprint)
                            }.getOrDefault(false)
                        }
                    }) {
                        job?.isActive == true
                    } to activity.agentTranscriptStore.conversation(conversation)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    android.util.Log.w("GalaxySSIVoice", "History read failed: " + failure.javaClass.simpleName)
                    null to null
                }
            } else null to null
            if (ended || peer !== view || link !== target) return@launch
            if (chat) {
                historyItems = history?.length() ?: 0
                historyStatus = when {
                    owner?.privateMode == true || owner?.trackingPaused == true -> R.string.voice_history_off
                    !saved || owner == null || (historyItems == 0 && owner.latestMessageEntryId.isNotBlank()) ->
                        R.string.voice_history_error
                    historyItems > 0 -> R.string.voice_history_unverified
                    else -> 0
                }
                android.util.Log.i("GalaxySSIVoice", "History prepared items=$historyItems saved=$saved")
            }
            val videoOffer = tryVideo && sdp.lineSequence().any { it.startsWith("m=video ") }
            if (videoOffer) activity.handler.postDelayed(videoTimeout, 18_000)
            if (!target.offer(sdp, !chat, phone = phone, skydive = skydive != null,
                    global = skydive?.global == true, video = videoOffer) {
                history?.takeIf {
                    !activity.runtimePlaintextCleared && activity.agentTranscriptStore.conversation(conversation)?.let { latest ->
                        latest.id == conversation && latest.status == AgentConversationStatus.ACTIVE &&
                            !latest.privateMode && !latest.trackingPaused
                    } == true
                }
            })
                finish(R.string.codex_voice_failed)
        }
    }

    private inner class Bridge(private val view: WebView, private val screen: SkydiveFrames?) {
        @JavascriptInterface fun event(name: String, value: String) {
            activity.handler.post {
                if (ended || peer !== view) return@post
                when (name) {
                    "readout_done", "readout_interrupted", "readout_failed", "readout_yielded", "readout_resumed" ->
                        readout?.event(value, name)
                    "captured" -> if (chat) activity.agentVoiceConversation?.communicationAudio?.onMediaCaptureStarted()
                    "capture_lost", "capture_restored" -> if (chat) {
                        meeting.microphoneRecovery(name == "capture_lost")
                        if (name == "capture_lost") handoff?.microphoneLost()
                    }
                    "offer" -> offer(view, value)
                    "screen_consumed" -> value.toLongOrNull()?.let { video?.consumed(it) }
                    "screen_drawn" -> value.toLongOrNull()?.let { screen?.live?.rendered(it) }
                    "screen_metrics" -> video?.metrics(value)
                    "screen_recovering" -> if (videoAccepted && connected) {
                        video?.sending(false)
                        android.util.Log.i("GalaxySSIVoice", "Skydive screen: replacing stalled outbound track")
                    }
                    "screen_sending" -> if (videoAccepted && connected) {
                        video?.sending(true)
                        android.util.Log.i("GalaxySSIVoice", "Skydive screen: outbound frames verified")
                    }
                    "screen_failed" -> video?.close(notify = true)
                    "connected" -> if (!connected) {
                        connected = true
                        skydive?.connected()
                        activity.handler.removeCallbacks(videoTimeout)
                        if (tryVideo) {
                            tryVideo = false
                            if (videoAccepted && screen != null) video?.connect(view, screen)
                            else video?.close(notify = true)
                        }
                        if (ownsService) RealtimeVoiceService.markConnected(conversation)
                        activity.handler.removeCallbacks(timeout)
                        if (phone) link?.startMeetingHeartbeat()
                        else if (skydive != null) link?.startSkydiveHeartbeat()
                        else activity.handler.postDelayed(heartbeat, 15_000)
                        meeting.connected(link, historyStatus)
                        // A first failed connection is not consent to keep retrying in the background.
                        if (chat) recovery.pin(requireNotNull(link).recoveryTarget())
                        if (phone || chat) {
                            recovery.connected(SystemClock.elapsedRealtime())
                            updateAudio()
                        }
                        handoff?.connected()
                    }
                    "meter" -> if (connected) meeting.recordUsage(value)
                    "input_pending", "spoken_input", "desktop_caption", "project_final", "mail_answer" ->
                        if (connected && chat && !meeting.microphoneOff && !meeting.restoringMicrophone) {
                            when (name) {
                                "input_pending" -> handoff?.pendingInput(value)
                                "spoken_input" -> handoff?.spokenInput(value)
                                "desktop_caption" -> handoff?.desktopCaption(value)
                                "project_final" -> handoff?.projectFinal(value)
                                "mail_answer" -> handoff?.mailAnswer(value)
                            }
                        }
                    "input", "output" -> if (connected && !muted && (chat || name == "input")) {
                        if (meeting.caption(value, reply = name == "output") && phone) {
                            captionChanges++
                            phoneCaptions.captionAdvanced()
                        }
                    }
                    "caption_preview" -> if (connected && !muted) {
                        if (meeting.captionPreview(value) && phone) {
                            captionChanges++
                            phoneCaptions.captionAdvanced()
                        }
                    }
                    "written" -> if (connected && !muted && chat) meeting.displayText(value)
                    "failed" -> {
                        if (tryVideo && !connected && !(video?.resumable == true &&
                                value in setOf("peer_lost", "channel_closed"))) return@post recoverVideo("peer_failed")
                        val cause = when (value) {
                            "event_error", "channel_closed", "peer_lost", "caption_stalled" -> value
                            else -> "media"
                        }
                        android.util.Log.i("GalaxySSIVoice", "Call ended: $cause")
                        finish(R.string.codex_voice_failed, transportLost = cause != "media")
                    }
                }
            }
        }
    }

    private fun receive(message: JSONObject) {
        if (ended) return
        when (message.optString("op")) {
            "skydive" -> {
                if (video?.awaitingPermission == true && message.optJSONObject("command")?.optString("action") != "stop") {
                    link?.skydiveResult(message.optString("request_id"), JSONObject().put("ok", false)
                        .put("error", "screen_permission_pending"))
                    return
                }
                val current = link ?: return
                if (connected && chat && !meeting.microphoneOff && !meeting.restoringMicrophone) {
                    val queue = video?.frames
                    queue?.live?.boost(SystemClock.elapsedRealtime())
                    skydive?.execute(message, video) { token, result ->
                        if (!ended && connected && link === current) {
                            if (video?.contextEnabled == true) result.put("screen_stats", video.stats())
                            current.skydiveResult(token, result) { queue != null && video?.sharing(queue) == true }
                        }
                    }
                }
            }
            "limits", "limits_denied" -> if (connected) meeting.receiveLimits(message)
            "task_proposal" -> if (connected && chat) handoff?.offer(message)
            "task_question", "task_question_closed" -> if (connected && chat) handoff?.clarification(message)
            "task_control" -> if (connected && chat) handoff?.control(message) { id, state ->
                if (!ended) link?.controlReceipt(id, state)
            }
            "display" -> if (connected && !muted && chat) {
                val token = message.optString("display_id")
                val text = message.opt("text") as? String ?: return
                if (!token.matches(Regex("[0-9a-f]{32}"))) return
                meeting.displayText(text) {
                    if (!ended && !muted) link?.displayed(token)
                }
            }
            "answer" -> {
                if (skydive != null && message.opt("skydive_v1") != true) return finish(R.string.skydive_update)
                if (skydive?.global == true && message.opt("skydive_phone_v1") != true) return finish(R.string.skydive_update)
                skydive?.systemControls = skydive?.global == true && message.opt("skydive_controls_v1") == true
                skydive?.callControls = skydive?.systemControls == true && message.opt("skydive_calls_v1") == true
                skydive?.samsungText = skydive?.callControls == true && message.opt("skydive_samsung_text_v1") == true
                skydive?.systemBack = skydive?.global == true && message.opt("skydive_back_v1") == true
                if (!chat && message.optString("mode") != "meeting")
                    return finish(R.string.meeting_update_desktop)
                val answer = message.optString("sdp")
                if (answer.length > 64000 || !answer.startsWith("v=0")) return finish(R.string.codex_voice_failed)
                videoAccepted = tryVideo && message.opt("skydive_video_v1") == true &&
                    answer.lineSequence().any { it.startsWith("m=video ") && !it.startsWith("m=video 0 ") }
                video?.contextEnabled = videoAccepted && message.opt("skydive_context_v1") == true
                skydive?.visualTaps = skydive?.global == true && video?.contextEnabled == true &&
                    message.opt("skydive_visual_tap_v1") == true
                skydive?.windowTaps = skydive?.global == true && android.os.Build.VERSION.SDK_INT >= 34 &&
                    message.opt("skydive_window_tap_v1") == true
                if (skydive != null) android.util.Log.i("GalaxySSIVoice",
                    "Skydive negotiated: video=$videoAccepted window_tap=${skydive.windowTaps}")
                if (chat) {
                    val accepted = message.optInt("history_items_v1", -1)
                    if (historyStatus == R.string.voice_history_unverified && accepted == historyItems)
                        historyStatus = R.string.voice_history_ready
                    android.util.Log.i("GalaxySSIVoice", "History accepted items=$accepted expected=$historyItems")
                }
                // Set the saved gain before the first remote track can start playback.
                val initial = if (chat) "muteVoice(${meeting.microphoneOff}, ${meeting.repliesMuted}, ${meeting.replyGain});" else ""
                peer?.evaluateJavascript(initial + "voiceAnswer(" + JSONObject.quote(answer) + ")", null)
            }
            "closed" -> {
                if (tryVideo && !connected && video?.resumable != true) return recoverVideo("closed")
                android.util.Log.i("GalaxySSIVoice", "Call ended: desktop_closed")
                finish(R.string.codex_voice_closed)
            }
            "error" -> {
                android.util.Log.i("GalaxySSIVoice", "Call ended: desktop_error")
                val reason = message.optString("reason")
                if (tryVideo && !connected && reason !in setOf("offline", "busy", "login"))
                    return recoverVideo(if (reason == "unsupported") "unsupported" else "unavailable")
                finish(when (reason) {
                    "busy" -> R.string.codex_voice_busy
                    "offline" -> R.string.codex_voice_offline
                    "login" -> R.string.codex_voice_login
                    "unsupported" -> R.string.codex_voice_unsupported
                    else -> R.string.codex_voice_failed
                }, transportLost = reason == "unavailable")
            }
        }
    }

    fun toggleMute() {
        if (ended || !connected) return
        meeting.toggleMicrophone()
    }

    fun updateAudio() {
        if (ended) return
        if (phone) muted = meeting.microphoneOff
        if (!connected) return
        if (meeting.microphoneOff) handoff?.clearSpokenInput()
        else if (meeting.repliesMuted || meeting.replyGain == 0) handoff?.outputSilenced()
        // Only meeting pause suspends captions. Chat input and playback are independent.
        muted = !chat && meeting.microphoneOff
        if (phone) {
            if (muted) phoneStream?.cancel()
            else if (phoneStream?.isActive != true) captureSpeakerphone()
        }
        if (meeting.repliesMuted || meeting.replyGain <= 0) readout?.stop(VoiceMailReview.Decision.OUTPUT_OFF)
        peer?.evaluateJavascript("muteVoice(${meeting.microphoneOff}, ${meeting.repliesMuted}, ${meeting.replyGain})", null)
    }

    fun finish(message: Int = 0, transportLost: Boolean = false) {
        if (ended) return
        val transient = message in setOf(R.string.codex_voice_closed, R.string.codex_voice_busy,
            R.string.codex_voice_offline, R.string.codex_voice_timeout)
        if (ownsService && (phone && (transient || message == R.string.codex_voice_failed) ||
                chat && (transient || transportLost))) {
            val wait = recovery.retry(SystemClock.elapsedRealtime())
            if (wait != null) {
                releasePeer(reconnecting = true)
                if (chat) meeting.reconnectingChat() else meeting.reconnectingPhone()
                activity.handler.removeCallbacks(reconnect)
                activity.handler.postDelayed(reconnect, wait)
                return
            }
        }
        ended = true
        activity.handler.removeCallbacks(reconnect)
        releasePeer()
        if (ownsService) {
            ownsService = false
            RealtimeVoiceService.release(activity)
        }
        meeting.disconnected(message)
        onEnd()
        if (message != 0) {
            if (skydive != null) activity.agentVoiceConversation?.skydiveStatus(activity.getText(message))
            else Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun releasePeer(reconnecting: Boolean = false) {
        activity.handler.removeCallbacks(videoTimeout)
        if (reconnecting && video != null && (video.resumable || retryVideo)) video.detach() else video?.close()
        videoAccepted = false
        tryVideo = reconnecting && (retryVideo || video?.resumable == true)
        retryVideo = false
        skydive?.prompt?.announce = null
        skydive?.disconnected()
        connected = false
        phoneStream?.cancel()
        activity.handler.removeCallbacks(timeout)
        activity.handler.removeCallbacks(heartbeat)
        lookup?.cancel()
        chooser?.dismiss()
        handoff?.close()
        handoff = null
        readout?.close()
        readout = null
        link?.close()
        link = null
        val oldPeer = peer
        peer = null
        oldPeer?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("GalaxyVoice")
            view.destroy()
        }
    }

}

/** Serve only the packaged document; never let a navigation or subresource reach the network. */
internal open class CodexVoicePage(private val pageUrl: String = URL) : WebViewClient() {
    protected open fun screenFrame(seq: Long): ByteArray? = null
    protected open fun readoutBytes(id: String): ByteArray? = null
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
        if (request.isForMainFrame && request.method == "GET" && request.url.toString() == pageUrl) {
            WebResourceResponse("text/html", "UTF-8", view.resources.openRawResource(R.raw.codex_realtime))
        } else if (!request.isForMainFrame && pageUrl == SKYDIVE && request.method == "GET" &&
            request.url.toString().startsWith("$ORIGIN/skydive-frame/")) {
            val bytes = request.url.lastPathSegment?.toLongOrNull()?.let(::screenFrame)
            if (bytes == null) WebResourceResponse("text/plain", "UTF-8", 404, "Not found", emptyMap(), null)
            else WebResourceResponse("image/jpeg", null, 200, "OK", mapOf("Cache-Control" to "no-store"),
                bytes.inputStream())
        } else if (!request.isForMainFrame && (pageUrl == URL || pageUrl == SKYDIVE) && request.method == "GET" &&
            request.url.toString().startsWith("$ORIGIN/readout/")) {
            val bytes = readoutBytes(request.url.toString().removePrefix("$ORIGIN/readout/"))
            if (bytes == null) WebResourceResponse("text/plain", "UTF-8", 404, "Not found", emptyMap(), null)
            else WebResourceResponse(if (bytes.size >= 4 && bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte())
                "audio/wav" else "audio/mpeg", null, 200, "OK", mapOf("Cache-Control" to "no-store"),
                bytes.inputStream())
        } else if (!request.isForMainFrame && request.method == "GET" && (pageUrl == URL || pageUrl == SKYDIVE) &&
            request.url.toString() in echoResources) {
            val name = requireNotNull(request.url.lastPathSegment)
            val wasm = name.endsWith(".wasm")
            WebResourceResponse(if (wasm) "application/wasm" else "text/javascript",
                if (wasm) null else "UTF-8", view.resources.assets.open("voice_aec/$name"))
        } else {
            WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
        }

    companion object {
        const val ORIGIN = "https://codex-voice.galaxyssi.invalid"
        const val URL = "$ORIGIN/call"
        const val SKYDIVE = "$ORIGIN/skydive"
        const val MEETING = "$ORIGIN/meeting"
        const val SPEAKERPHONE = "$ORIGIN/speakerphone"
        private val echoResources = setOf("index.js", "processor.js", "webrtc-audio-processing.wasm")
            .map { "$ORIGIN/voice_aec/$it" }.toSet()
    }
}

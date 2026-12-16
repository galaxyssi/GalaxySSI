package com.galaxyssi.chat

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Chat keeps a user-visible microphone service; meeting capture remains foreground-only. */
internal class CodexRealtimeCall(
    private val activity: MainActivity,
    val conversation: String,
    private val meeting: MeetingCaptionsDialog,
    private val onEnd: () -> Unit
) {
    // A peer's audio policy must not change when the user selects a different scene.
    private val chat = meeting.chat
    private var link: CodexVoiceLink? = null
    private var peer: WebView? = null
    private var lookup: Job? = null
    private var ended = false
    private var connected = false
    private var muted = false
    private var ownsService = false
    private var chooser: AlertDialog? = null
    private var handoff: VoiceTaskHandoff? = null
    @Volatile private var readout: VoiceResultSpeech? = null
    private val replyContext = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val timeout = Runnable { finish(R.string.codex_voice_timeout) }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (ended) return
            link?.heartbeat()
            activity.handler.postDelayed(this, 15_000)
        }
    }

    fun start() {
        if (!chat) return startPeer()
        ownsService = RealtimeVoiceService.acquire(activity, ::startPeer) {
            finish()
            meeting.dismiss()
        }
        if (!ownsService) finish(R.string.codex_voice_failed)
    }

    fun returned() = handoff?.returned()

    private fun startPeer() {
        if (ended) return
        activity.handler.postDelayed(timeout, 45_000)
        lookup = activity.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val targets = withContext(Dispatchers.IO) {
                runCatching {
                    val current = activity.agentTranscriptStore.activeConversation()
                    CodexVoiceLink.candidates(activity.applicationContext, conversation,
                        allowProject = chat && conversation == current.id && VoicePriorTask.allowed(current)) { message ->
                        activity.handler.post { receive(message) }
                    }
                }.getOrDefault(emptyList())
            }
            if (ended) return@launch
            if (targets.isEmpty()) return@launch finish(R.string.codex_voice_offline)
            if (targets.size == 1) return@launch connect(targets.single())
            activity.handler.removeCallbacks(timeout)
            chooser = AlertDialog.Builder(activity).setTitle(R.string.voice_task_device)
                .setItems(targets.map { it.label }.toTypedArray()) { _, index -> connect(targets[index]) }
                .setOnCancelListener { finish() }.show()
        }
    }

    private fun connect(target: CodexVoiceLink) {
        if (ended) return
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
        if (chat) {
            val client = PairedVoiceTaskClient(activity, conversation, requireNotNull(link))
            val speech = VoiceResultSpeech(activity, meeting, view) {
                connected && !ended && !activity.runtimePlaintextCleared && client.current() &&
                    activity.agentTranscriptStore.conversation(conversation)?.let { !it.privateMode && !it.trackingPaused } == true &&
                    !activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            }
            readout = speech
            handoff = VoiceTaskHandoff(activity, conversation, meeting, client, speech) { token, task, reply ->
                if (connected && !ended && peer === view && !activity.runtimePlaintextCleared && client.current()) {
                    val id = java.util.UUID.randomUUID().toString().replace("-", "")
                    replyContext[id] = JSONObject().put("task_id", token).put("task", task)
                        .put("reply", reply).toString()
                    // Only the opaque one-shot handle crosses the JavaScript source boundary.
                    view.evaluateJavascript("rememberDesktopReply('$id')") {
                        if (replyContext.remove(id) != null && !ended) contextFailed()
                    }
                }
            }
        }
        view.settings.apply {
            javaScriptEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        val url = if (chat) CodexVoicePage.URL else CodexVoicePage.MEETING
        view.webViewClient = object : CodexVoicePage(url) {
            override fun readoutBytes(id: String) = readout?.take(id)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) view.post { finish(R.string.codex_voice_failed) }
            }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                finish(R.string.codex_voice_failed)
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!ended && peer === view && request.origin.toString().trimEnd('/') == CodexVoicePage.ORIGIN &&
                    request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) &&
                    activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                else request.deny()
            }
        }
        view.addJavascriptInterface(Bridge(), "GalaxyVoice")
        view.isFocusable = false
        view.importantForAccessibility = WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        meeting.attachPeer(view)
        view.loadUrl(url)
    }

    private fun contextFailed() {
        if (chat && meeting.isShowing && !activity.runtimePlaintextCleared)
            Toast.makeText(activity, R.string.voice_reply_sync_failed, Toast.LENGTH_LONG).show()
    }

    private inner class Bridge {
        @JavascriptInterface fun takeDesktopReply(id: String): String? = replyContext.remove(id)

        @JavascriptInterface fun event(name: String, value: String) {
            activity.handler.post {
                if (ended) return@post
                when (name) {
                    "reply_context_failed" -> contextFailed()
                    "readout_done", "readout_interrupted", "readout_failed", "readout_yielded", "readout_resumed" ->
                        readout?.event(value, name)
                    "captured" -> if (chat) activity.agentVoiceConversation?.communicationAudio?.onMediaCaptureStarted()
                    "capture_lost", "capture_restored" -> if (chat) {
                        meeting.microphoneRecovery(name == "capture_lost")
                        if (name == "capture_lost") handoff?.microphoneLost()
                    }
                    "offer" -> if (link?.offer(value, !chat) {
                        VoiceConversationHistory.snapshot(activity.agentTranscriptStore, conversation)
                    } != true) finish(R.string.codex_voice_failed)
                    "connected" -> if (!connected) {
                        connected = true
                        if (ownsService) RealtimeVoiceService.markConnected(conversation)
                        activity.handler.removeCallbacks(timeout)
                        activity.handler.postDelayed(heartbeat, 15_000)
                        meeting.connected(link)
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
                    "input", "output" -> if (connected && !muted && (chat || name == "input"))
                        meeting.caption(value, reply = name == "output")
                    "written" -> if (connected && !muted && chat) meeting.displayText(value)
                    "failed" -> finish(R.string.codex_voice_failed)
                }
            }
        }
    }

    private fun receive(message: JSONObject) {
        if (ended) return
        when (message.optString("op")) {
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
                if (!chat && message.optString("mode") != "meeting")
                    return finish(R.string.meeting_update_desktop)
                val answer = message.optString("sdp")
                if (answer.length > 64000 || !answer.startsWith("v=0")) return finish(R.string.codex_voice_failed)
                // Set the saved gain before the first remote track can start playback.
                val initial = if (chat) "muteVoice(false, ${meeting.repliesMuted}, ${meeting.replyGain});" else ""
                peer?.evaluateJavascript(initial + "voiceAnswer(" + JSONObject.quote(answer) + ")", null)
            }
            "closed" -> finish(R.string.codex_voice_closed)
            "error" -> finish(when (message.optString("reason")) {
                "busy" -> R.string.codex_voice_busy
                "offline" -> R.string.codex_voice_offline
                "login" -> R.string.codex_voice_login
                "unsupported" -> R.string.codex_voice_unsupported
                else -> R.string.codex_voice_failed
            })
        }
    }

    fun toggleMute() {
        if (ended || !connected) return
        meeting.toggleMicrophone()
    }

    fun updateAudio() {
        if (ended || !connected) return
        if (meeting.microphoneOff) handoff?.clearSpokenInput()
        else if (meeting.repliesMuted || meeting.replyGain == 0) handoff?.outputSilenced()
        // Only meeting pause suspends captions. Chat input and playback are independent.
        muted = !chat && meeting.microphoneOff
        if (meeting.repliesMuted || meeting.replyGain <= 0) readout?.stop(VoiceMailReview.Decision.OUTPUT_OFF)
        peer?.evaluateJavascript("muteVoice(${meeting.microphoneOff}, ${meeting.repliesMuted}, ${meeting.replyGain})", null)
    }

    fun finish(message: Int = 0) {
        if (ended) return
        ended = true
        replyContext.clear()
        activity.handler.removeCallbacks(timeout)
        activity.handler.removeCallbacks(heartbeat)
        lookup?.cancel()
        chooser?.dismiss()
        handoff?.close()
        handoff = null
        readout?.close()
        readout = null
        link?.close()
        peer?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("GalaxyVoice")
            view.destroy()
        }
        peer = null
        if (ownsService) {
            ownsService = false
            RealtimeVoiceService.release(activity)
        }
        meeting.disconnected(message)
        onEnd()
        if (message != 0) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

}

/** Serve only the packaged document; never let a navigation or subresource reach the network. */
internal open class CodexVoicePage(private val pageUrl: String = URL) : WebViewClient() {
    protected open fun readoutBytes(id: String): ByteArray? = null
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
        if (request.isForMainFrame && request.method == "GET" && request.url.toString() == pageUrl) {
            WebResourceResponse("text/html", "UTF-8", view.resources.openRawResource(R.raw.codex_realtime))
        } else if (!request.isForMainFrame && pageUrl == URL && request.method == "GET" &&
            request.url.toString().startsWith("$ORIGIN/readout/")) {
            val bytes = readoutBytes(request.url.toString().removePrefix("$ORIGIN/readout/"))
            if (bytes == null) WebResourceResponse("text/plain", "UTF-8", 404, "Not found", emptyMap(), null)
            else WebResourceResponse("audio/wav", null, 200, "OK", mapOf("Cache-Control" to "no-store"),
                bytes.inputStream())
        } else if (!request.isForMainFrame && request.method == "GET" && pageUrl == URL &&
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
        const val MEETING = "$ORIGIN/meeting"
        private val echoResources = setOf("index.js", "processor.js", "webrtc-audio-processing.wasm")
            .map { "$ORIGIN/voice_aec/$it" }.toSet()
    }
}

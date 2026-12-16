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
                    CodexVoiceLink.candidates(activity.applicationContext, conversation) { message ->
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
        if (chat) handoff = VoiceTaskHandoff(activity, conversation, meeting,
            PairedVoiceTaskClient(activity, conversation, target))
        runCatching { createPeer() }.onFailure { finish(R.string.codex_voice_failed) }
    }

    fun taskPhase(turn: String, phase: AgentPhase) = handoff?.phase(turn, phase)
    fun taskEntries(entries: List<AgentTranscriptEntry>) = handoff?.entries(entries)

    @Suppress("SetJavaScriptEnabled")
    private fun createPeer() {
        val view = WebView(activity)
        peer = view
        view.settings.apply {
            javaScriptEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        val url = if (chat) CodexVoicePage.URL else CodexVoicePage.MEETING
        view.webViewClient = object : CodexVoicePage(url) {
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

    private inner class Bridge {
        @JavascriptInterface fun event(name: String, value: String) {
            activity.handler.post {
                if (ended) return@post
                when (name) {
                    "offer" -> if (link?.offer(value, !chat) != true) finish(R.string.codex_voice_failed)
                    "connected" -> if (!connected) {
                        connected = true
                        activity.handler.removeCallbacks(timeout)
                        activity.handler.postDelayed(heartbeat, 15_000)
                        meeting.connected()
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
            "task_proposal" -> if (connected && chat) handoff?.offer(message)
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
                peer?.evaluateJavascript("voiceAnswer(" + JSONObject.quote(answer) + ")", null)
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
        // Only meeting pause suspends captions. Chat input and playback are independent.
        muted = !chat && meeting.microphoneOff
        peer?.evaluateJavascript("muteVoice(${meeting.microphoneOff}, ${meeting.repliesMuted})", null)
    }

    fun finish(message: Int = 0) {
        if (ended) return
        ended = true
        activity.handler.removeCallbacks(timeout)
        activity.handler.removeCallbacks(heartbeat)
        lookup?.cancel()
        chooser?.dismiss()
        handoff?.close()
        handoff = null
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
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
        if (request.isForMainFrame && request.method == "GET" && request.url.toString() == pageUrl) {
            WebResourceResponse("text/html", "UTF-8", view.resources.openRawResource(R.raw.codex_realtime))
        } else {
            WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
        }

    companion object {
        const val ORIGIN = "https://codex-voice.galaxyssi.invalid"
        const val URL = "$ORIGIN/call"
        const val MEETING = "$ORIGIN/meeting"
    }
}

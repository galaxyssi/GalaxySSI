package com.galaxyssi.chat

import android.Manifest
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
import com.galaxyssi.chat.ui.AgentVoicePanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A foreground-only WebRTC peer. The embedded page is packaged locally and cannot navigate. */
internal class CodexRealtimeCall(
    private val activity: MainActivity,
    private val panel: AgentVoicePanel,
    val conversation: String,
    private val meeting: MeetingCaptionsDialog? = null,
    private val onEnd: () -> Unit
) {
    private var link: CodexVoiceLink? = null
    private var peer: WebView? = null
    private var lookup: Job? = null
    private var ended = false
    private var connected = false
    private var muted = false
    private val timeout = Runnable { finish(R.string.codex_voice_timeout) }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (ended) return
            link?.heartbeat()
            activity.handler.postDelayed(this, 15_000)
        }
    }

    fun start() {
        panel.status.setText(R.string.codex_voice_connecting)
        panel.transcript.text = ""
        panel.setMuted(false)
        panel.microphone.isEnabled = false
        activity.handler.postDelayed(timeout, 45_000)
        lookup = activity.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val target = withContext(Dispatchers.IO) {
                runCatching {
                    CodexVoiceLink.resolve(activity.applicationContext, conversation) { message ->
                        activity.handler.post { receive(message) }
                    }
                }.getOrNull()
            }
            if (ended) return@launch
            if (target == null) return@launch finish(R.string.codex_voice_offline)
            link = target
            runCatching { createPeer() }.onFailure { finish(R.string.codex_voice_failed) }
        }
    }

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
        val url = if (meeting == null) CodexVoicePage.URL else CodexVoicePage.MEETING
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
        if (meeting != null) meeting.attachPeer(view) else panel.addView(view, 1, 1)
        view.loadUrl(url)
    }

    private inner class Bridge {
        @JavascriptInterface fun event(name: String, value: String) {
            activity.handler.post {
                if (ended) return@post
                when (name) {
                    "offer" -> if (link?.offer(value, meeting != null) != true) finish(R.string.codex_voice_failed)
                    "connected" -> if (!connected) {
                        connected = true
                        activity.handler.removeCallbacks(timeout)
                        activity.handler.postDelayed(heartbeat, 15_000)
                        panel.microphone.isEnabled = true
                        panel.status.setText(R.string.codex_voice_listening)
                        meeting?.connected()
                    }
                    "level" -> if (connected && !muted)
                        panel.waveform.pushAmplitude(value.toIntOrNull()?.coerceIn(0, 32767) ?: 0)
                    "caption" -> if (connected && !muted) meeting?.caption(value)
                    "input", "output" -> if (connected && meeting == null) panel.transcript.text = value
                    "speaking" -> if (!muted) panel.transcript.text = ""
                    "failed" -> finish(R.string.codex_voice_failed)
                }
            }
        }
    }

    private fun receive(message: JSONObject) {
        if (ended) return
        when (message.optString("op")) {
            "answer" -> {
                if (meeting != null && message.optString("mode") != "meeting")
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
        muted = !muted
        peer?.evaluateJavascript("muteVoice($muted)", null)
        panel.setMuted(muted)
        panel.status.setText(if (muted) R.string.voice_call_muted else R.string.codex_voice_listening)
    }

    fun finish(message: Int = 0) {
        if (ended) return
        ended = true
        activity.handler.removeCallbacks(timeout)
        activity.handler.removeCallbacks(heartbeat)
        lookup?.cancel()
        link?.close()
        peer?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("GalaxyVoice")
            view.destroy()
        }
        peer = null
        meeting?.disconnected(message)
        panel.setMuted(false)
        panel.microphone.isEnabled = true
        panel.waveform.reset()
        panel.transcript.text = ""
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

package com.galaxyssi.chat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

internal data class RemoteVoiceTarget(
    val peer: CodexVoiceLink.Companion.PairedTarget, val thread: String, val dot: String,
    val privateChat: Boolean = false
) {
    val kind get() = when (thread) { DOT -> "dot"; "new" -> "new"; else -> "thread" }
}

/** An inline, foreground-only voice peer. It never owns a Codex thread writer. */
internal class RemoteCodexVoice(
    private val host: Activity,
    private val ui: RemoteCodexViews,
    private val target: () -> RemoteVoiceTarget?,
    private val rows: () -> List<CodexEntry>,
    private val submit: (String) -> RemoteCodexTurn?,
    private val changed: () -> Unit,
) {
    companion object { const val PERMISSION = 6385 }

    private val main = Handler(Looper.getMainLooper())
    private var pendingPermission: RemoteVoiceTarget? = null
    private var owner: RemoteVoiceTarget? = null
    private var peer: WebView? = null
    private var link: CodexVoiceLink? = null
    private var connected = false
    private var muted = false
    private var silent = false
    private var intent = RemoteVoiceIntent()
    private var waiting: String? = null
    private var active: RemoteCodexTurn? = null
    private var activeToken = ""
    private var dotReply: RemoteVoiceDotReply? = null
    private val line = ui.text("", 13).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.START
        setPadding(ui.dp(12), 0, 0, 0)
    }
    val inCall get() = owner != null
    val button = ui.action(R.drawable.ic_voice_call_wave, R.string.remote_codex_voice) {
        if (!inCall) start()
    }.apply {
        setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        setColorFilter(host.getColor(R.color.text_primary))
    }
    private val mic = ui.action(R.drawable.ic_voice_call_mic, R.string.meeting_mic_disable) {
        muted = !muted
        if (muted) intent.clear()
        audio()
    }
    private val speaker = ui.action(R.drawable.ic_voice_call_speaker, R.string.meeting_sound_disable) {
        silent = !silent
        audio()
    }
    val strip = ui.row().apply {
        visibility = View.GONE
        setPadding(ui.dp(12), 0, ui.dp(12), 0)
        addView(line, LinearLayout.LayoutParams(0, -2, 1f))
        addView(mic)
        addView(speaker)
        addView(ui.action(R.drawable.ic_voice_call_end, R.string.voice_call_end) { stop() }.apply {
            setColorFilter(host.getColor(R.color.surface_bg))
            background = ui.box(R.color.composer_send_icon, 24)
        })
    }

    private fun ImageView.glyph(icon: Int, label: Int) {
        setImageResource(icon)
        contentDescription = host.getString(label)
        tooltipText = contentDescription
    }

    private fun audio() {
        if (muted) mic.glyph(R.drawable.ic_voice_call_mic_off, R.string.meeting_mic_enable)
        else mic.glyph(R.drawable.ic_voice_call_mic, R.string.meeting_mic_disable)
        if (silent) speaker.glyph(R.drawable.ic_voice_call_speaker_off, R.string.meeting_sound_enable)
        else speaker.glyph(R.drawable.ic_voice_call_speaker, R.string.meeting_sound_disable)
        line.setText(if (muted) R.string.meeting_mic_off else R.string.voice_call_listening)
        peer?.evaluateJavascript("muteVoice($muted,$silent,100)", null)
    }

    private fun toast(message: Int) = Toast.makeText(host, message, Toast.LENGTH_LONG).show()
    private fun allowed() = host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun start() {
        val destination = target() ?: return toast(R.string.remote_codex_voice_wait)
        if (!allowed()) {
            pendingPermission = destination
            host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION)
            return
        }
        if (RealtimeVoiceService.conversation.value != null || CodexVoiceLink.inUse)
            return toast(R.string.codex_voice_busy)
        owner = destination
        intent = RemoteVoiceIntent()
        changed()
        mic.visibility = View.GONE
        speaker.visibility = View.GONE
        strip.visibility = View.VISIBLE
        line.setText(R.string.remote_codex_voice_connecting)
        try {
            open(destination)
        } catch (_: Exception) {
            stop(R.string.codex_voice_failed)
        }
    }

    fun permissionResult() {
        val destination = pendingPermission ?: return
        pendingPermission = null
        if (destination == target() && owner == null) {
            if (allowed()) start() else toast(R.string.voice_call_permission)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(destination: RemoteVoiceTarget) {
        val view = WebView(host)
        peer = view
        val history = remoteVoiceHistory(rows())
        val connection = CodexVoiceLink.composer(destination.peer, destination.kind, destination.privateChat) { event ->
            main.post { if (live(view)) receive(view, event, history.length()) }
        }
        link = connection
        view.settings.apply {
            javaScriptEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        view.webViewClient = object : CodexVoicePage() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (peer === view) stop(R.string.codex_voice_failed)
                return true
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) main.post { if (peer === view) stop(R.string.codex_voice_failed) }
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (peer === view && owner == target() && allowed() &&
                    request.origin.toString().trimEnd('/') == CodexVoicePage.ORIGIN &&
                    request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)))
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                else request.deny()
            }
        }
        view.addJavascriptInterface(object {
            @JavascriptInterface fun event(name: String, value: String) {
                main.post {
                    if (!live(view)) return@post
                    when (name) {
                        "offer" -> if (!connection.offer(value) { history }) stop(R.string.codex_voice_busy)
                        "connected" -> if (!connected) {
                            connected = true
                            mic.visibility = View.VISIBLE
                            speaker.visibility = View.VISIBLE
                            audio()
                            main.post(pulse)
                        }
                        "failed" -> stop(R.string.codex_voice_failed)
                        "input_pending", "capture_lost" -> intent.clear()
                        "spoken_input" -> if (connected && !muted) intent.beginSpeech()
                        "desktop_caption", "project_final" -> if (connected && !muted)
                            intent.caption(value, SystemClock.elapsedRealtime())
                        "input", "output" -> if (connected && (name == "output" || !muted)) {
                            val parts = runCatching { JSONArray(value) }.getOrNull() ?: return@post
                            val text = parts.optString(0)
                            if (text.isNotBlank()) line.text = text.takeLast(256)
                        }
                    }
                }
            }
        }, "GalaxyVoice")
        view.isFocusable = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        strip.addView(view, 1, 1)
        view.loadUrl(CodexVoicePage.URL)
        main.postDelayed({ if (peer === view && !connected) stop(R.string.codex_voice_timeout) }, 55000)
    }

    private fun live(view: WebView): Boolean {
        if (view !== peer) return false
        if (owner == target() && !host.isFinishing && !host.isDestroyed) return true
        stop()
        return false
    }

    private val pulse = object : Runnable {
        override fun run() {
            val current = link ?: return
            if (!current.paired(host) || target() != owner) return stop(R.string.codex_voice_offline)
            current.heartbeat()
            // Renew observation of a long turn, never resubmit the command.
            if (active != null) current.composerProgress(activeToken, "submitted")
            main.postDelayed(this, 15000)
        }
    }

    private fun receive(view: WebView, event: JSONObject, count: Int) {
        when (event.optString("op")) {
            "answer" -> {
                if (event.optString("composer_v1") != owner?.kind) return stop(R.string.remote_codex_voice_upgrade)
                val sdp = event.optString("sdp")
                if (sdp.length > 64000 || !sdp.startsWith("v=0")) return stop(R.string.codex_voice_failed)
                if (event.optInt("history_items_v1", -1) != count) return stop(R.string.voice_history_error)
                view.evaluateJavascript("voiceAnswer(" + JSONObject.quote(sdp) + ")", null)
            }
            "composer_submit" -> {
                val token = event.optString("proposal_id")
                if (!intent.register(token)) return
                if (!connected || muted || waiting != null || active != null)
                    return reject(token)
                waiting = token
                match(view, token, event.optString("utterance"), SystemClock.elapsedRealtime() + 6000)
            }
            "closed" -> stop(R.string.codex_voice_closed)
            "error" -> stop(when (event.optString("reason")) {
                "login" -> R.string.codex_voice_login
                "busy" -> R.string.codex_voice_busy
                "offline" -> R.string.codex_voice_offline
                "unsupported" -> R.string.codex_voice_unsupported
                else -> R.string.codex_voice_failed
            })
        }
    }

    private fun reject(token: String) {
        if (waiting == token) waiting = null
        link?.composerProgress(token, "not_sent")
        line.setText(R.string.remote_codex_voice_unmatched)
    }

    private fun match(view: WebView, token: String, quote: String, deadline: Long) {
        if (!live(view) || token != waiting) return
        val now = SystemClock.elapsedRealtime()
        if (muted || now >= deadline || quote.isBlank() || quote.length > 16000) return reject(token)
        val prompt = intent.take(quote, now)
        if (prompt == null) {
            main.postDelayed({ match(view, token, quote, deadline) }, 150)
            return
        }
        val before = rows()
        val turn = submit(prompt) ?: return reject(token)
        waiting = null
        active = turn
        activeToken = token
        if (owner?.thread == DOT) dotReply = RemoteVoiceDotReply(prompt, before)
        link?.composerProgress(token, "submitted")
    }

    fun created(thread: String) {
        if (owner?.kind == "new") owner = owner?.copy(thread = thread)
        if (pendingPermission?.kind == "new") pendingPermission = pendingPermission?.copy(thread = thread)
    }

    fun progress(turn: RemoteCodexTurn, op: String) {
        if (turn !== active || owner != target()) return
        when (op) {
            "done" -> finishTurn(turn.reply)
            "steered" -> {
                link?.composerProgress(activeToken, "submitted")
                active = null
            }
            "error", "unknown" -> finishTurn("")
            "dot_sent" -> main.postDelayed({ if (turn === active) finishTurn("") }, 180000)
        }
    }

    fun dotSnapshot() {
        if (owner != target()) return
        dotReply?.observe(rows(), SystemClock.elapsedRealtime())?.let(::finishTurn)
    }

    private fun finishTurn(text: String) {
        val reply = text.take(6000).trimEnd { it.isHighSurrogate() }
        if (reply.isBlank()) link?.composerProgress(activeToken, "unknown")
        else link?.composerProgress(activeToken, "answered", reply)
        active = null
        dotReply = null
    }

    fun stop(error: Int = 0) {
        pendingPermission = null
        owner = null
        connected = false
        muted = false
        silent = false
        intent.clear()
        active = null
        waiting = null
        dotReply = null
        main.removeCallbacksAndMessages(null)
        link?.close()
        link = null
        val old = peer
        peer = null
        if (old != null) {
            strip.removeView(old)
            old.removeJavascriptInterface("GalaxyVoice")
            old.destroy()
        }
        strip.visibility = View.GONE
        line.text = ""
        changed()
        if (error != 0) toast(error)
    }
}

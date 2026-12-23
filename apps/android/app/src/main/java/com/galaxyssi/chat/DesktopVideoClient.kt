package com.galaxyssi.chat

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

internal data class DesktopVideoBinding(
    val desktopId: String, val authorization: String, val session: String,
    val rate: Int, val id: String = UUID.randomUUID().toString(), val systemAudio: Boolean = false
) {
    fun matches(source: String, payload: JSONObject): Boolean =
        source == desktopId && payload.optString("stream_id") == id &&
            payload.optString("authorization_id") == authorization &&
            payload.optString("desktop_session_id") == session

    fun message(op: String, sdp: String = ""): JSONObject = JSONObject()
        .put("type", DesktopVideoSignal.TYPE).put("op", op).put("stream_id", id)
        .put("authorization_id", authorization).put("desktop_session_id", session)
        .put("sent_at", System.currentTimeMillis())
        .apply {
            if (op == "offer") {
                put("sdp", sdp).put("fps", rate)
                if (systemAudio) put("system_audio", true)
            }
        }
}

internal object DesktopVideoSignal {
    const val TYPE = "desktop_video_v1"
    private val listeners = ConcurrentHashMap<String, (String, String, JSONObject) -> Unit>()

    fun listen(id: String, listener: (String, String, JSONObject) -> Unit) { listeners[id] = listener }
    fun forget(id: String) { listeners.remove(id) }
    fun receive(desktop: String, route: String, payload: JSONObject) {
        listeners[payload.optString("stream_id")]?.invoke(desktop, route, payload)
    }
}

/** Owns one receive-only peer for the foreground remote display. No input is sent over RTC. */
internal class DesktopVideoClient(
    private val screen: DesktopRemoteScreenView,
    private val desktop: String,
    private val worker: Executor,
    private val changed: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var nextAttempt = 0L
    private var view: WebView? = null
    private var port: WebMessagePort? = null
    private var dimensions: Pair<Int, Int>? = null
    @Volatile private var route = ""
    @Volatile private var binding: DesktopVideoBinding? = null
    @Volatile var playing = false
        private set
    val displaySize get() = dimensions.takeIf { playing }
    var fps: Int? = null
        private set
    var systemAudio = false
        private set

    fun toggleSound() {
        systemAudio = !systemAudio
        nextAttempt = 0
        close()
        changed()
    }

    fun leave() {
        systemAudio = false
        close()
    }

    private val timeout = Runnable { fail() }
    private val heartbeat = object : Runnable {
        override fun run() {
            val current = binding ?: return
            send(current, "keep")
            handler.postDelayed(this, 5_000L)
        }
    }

    fun reconcile(state: DesktopRemoteControlSnapshot, rate: Int) {
        val auth = state.currentAuthorization
        if (!state.authorized || auth == null || !auth.supportsVideo ||
            rate <= DesktopScreenshotStreamPolicy.LEGACY_FPS ||
            auth.desktopSessionId.isBlank() || auth.desktopSessionExpiresAt <= System.currentTimeMillis() ||
            DesktopRemoteControl.SCREENSHOT !in auth.allowedTools) {
            leave()
            return
        }
        if (!auth.supportsSystemAudio) systemAudio = false
        val current = binding
        if (current?.session == auth.desktopSessionId && current.authorization == auth.authorizationId &&
            current.rate == rate && current.systemAudio == systemAudio) return
        close()
        if (SystemClock.elapsedRealtime() < nextAttempt) return
        val new = DesktopVideoBinding(desktop, auth.authorizationId, auth.desktopSessionId, rate,
            systemAudio = systemAudio)
        binding = new
        DesktopVideoSignal.listen(new.id) { source, senderRoute, payload ->
            handler.post {
                if (binding == new && senderRoute == route && new.matches(source, payload)) {
                    when (payload.optString("op")) {
                        "answer" -> if (dimensions == null) answer(payload)
                        "ended" -> fail()
                    }
                }
            }
        }
        handler.postDelayed(timeout, 20_000)
        try { open(new) } catch (_: Exception) { fail() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun open(current: DesktopVideoBinding) {
        val page = WebView(screen.context)
        view = page
        page.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        page.isFocusable = false
        page.importantForAccessibility = WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        page.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (binding == current) fail()
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (binding != current || url != ORIGIN || port != null) return
                val ports = page.createWebMessageChannel()
                port = ports[0]
                ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        if (binding != current) return
                        val data = runCatching { JSONObject(message.data.orEmpty()) }.getOrNull() ?: return
                        when (data.optString("type")) {
                            "offer" -> send(current, "offer", data.optString("sdp"))
                            "playing" -> {
                                val size = dimensions ?: return
                                handler.removeCallbacks(timeout)
                                handler.postDelayed(timeout, 10_000)
                                playing = true
                                screen.showVideo(size)
                                DesktopRemoteControl.prepareSurfaceChange(desktop)
                                handler.post(heartbeat)
                                changed()
                            }
                            "stats" -> if (playing) {
                                handler.removeCallbacks(timeout)
                                handler.postDelayed(timeout, 10_000)
                                fps = data.optInt("fps").coerceIn(0, 120)
                                if (BuildConfig.DEBUG) android.util.Log.d("GalaxySSIDisplay",
                                    "fps=$fps decoded=${data.optInt("decoded")} width=${data.optInt("width")}" +
                                        " height=${data.optInt("height")} lost=${data.optInt("lost")}")
                                changed()
                            }
                            "audioUnavailable" -> if (systemAudio) fail()
                            "ended" -> fail()
                        }
                    }
                })
                page.postWebMessage(WebMessage(if (current.systemAudio) "init-audio" else "init",
                    arrayOf(ports[1])), Uri.parse(ORIGIN))
            }
        }
        screen.attachVideo(page)
        val html = screen.context.assets.open("remote-display.html").bufferedReader().use { it.readText() }
        page.loadDataWithBaseURL(ORIGIN, html, "text/html", "utf-8", null)
    }

    private fun answer(payload: JSONObject) {
        val w = payload.optInt("width")
        val h = payload.optInt("height")
        val sdp = payload.optString("sdp")
        if (w !in 1..65535 || h !in 1..65535 || sdp.length !in 1..32768 || port == null) return fail()
        dimensions = w to h
        try { port?.postMessage(WebMessage(sdp)) } catch (_: Exception) { fail() }
    }

    private fun send(current: DesktopVideoBinding, op: String, sdp: String = "") {
        val context = screen.context.applicationContext
        val expectedRoute = route
        worker.execute {
            if (op != "stop" && binding != current) return@execute
            val sent = runCatching {
                val link = GalaxySSILinkProtocol.serverLink(context, desktop) ?: return@runCatching false
                if (!link.paired || !link.fullDesktopExecutor ||
                    (expectedRoute.isNotBlank() && link.routes.clientRouteId != expectedRoute)) return@runCatching false
                if (op == "offer") {
                    if (binding != current || sdp.length !in 1..32768) return@runCatching false
                    route = link.routes.clientRouteId
                }
                GalaxySSIMqttClient.publishDesktopControlPayload(desktop, current.message(op, sdp),
                    durable = false, clientRouteId = link.routes.clientRouteId, transient = true)
            }.getOrDefault(false)
            if (!sent && op == "offer") handler.post { if (binding == current) fail() }
        }
    }

    private fun fail() {
        nextAttempt = if (systemAudio) 0 else SystemClock.elapsedRealtime() + 30_000
        if (systemAudio) android.widget.Toast.makeText(screen.context, R.string.desktop_remote_sound_unavailable,
            android.widget.Toast.LENGTH_SHORT).show()
        leave()
        changed()
    }

    fun close() {
        val current = binding ?: return
        binding = null
        DesktopVideoSignal.forget(current.id)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(heartbeat)
        if (route.isNotBlank()) send(current, "stop")
        route = ""
        playing = false
        fps = null
        dimensions = null
        runCatching { port?.close() }
        port = null
        view?.let { screen.detachVideo(it); it.destroy() }
        view = null
    }

    private companion object {
        const val ORIGIN = "https://remote.galaxyssi.invalid/"
    }
}

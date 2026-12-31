package com.galaxyssi.chat

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One reader, one in-flight frame. A delayed fetch cannot read a newer image. */
internal class SkydiveFrames {
    val live = SkydiveLiveFrame()
    private var sequence = 0L
    private var data: ByteArray? = null
    private var pending = false
    private var closed = false

    @Synchronized fun ready() = !closed && !pending
    @Synchronized fun offer(bytes: ByteArray): Long? {
        if (!ready()) return null
        pending = true
        data = bytes
        return ++sequence
    }
    @Synchronized fun take(id: Long): ByteArray? {
        if (closed || !pending || id != sequence) return null
        return data.also { data = null }
    }
    @Synchronized fun consumed(id: Long) {
        if (id == sequence && data == null) pending = false
    }
    @Synchronized fun close() {
        live.close()
        closed = true
        data = null
    }

    companion object {
        fun size(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1.0, 1280.0 / maxOf(width, height, 1))
            fun even(length: Int) = (length * scale).toInt().coerceAtLeast(2) and -2
            return even(width) to even(height)
        }
    }
}

/** One fresh video offer before falling back. Never request projection again on a live audio call. */
internal class SkydiveVideoRecovery {
    private var attempted = false

    fun retry(cause: String): Boolean {
        if (attempted || cause == "unsupported") return false
        attempted = true
        return true
    }
}

/** One projection for one call. Each negotiated peer gets a private, disposable frame queue. */
internal class SkydiveStream {
    enum class Binding { REQUEST, WAIT, RESUME, OFF }
    @Volatile var frames: SkydiveFrames? = null
        private set
    private var state = Binding.REQUEST
    val awaiting get() = state == Binding.WAIT
    val resumable get() = awaiting || state == Binding.RESUME
    val closed get() = state == Binding.OFF

    fun bind(queue: SkydiveFrames): Binding {
        check(frames == null)
        if (closed) queue.close() else frames = queue
        return state.also { if (it == Binding.REQUEST) state = Binding.WAIT }
    }

    fun grant() {
        check(awaiting)
        state = Binding.RESUME
    }

    fun detach() {
        val old = frames
        frames = null
        old?.close()
    }

    fun close() {
        state = Binding.OFF
        detach()
    }
}

internal class SkydiveVideo(private val host: MainActivity, private val canShare: suspend () -> Boolean) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var visibilityRevision = 0L
    @Volatile private var verified = false
    private var fpsTenths = -1
    private var rtt = -1
    private var measuredAt = 0L
    @Volatile var visible = true
        private set
    @Volatile var contextEnabled = false
    fun visibility(shown: Boolean) {
        visibilityRevision++
        visible = shown
        frames?.live?.reset()
    }

    fun sending(value: Boolean) {
        verified = value && frames != null && active.get() === this
        if (!verified) {
            frames?.live?.reset()
            measuredAt = 0
        }
    }

    fun metrics(raw: String) {
        if (!verified) return
        val pair = raw.split(',')
        if (pair.size != 2) return
        val fps = pair[0].toIntOrNull()?.takeIf { it in 0..600 } ?: return
        val delay = pair[1].toIntOrNull()?.takeIf { it in -1..60000 } ?: return
        fpsTenths = fps
        rtt = delay
        measuredAt = SystemClock.elapsedRealtime()
    }

    fun stats(): JSONObject {
        val state = when {
            stream.closed -> "off"
            !visible -> "hidden"
            !verified -> "pending"
            else -> "sending"
        }
        val result = JSONObject().put("state", state)
        if (state == "sending" && measuredAt != 0L && SystemClock.elapsedRealtime() - measuredAt in 0..3500) {
            result.put("fps_x10", fpsTenths)
            if (rtt >= 0) result.put("rtt_ms", rtt)
        }
        return result
    }

    fun diagnostics(): String? {
        val data = stats()
        if (!data.has("fps_x10")) return null
        val fps = data.getInt("fps_x10") / 10.0
        val latency = if (data.has("rtt_ms")) " · RTT " + data.getInt("rtt_ms") + " ms" else ""
        return "H.264 · $fps FPS$latency"
    }

    fun sharing(queue: SkydiveFrames) = contextEnabled && verified && visible &&
        active.get() === this && frames === queue

    suspend fun sample(queue: SkydiveFrames): SkydiveLiveFrame.Sample? {
        val since = SystemClock.elapsedRealtime()
        queue.live.request(since)
        // Only a frame actually drawn on the WebRTC canvas after the UI settled qualifies.
        repeat(20) {
            if (!sharing(queue)) return null
            queue.live.fresh(since, SystemClock.elapsedRealtime())?.let { return it }
            delay(16)
        }
        return null
    }

    val request = nextRequest.getAndUpdate { if (it >= 59999) 40000 else it + 1 }
    private val stream = SkydiveStream()
    private var view: WebView? = null
    val frames get() = stream.frames
    val awaitingPermission get() = stream.awaiting
    val resumable get() = stream.resumable
    private val stalled = Runnable { close(notify = true) }
    private val reconnectExpired = Runnable { close(notify = true) }

    fun connect(peer: WebView, queue: SkydiveFrames) {
        host.handler.removeCallbacks(reconnectExpired)
        view = peer
        when (stream.bind(queue)) {
            SkydiveStream.Binding.OFF -> {
                peer.evaluateJavascript("stopSkydiveVideo()", null)
                view = null
                return
            }
            SkydiveStream.Binding.WAIT -> return
            SkydiveStream.Binding.RESUME -> {
                if (active.get() !== this) return close(notify = true)
                host.handler.postDelayed(stalled, 12_000)
                return
            }
            SkydiveStream.Binding.REQUEST -> Unit
        }
        scope.launch {
            if (!canShare() || active.get() != null || !host.hasWindowFocus() || view !== peer || frames !== queue)
                return@launch close(notify = true)
            runCatching {
                val manager = host.getSystemService(MediaProjectionManager::class.java)
                host.startActivityForResult(manager.createScreenCaptureIntent(), request)
            }.onFailure { close(notify = true) }
        }
    }

    fun permission(code: Int, result: Int, data: Intent?): Boolean {
        if (!awaitingPermission || code != request) return false
        if (result != Activity.RESULT_OK || data == null || !active.compareAndSet(null, this)) {
            close(notify = true)
            return true
        }
        stream.grant()
        runCatching {
            host.startForegroundService(Intent(host, SkydiveProjectionService::class.java)
                .putExtra("request", request).putExtra("consent", data))
            if (view != null) host.handler.postDelayed(stalled, 12_000)
        }.onFailure { close(notify = true) }
        return true
    }

    fun detach() {
        sending(false)
        contextEnabled = false
        if (view == null) return
        view = null
        stream.detach()
        host.handler.removeCallbacks(stalled)
        // A missing peer never extends the lifetime of a detached projection on repeated retries.
        host.handler.postDelayed(reconnectExpired, 30_000)
    }

    fun deliver(queue: SkydiveFrames, bytes: ByteArray, captured: Long) {
        val revision = visibilityRevision
        val seq = queue.offer(bytes) ?: return
        scope.launch {
            if (frames !== queue || active.get() !== this@SkydiveVideo) return@launch
            if (!visible || !canShare() || revision != visibilityRevision ||
                frames !== queue || active.get() !== this@SkydiveVideo || view == null ||
                SystemClock.elapsedRealtime() - captured !in 0L..500L) {
                queue.take(seq)
                queue.consumed(seq)
                return@launch
            }
            host.handler.removeCallbacks(stalled)
            host.handler.postDelayed(stalled, 8_000)
            if (contextEnabled) queue.live.offered(seq, captured, bytes)
            view?.evaluateJavascript("skydiveFrame(" + seq + ")", null)
        }
    }

    fun consumed(seq: Long) {
        val queue = frames ?: return
        queue.consumed(seq)
        if (queue.ready()) host.handler.removeCallbacks(stalled)
    }

    fun close(notify: Boolean = false) {
        if (stream.closed) return
        scope.cancel()
        sending(false)
        contextEnabled = false
        stream.close()
        host.handler.removeCallbacks(stalled)
        host.handler.removeCallbacks(reconnectExpired)
        if (active.compareAndSet(this, null)) host.stopService(Intent(host, SkydiveProjectionService::class.java))
        if (notify && !host.isDestroyed) {
            view?.evaluateJavascript("stopSkydiveVideo()", null)
            RealtimeVoiceService.skydiveVideoStatus(host, R.string.skydive_video_off)
        }
        view = null
    }

    companion object {
        private val nextRequest = AtomicInteger(40000)
        private val active = AtomicReference<SkydiveVideo?>()
        fun owner(request: Int) = active.get()?.takeIf { it.request == request }
    }
}

package com.galaxyssi.chat

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One reader, one in-flight frame. A delayed fetch cannot read a newer image. */
internal class SkydiveFrames {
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

internal class SkydiveVideo(private val host: MainActivity, private val canShare: () -> Boolean) {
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
        if (active.get() != null || !host.hasWindowFocus() || !canShare())
            return close(notify = true)
        runCatching {
            val manager = host.getSystemService(MediaProjectionManager::class.java)
            host.startActivityForResult(manager.createScreenCaptureIntent(), request)
        }.onFailure { close(notify = true) }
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
        if (view == null) return
        view = null
        stream.detach()
        host.handler.removeCallbacks(stalled)
        // A missing peer never extends the lifetime of a detached projection on repeated retries.
        host.handler.postDelayed(reconnectExpired, 30_000)
    }

    fun deliver(queue: SkydiveFrames, bytes: ByteArray) {
        val seq = queue.offer(bytes) ?: return
        host.handler.post {
            if (frames !== queue || active.get() !== this) return@post
            if (!canShare()) {
                queue.take(seq)
                queue.consumed(seq)
                return@post
            }
            host.handler.removeCallbacks(stalled)
            host.handler.postDelayed(stalled, 8_000)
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

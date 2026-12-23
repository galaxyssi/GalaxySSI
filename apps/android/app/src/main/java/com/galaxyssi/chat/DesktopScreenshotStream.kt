package com.galaxyssi.chat

import java.util.concurrent.ScheduledFuture

internal const val DESKTOP_SCREENSHOT_STREAM_MAX_FPS = 30

internal object DesktopScreenshotStreamPolicy {
    const val LEGACY_FPS = 3
    const val TASK_PREFIX = "desktop-stream-"
    // The first signed capture can be much slower than a warm round trip.
    const val FRAME_TTL_MS = 20_000L
    val rates = listOf(0, 1, 2, 3, 5, 10, 15, 20, 24, DESKTOP_SCREENSHOT_STREAM_MAX_FPS)

    fun normalizeFps(fps: Int): Int? = fps.takeIf { it in 1..DESKTOP_SCREENSHOT_STREAM_MAX_FPS }

    fun peerLimit(advertised: Int): Int = normalizeFps(advertised) ?: LEGACY_FPS
}

/** Owned by the stream lock. A new session or resume gets a fresh window. */
internal class DesktopScreenshotStream(val fps: Int, val sessionId: String) {
    var future: ScheduledFuture<*>? = null
    val active: Boolean get() = future?.let { !it.isDone && !it.isCancelled } == true

    private val period = 1_000_000_000L / requireNotNull(DesktopScreenshotStreamPolicy.normalizeFps(fps))
    // Leave at least one of Desktop's four executor slots available for input.
    private val maxCapacity = if (fps > DesktopScreenshotStreamPolicy.LEGACY_FPS) 3 else 1
    private var capacity = 1
    private var lastRequestAt = 0L
    private var retryAt = 0L
    private val pending = mutableMapOf<String, DesktopControlPendingRequest>()
    private var deadline: Long? = null

    // Include publish time in the frame period. Never issue a burst to catch up.
    fun nextDelayNanos(start: Long, end: Long): Long {
        val next = (deadline ?: start) + period
        val due = if (next <= end) maxOf(end, start + period) else next
        deadline = due
        return due - end
    }

    fun hasCapacity(now: Long): Boolean {
        if (pending.values.removeAll { it.expiresAt <= now }) capacity = 1
        if (now < retryAt) return false
        if (pending.size < capacity) return true
        // Allow one replacement observation on loss, without invalidating
        // the first response if it is still on its way.
        return maxCapacity > 1 && pending.size == 1 && now - lastRequestAt >= 5_000L
    }

    fun offer(request: DesktopControlPendingRequest, now: Long): Boolean {
        if (!request.streamFrame || request.desktopSessionId != sessionId ||
            request.expiresAt <= now || !hasCapacity(now)) return false
        pending[request.actionId] = request
        lastRequestAt = now
        return true
    }

    fun frameReceived(request: DesktopControlPendingRequest, now: Long) {
        retryAt = 0L
        val elapsed = now - (request.expiresAt - DesktopScreenshotStreamPolicy.FRAME_TTL_MS)
        capacity = if (elapsed in 0L..250L) maxCapacity else 1
    }

    // A transient rejection of one observation must not discard other in-flight frames.
    fun awaitingOtherFrame(error: String, now: Long): Boolean {
        if (error !in DesktopRemoteStreamRecovery.retryableErrors || pending.values.none { it.expiresAt > now }) {
            return false
        }
        capacity = 1
        retryAt = now + 500L
        return true
    }

    fun lookup(id: String, now: Long): DesktopControlPendingRequest? =
        pending[id]?.takeIf { it.expiresAt > now }

    fun remove(request: DesktopControlPendingRequest): Boolean =
        pending.remove(request.actionId, request)

    fun cancel() {
        future?.cancel(false)
        future = null
        pending.clear()
    }
}

package com.galaxyssi.chat

import java.util.concurrent.ScheduledFuture

internal const val DESKTOP_SCREENSHOT_STREAM_MAX_FPS = 30

internal object DesktopScreenshotStreamPolicy {
    const val LEGACY_FPS = 3
    const val TASK_PREFIX = "desktop-stream-"
    const val FRAME_TTL_MS = 5_000L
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
    private val capacity = if (fps > DesktopScreenshotStreamPolicy.LEGACY_FPS) 3 else 1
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
        pending.values.removeAll { it.expiresAt <= now }
        return pending.size < capacity
    }

    fun offer(request: DesktopControlPendingRequest, now: Long): Boolean {
        if (!request.streamFrame || request.desktopSessionId != sessionId ||
            request.expiresAt <= now || !hasCapacity(now)) return false
        pending[request.actionId] = request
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

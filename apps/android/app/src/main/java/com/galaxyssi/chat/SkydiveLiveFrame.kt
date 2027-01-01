package com.galaxyssi.chat

/** Each negotiated peer owns one short-lived sample, never a screen history. */
internal class SkydiveLiveFrame {
    data class Sample(val id: Long, val captured: Long, val jpeg: ByteArray)

    private var drawn: Sample? = null
    private var pending: Sample? = null
    private var activeUntil = 0L
    private var next = 0L
    private var signature: Int? = null
    private var requestedAt: Long? = null
    private var closed = false

    @Synchronized fun boost(now: Long) {
        if (closed) return
        activeUntil = now + 2400
        next = minOf(next, now)
    }

    @Synchronized fun due(now: Long): Boolean {
        if (drawn?.let { now - it.captured > 500 } == true) drawn = null
        return !closed && now >= next
    }

    @Synchronized fun request(now: Long) {
        if (closed) return
        boost(now)
        requestedAt = now
    }

    // Static surfaces may stop producing buffers. Refresh the reader once, not the projection.
    @Synchronized fun needsRefresh(now: Long): Boolean {
        val since = requestedAt ?: return false
        if (now - since < 120) return false
        requestedAt = null
        return now - since < 300 && fresh(since, now) == null
    }

    @Synchronized fun sampled(now: Long, pixels: Int) {
        if (closed) return
        if (pixels != signature) boost(now)
        signature = pixels
        next = now + if (now < activeUntil) 67 else 500
    }

    @Synchronized fun offered(id: Long, captured: Long, bytes: ByteArray) {
        if (!closed) pending = Sample(id, captured, bytes)
    }

    @Synchronized fun rendered(id: Long) {
        val sample = pending?.takeIf { it.id == id } ?: return
        drawn = sample
        pending = null
    }

    @Synchronized fun fresh(since: Long, now: Long): Sample? =
        drawn?.takeIf { it.captured >= since && now - it.captured in 0L..500L }

    @Synchronized fun reset() {
        requestedAt = null
        pending = null
        drawn = null
        signature = null
        next = 0
    }

    @Synchronized fun close() {
        closed = true
        reset()
    }
}

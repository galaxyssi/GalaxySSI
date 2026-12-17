package com.galaxyssi.chat

/** A transient failure may replace the transport, never the destination or the meeting. */
internal class PhoneMeetingRecovery {
    data class Target(val desktop: String, val route: String, val contact: String, val fingerprint: String)

    var target: Target? = null
        private set
    var generation = 0L
        private set
    private var delayMs = 1000L
    private var connectedAt: Long? = null

    fun pin(peer: Target) {
        check(target == null || peer == target)
        target = peer
    }

    fun connected(now: Long) { connectedAt = now }

    fun retry(now: Long): Long? {
        if (target == null) return null
        generation++
        if (connectedAt?.let { now - it >= 15000 } == true) delayMs = 1000L
        connectedAt = null
        val wait = delayMs
        delayMs = (delayMs * 2).coerceAtMost(15000L)
        return wait
    }
}

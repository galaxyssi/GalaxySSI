package com.galaxyssi.chat

/** A request for one computer must not suppress another computer's first refresh. */
internal class ConnectorRefreshWindow {
    private data class Sent(val statusAt: Long, val manifestAt: Long?)
    private val requests = mutableMapOf<String, Sent>()

    @Synchronized
    fun begin(route: String, now: Long, manifest: Boolean, force: Boolean, bypass: Boolean): Boolean {
        requests.entries.removeAll { now - it.value.statusAt >= 15_000L }
        val previous = requests[route]
        if (!bypass && previous != null) {
            if (force) {
                if (previous.manifestAt != null && now - previous.manifestAt < 15_000L) return false
            } else if (now - previous.statusAt < 5_000L) return false
        }
        requests[route] = Sent(now, if (manifest) now else previous?.manifestAt)
        return true
    }

    @Synchronized
    fun failed(route: String, startedAt: Long) {
        if (requests[route]?.statusAt == startedAt) requests.remove(route)
    }
}

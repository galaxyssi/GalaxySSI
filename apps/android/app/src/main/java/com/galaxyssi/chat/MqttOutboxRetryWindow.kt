package com.galaxyssi.chat

/** Receipt credit, not PUBACK credit: broker acceptance does not free the receiver. */
internal class MqttOutboxRetryWindow(
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val capacity: Int = 8,
    private val receiptWindowMillis: Long = 30_000L
) {
    private data class Entry(val route: String, val until: Long)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun acquire(route: String, messageId: String, chunk: Boolean = false, streaming: Boolean = false): Long {
        val now = clock()
        entries.entries.removeAll { it.value.until <= now }
        entries[messageId]?.let { return (it.until - now).coerceAtLeast(1) }
        val lane = entries.values.filter { it.route == route }
        // Another packet may be acknowledged soon. Do not park fresh work for its full timeout.
        val credits = if (streaming) capacity * 2 else capacity
        val limit = if (chunk) (credits - 1).coerceAtLeast(1) else credits
        if (lane.size >= limit) return (lane.minOf { it.until } - now).coerceIn(1, 1_000)
        entries[messageId] = Entry(route, now + receiptWindowMillis)
        return 0L
    }

    @Synchronized fun shorten(messageId: String, delayMillis: Long) {
        val entry = entries[messageId] ?: return
        entries[messageId] = entry.copy(until = minOf(entry.until, clock() + delayMillis))
    }

    @Synchronized fun release(messageId: String) { entries.remove(messageId) }
}

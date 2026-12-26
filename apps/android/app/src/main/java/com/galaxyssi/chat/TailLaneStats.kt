package com.galaxyssi.chat

/** Updated under the lane lock. Count each confirmed byte once, even with overlapping writes. */
internal class TailLaneStats {
    @Volatile var slow = false
        private set
    var rate = 0L
        private set
    private var last = -1L
    private var latency = 0L
    private var bytes = 0L
    private var start = 0L

    fun record(sent: Long, at: Long, size: Int) {
        if (last < 0 || sent - last > 30_000) {
            rate = 0
            latency = 0
            slow = false
            bytes = 0
        }
        if (bytes == 0L) start = maxOf(sent, last)
        last = at
        bytes += size
        val elapsed = at - sent
        latency = if (latency == 0L) elapsed else (latency * 3 + elapsed) / 4
        if (elapsed > 3000) slow = true else if (elapsed < 1200) slow = false
        if (at - start >= 250) {
            val sample = bytes * 1000 / (at - start)
            rate = if (rate == 0L) sample else (rate * 3 + sample) / 4
            bytes = 0
        }
    }

    // Let a recovered lane prove itself with one block. Never park more behind a stalled write.
    fun cost(pendingBytes: Int, oldestMs: Long): Long? {
        if (pendingBytes == 0) return if (slow) 1500L else 0L
        if (slow || oldestMs >= 1500) return null
        val drain = pendingBytes * 1000L / (if (rate > 0) rate else 128 * 1024L)
        return 1L + drain + maxOf(oldestMs, latency)
    }
}

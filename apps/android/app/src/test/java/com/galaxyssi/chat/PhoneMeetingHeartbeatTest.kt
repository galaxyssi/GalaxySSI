package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class PhoneMeetingHeartbeatTest {
    private val events = ArrayDeque<Pair<Long, () -> Unit>>()
    private val packets = mutableListOf<Pair<Long, Boolean>>()
    private var sent = true
    private fun create(receipts: Boolean = true) = PhoneMeetingHeartbeat(receipts,
        { ms, tick -> events.addLast(ms to tick) },
        { seq, alternate -> packets.add(seq to alternate); sent })

    private fun next(ms: Long) {
        val event = events.removeFirst()
        assertEquals(ms, event.first)
        event.second()
    }

    @Test fun bridgeReceiptNotBrokerAckRestoresNormalCadence() {
        val pulse = create()
        pulse.start()
        pulse.start()
        pulse.acknowledge(999)
        next(3000)
        assertEquals(listOf(1L to false, 2L to true), packets)
        pulse.acknowledge(1)
        next(3000)
        assertEquals(3L to false, packets.last())
        pulse.acknowledge(3)
        next(3000)
        next(12000)
        assertEquals(4L to false, packets.last())
        pulse.close()
        next(3000)
        assertTrue(events.isEmpty())
    }

    @Test fun lossBeyondOldTimeoutKeepsProbingUntilStopped() {
        val pulse = create()
        pulse.start()
        repeat(25) { next(3000) }
        assertEquals(13, packets.count { it.second })
        assertEquals(26, packets.distinctBy { it.first }.size)
        pulse.close()
        next(3000)
        assertEquals(26, packets.size)
        assertTrue(events.isEmpty())
    }

    @Test fun legacyDesktopRetriesLocalFailureWithoutRequiringAnAck() {
        sent = false
        val pulse = create(false)
        pulse.start()
        sent = true
        next(3000)
        assertEquals(2L to true, packets.last())
        next(3000)
        pulse.close()
        next(12000)
        assertEquals(2, packets.size)
    }
}

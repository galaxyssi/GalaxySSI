package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopScreenshotStreamTest {
    private fun request(id: String, expires: Long = 5_000L) = DesktopControlPendingRequest(
        id, "desktop", "desktop.screenshot", "session", "request", "input", expires, true
    )

    @Test fun clockIncludesWorkAndDoesNotReplayMissedIntervals() {
        val stream = DesktopScreenshotStream(30, "session")
        var start = 0L
        repeat(30) {
            val end = start + 8_000_000L
            start = end + stream.nextDelayNanos(start, end)
        }
        assertEquals(999_999_990L, start)
        val late = start + 500_000_000L
        assertEquals(33_333_333L, stream.nextDelayNanos(late, late))
        assertEquals(0L, stream.nextDelayNanos(late + 33_333_333L, late + 250_000_000L))
        assertEquals(33_333_333L, stream.nextDelayNanos(late + 250_000_000L, late + 250_000_000L))
    }

    @Test fun slowPeerBoundsInFlightAndLostRepliesExpire() {
        val stream = DesktopScreenshotStream(30, "session")
        repeat(3) { assertTrue(stream.offer(request("frame$it"), 0L)) }
        assertFalse(stream.offer(request("extra"), 100L))
        assertTrue(stream.remove(request("frame1")))
        assertFalse(stream.remove(request("frame1")))
        assertTrue(stream.offer(request("fresh", 8_000L), 200L))
        assertNull(stream.lookup("frame2", 5_000L))
        assertTrue(stream.hasCapacity(5_000L))
        assertEquals("fresh", stream.lookup("fresh", 5_000L)?.actionId)
        stream.cancel()
        assertNull(stream.lookup("fresh", 5_001L))
        assertFalse(stream.remove(request("fresh", 8_000L)))
    }

    @Test fun rejectsForeignSessionsAndDoesNotPipelineLegacyRequests() {
        val stream = DesktopScreenshotStream(3, "session")
        assertFalse(stream.offer(request("foreign").copy(desktopSessionId = "other"), 0L))
        assertFalse(stream.offer(request("still").copy(streamFrame = false), 0L))
        assertTrue(stream.offer(request("first"), 0L))
        assertFalse(stream.offer(request("second"), 333L))
    }
}

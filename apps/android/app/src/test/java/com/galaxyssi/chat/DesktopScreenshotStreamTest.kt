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
        stream.frameReceived(request("initial", DesktopScreenshotStreamPolicy.FRAME_TTL_MS), 60L)
        repeat(3) { assertTrue(stream.offer(request("frame$it"), 0L)) }
        assertFalse(stream.offer(request("extra"), 100L))
        assertTrue(stream.remove(request("frame1")))
        assertFalse(stream.remove(request("frame1")))
        assertTrue(stream.offer(request("fresh", 8_000L), 200L))
        assertNull(stream.lookup("frame2", 5_000L))
        assertFalse(stream.hasCapacity(5_000L))
        assertEquals("fresh", stream.lookup("fresh", 5_000L)?.actionId)
        assertTrue(stream.hasCapacity(5_200L))
        stream.cancel()
        assertNull(stream.lookup("fresh", 5_001L))
        assertFalse(stream.remove(request("fresh", 8_000L)))
    }

    @Test fun lateFirstCaptureStillAppliesAndOnlyFastRepliesOpenThePipeline() {
        val stream = DesktopScreenshotStream(30, "session")
        val ttl = DesktopScreenshotStreamPolicy.FRAME_TTL_MS
        val first = request("first", ttl)
        assertTrue(stream.offer(first, 0L))
        assertFalse(stream.hasCapacity(100L))
        val next = request("retry", ttl + 5_000L)
        assertTrue(stream.offer(next, 5_000L))
        assertFalse(stream.hasCapacity(8_900L))
        assertEquals(first, stream.lookup("first", 8_900L))
        assertTrue(stream.remove(first))
        stream.frameReceived(first, 8_900L)
        assertFalse(stream.hasCapacity(8_901L))
        assertTrue(stream.remove(next))
        val warm = request("warm", ttl + 9_000L)
        assertTrue(stream.offer(warm, 9_000L))
        assertTrue(stream.remove(warm))
        stream.frameReceived(warm, 9_040L)
        repeat(3) { assertTrue(stream.offer(request("p$it", ttl + 9_050L), 9_050L)) }
        assertFalse(stream.hasCapacity(9_080L))
        assertTrue(stream.hasCapacity(ttl + 9_050L))
        assertTrue(stream.offer(request("cold", 2 * ttl + 10_000L), ttl + 10_000L))
        assertFalse(stream.hasCapacity(ttl + 10_001L))
    }

    @Test fun aBusyReplyDoesNotInvalidateAnotherFrameOrRetryAnAuthenticationFailure() {
        val stream = DesktopScreenshotStream(30, "session")
        val pending = request("pending", DesktopScreenshotStreamPolicy.FRAME_TTL_MS)
        assertTrue(stream.offer(pending, 0L))
        assertTrue(stream.offer(request("busy", 25_000L), 5_000L))
        assertTrue(stream.remove(request("busy", 25_000L)))
        assertFalse(stream.awaitingOtherFrame("desktop_action_receipt_unverified", 5_010L))
        assertTrue(stream.awaitingOtherFrame("desktop_control_busy", 5_010L))
        assertEquals(pending, stream.lookup("pending", 5_100L))
        assertTrue(stream.remove(pending))
        assertFalse(stream.hasCapacity(5_110L))
        stream.frameReceived(pending, 5_120L)
        assertTrue(stream.hasCapacity(5_121L))
        assertFalse(stream.awaitingOtherFrame("message_expired", 5_130L))
    }

    @Test fun rejectsForeignSessionsAndDoesNotPipelineLegacyRequests() {
        val stream = DesktopScreenshotStream(3, "session")
        assertFalse(stream.offer(request("foreign").copy(desktopSessionId = "other"), 0L))
        assertFalse(stream.offer(request("still").copy(streamFrame = false), 0L))
        assertTrue(stream.offer(request("first"), 0L))
        assertFalse(stream.offer(request("second"), 333L))
    }
}

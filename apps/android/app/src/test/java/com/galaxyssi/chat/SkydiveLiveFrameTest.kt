package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveLiveFrameTest {
    private val stream = SkydiveLiveFrame()

    @Test fun drawnFramesMustPostdateTheCheckAndExpireImmediatelyOnStop() {
        stream.offered(1, 100, byteArrayOf(1))
        stream.rendered(9)
        assertNull(stream.fresh(99, 110))
        stream.rendered(1)
        assertNull(stream.fresh(101, 110))
        assertEquals(1L, stream.fresh(100, 130)?.id)
        assertNull(stream.fresh(99, 601))
        stream.close()
        stream.offered(2, 630, byteArrayOf(2))
        stream.rendered(2)
        assertNull(stream.fresh(600, 650))
    }

    @Test fun rotationAndReconnectDiscardOldImagesAndLateAcks() {
        stream.offered(1, 80, byteArrayOf(1))
        stream.reset()
        stream.rendered(1)
        assertNull(stream.fresh(0, 100))
        val queue = SkydiveFrames()
        queue.live.offered(1, 80, byteArrayOf(1))
        queue.live.rendered(1)
        queue.close()
        assertNull(queue.live.fresh(0, 100))
    }

    @Test fun staticScreensSlowDownAndActionsWakeTheProducer() {
        stream.sampled(0, 2)
        assertFalse(stream.due(66))
        assertTrue(stream.due(67))
        stream.sampled(2800, 2)
        assertFalse(stream.due(3000))
        stream.request(3010)
        assertTrue(stream.due(3010))
        stream.sampled(3010, 2)
        assertTrue(stream.due(3077))
        stream.sampled(6000, 3)
        assertTrue(stream.due(6067))
    }

    @Test fun staticReadRefreshesOnceAndFreshFramesAvoidTheRefresh() {
        stream.request(100)
        assertFalse(stream.needsRefresh(219))
        assertTrue(stream.needsRefresh(221))
        assertFalse(stream.needsRefresh(250))
        stream.request(300)
        stream.offered(2, 340, byteArrayOf(2))
        stream.rendered(2)
        assertFalse(stream.needsRefresh(450))
        stream.request(500)
        stream.reset()
        assertFalse(stream.needsRefresh(625))
    }
}

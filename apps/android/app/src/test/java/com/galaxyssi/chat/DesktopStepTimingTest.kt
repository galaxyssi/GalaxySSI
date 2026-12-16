package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopStepTimingTest {
    @Test fun ackAndRetriesNeverInflateTheRoundTrip() {
        val clock = DesktopStepClock(4000)
        clock.publishing(4020)
        clock.publishing(4090)
        clock.acknowledged(4380)
        val peer = JSONObject().put("service_ms", 250).put("admission_ms", 30)
            .put("ingress_ms", 10)
            .put("publish_ms", 900).put("broker_ms", 900).put("private", "not evidence")
        val timing = requireNotNull(clock.finish(500, peer))
        assertEquals(20L, timing.firstPublishMs)
        assertEquals(380L, timing.brokerMs)
        assertEquals(10L, timing.ingressMs)
        assertEquals(220L, timing.otherMs(500))
        val row = JSONObject()
        DesktopStepReceipt.add(row, "key", AgentDesktopRemoteNativeTools.FILE_SEARCH,
            DesktopStepReceipt.Event.RETURNED, 500, "proof", 500, timing)
        assertEquals(timing, DesktopStepReceipt.read(row).single().timing)
        assertFalse(row.toString().contains("private"))
    }

    @Test fun invalidPeerTimesAndAbsentClocksStayUnknown() {
        val clock = DesktopStepClock(100)
        assertNull(clock.finish(9, null))
        clock.publishing(105)
        val invalid = JSONObject().put("service_ms", 8).put("admission_ms", 2)
        val partial = requireNotNull(clock.finish(10, invalid))
        assertNull(partial.otherMs(10))
        assertNull(partial.admissionMs)
        assertNull(partial.brokerMs)
        assertNull(clock.finish(10, invalid.put("service_ms", "1"))?.serviceMs)
        assertNull(clock.finish(10, invalid.put("service_ms", 1))?.admissionMs)
        assertEquals(0L, clock.finish(10, invalid.put("service_ms", 5))?.otherMs(10))
    }
}

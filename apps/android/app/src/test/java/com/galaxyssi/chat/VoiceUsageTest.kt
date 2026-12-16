package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceUsageTest {
    @Test fun transcriptionDoesNotInflateRealtimeTotals() {
        val meter = VoiceUsage()
        meter.accept("[false,24,32,3,7,27,39,null]")
        meter.accept("[false,10,null,0,2,10,2,null]")
        meter.accept("[true,55,null,0,null,55,45,null]")
        meter.accept("[true,null,null,null,null,null,null,1930]")
        val restored = requireNotNull(VoiceUsage.decode(meter.encode(12345)))
        assertEquals(12345L, restored.durationMs)
        assertEquals(34L, restored.reported(false, 0))
        assertEquals(32L, restored.reported(false, 1))
        assertEquals(3L, restored.reported(false, 2))
        assertEquals(9L, restored.reported(false, 3))
        assertEquals(55L, restored.reported(true, 0))
        assertEquals(1930L, restored.reported(true, 6))
        assertNull(restored.reported(true, 1))
    }

    @Test fun malformedSamplesNeverBecomeMeasuredZeros() {
        val meter = VoiceUsage()
        meter.accept("[123,1,2,3,4,5,6,7]")
        meter.accept("not valid")
        meter.accept("[false,\"9\",-1,0,0.1,9999999999,null,null]")
        assertNull(meter.reported(false, 0))
        assertNull(meter.reported(false, 1))
        assertEquals(0L, meter.reported(false, 2))
        assertNull(meter.reported(false, 3))
        assertNull(meter.reported(false, 4))
        assertNull(VoiceUsage.decode("{}"))
    }
}

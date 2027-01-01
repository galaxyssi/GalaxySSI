package com.galaxyssi.chat

import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkydiveCapturePacerTest {
    private var clock = 0L
    private val pacer = SkydiveCapturePacer({ clock }, { clock += it })
    private val tooSoon = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT

    @Test fun sharedWindowAndImmediateClickUseOneClock() = runBlocking {
        assertEquals("window", pacer.take({ true }) { "window" to 0 })
        clock += 11
        assertEquals("click", pacer.take({ true }) { "click" to 0 })
        assertEquals(380L, clock)
        clock += 500
        assertEquals("after", pacer.take({ true }) { "after" to 0 })
        assertEquals(880L, clock)
    }

    @Test fun intervalRejectionRetriesOnlyTheRead() = runBlocking {
        var reads = 0
        val result = pacer.take({ true }) {
            if (++reads == 1) null to tooSoon else "fresh" to 0
        }
        assertEquals("fresh", result)
        assertEquals(550L, clock)
        assertEquals(2, reads)
    }

    @Test fun staleOwnerAndNonTimingFailuresStopImmediately() = runBlocking {
        var reads = 0
        assertNull(pacer.take<String>({ clock == 0L }) { reads++; null to tooSoon })
        assertEquals(1, reads)
        assertNull(pacer.take<String>({ true }) {
            reads++
            null to AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW
        })
        assertEquals(2, reads)
        assertNull(pacer.take<String>({ true }) { reads++; null to tooSoon })
        assertEquals(4, reads)
    }
}

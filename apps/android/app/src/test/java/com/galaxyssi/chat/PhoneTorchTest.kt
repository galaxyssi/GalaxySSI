package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class PhoneTorchTest {
    @Test fun confirmsOnAndOffOnlyAfterTheCallback() {
        for (requested in listOf(true, false)) {
            val states = mutableListOf(PhoneTorch.State.OFF, PhoneTorch.State.ON)
            if (!requested) states.reverse()
            val sent = mutableListOf<Boolean>()
            val result = PhoneTorch.control(requested, { true }, { states.removeAt(0) }) { sent.add(it) }
            assertEquals(listOf(requested), sent)
            assertEquals(requested, result.enabled)
            assertNotNull(result.observedAt)
        }
    }

    @Test fun missingCallbackIsNeverProofAndDoesNotCauseAnotherToggle() {
        var reads = 0
        var sent = 0
        val result = PhoneTorch.control(true, { true }, {
            if (reads++ == 0) PhoneTorch.State.OFF else null
        }) { sent++ }
        assertTrue(result.sent)
        assertNull(result.enabled)
        assertNull(result.observedAt)
        assertEquals(1, sent)
    }

    @Test fun noWriteOnQueryExistingStateOrUnavailableFlash() {
        for ((desired, state) in listOf(null to PhoneTorch.State.ON, true to PhoneTorch.State.ON,
            false to PhoneTorch.State.OFF, true to PhoneTorch.State.UNAVAILABLE)) {
            val receipt = PhoneTorch.control(desired, { true }, { state }) { fail("unexpected write") }
            assertFalse(receipt.sent)
            if (state == PhoneTorch.State.UNAVAILABLE) assertNull(receipt.enabled)
        }
    }

    @Test fun stopDuringReadPreventsWrite() {
        val result = runCatching { PhoneTorch.control(true, { false }, { PhoneTorch.State.OFF }) { fail() } }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }

    @Test fun systemRequestDoesNotRequireAReadableShadeOrReuseAWindowLease() {
        val gate = SkydiveGate()
        val old = gate.complete()
        val id = "1".repeat(32)
        assertNull(gate.begin(id, 0, "system", "", true))
        gate.invalidate()
        assertEquals("duplicate_or_invalid", gate.begin(id, 0, "system", "", true))
        assertEquals("observe_again", gate.begin("2".repeat(32), 0, "click", old, true))
    }
}

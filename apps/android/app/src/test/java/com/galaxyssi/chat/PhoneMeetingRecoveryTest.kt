package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMeetingRecoveryTest {
    private val recovery = PhoneMeetingRecovery()
    private val desktop = PhoneMeetingRecovery.Target("computer", "route", "contact", "fingerprint")

    @Test fun retriesRequireTheSamePairedComputerAndInvalidateOldCallbacks() {
        assertNull(recovery.retry(0))
        recovery.pin(desktop)
        val old = recovery.generation
        assertEquals(1000L, recovery.retry(20))
        assertTrue(recovery.generation != old)
        recovery.pin(desktop.copy())
        assertTrue(runCatching { recovery.pin(desktop.copy(fingerprint = "another")) }.isFailure)
        assertTrue(runCatching { recovery.pin(desktop.copy(route = "another")) }.isFailure)
        assertEquals(desktop, recovery.target)
    }

    @Test fun flappingConnectionsBackOffButStableMeetingRecoversPromptly() {
        recovery.pin(desktop)
        assertEquals(1000L, recovery.retry(0))
        recovery.connected(1100)
        assertEquals(2000L, recovery.retry(1150))
        repeat(25) { recovery.retry(3000L + it * 20000L) }
        assertEquals(15000L, recovery.retry(600000))
        recovery.connected(630000)
        assertEquals(1000L, recovery.retry(650000))
    }
}

package com.galaxyssi.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthMotionRecoveryTest {
    private val policy = HealthMotionPolicy

    @Test fun resumesOnlyAnEnabledMissingListener() {
        assertTrue(policy.resumeSteps(enabled = true, active = false))
        assertFalse(policy.resumeSteps(enabled = true, active = true))
        assertFalse(policy.resumeSteps(enabled = false, active = false))
    }

    @Test fun queuedResumeCannotUndoOptOutOrBypassRevokedPermission() {
        assertTrue(policy.resumeSteps(enabled = true, active = false))
        assertFalse(policy.canStartSteps(userRequested = false, enabled = false, permitted = true))
        assertFalse(policy.canStartSteps(userRequested = false, enabled = true, permitted = false))
        assertFalse(policy.canStartSteps(userRequested = true, enabled = false, permitted = false))
        assertTrue(policy.canStartSteps(userRequested = true, enabled = false, permitted = true))
        assertTrue(policy.canStartSteps(userRequested = false, enabled = true, permitted = true))
    }

    @Test fun cyclingRestartsAfterUpgradeOrFailedRegistrationDespiteRecentSamples() {
        assertTrue(policy.renewCycling(false, false, 500, 100, 400))
        assertTrue(policy.renewCycling(true, true, 500, 100, 400))
        assertFalse(policy.renewCycling(true, false, 500, 100, 400))
    }

    @Test fun silenceMeasuredFromTheLaterOfRegistrationAndLastSample() {
        val interval = 30 * 60_000L
        assertFalse(policy.renewCycling(true, false, interval, 1, 0))
        assertFalse(policy.renewCycling(true, false, interval, 0, 1))
        assertTrue(policy.renewCycling(true, false, interval + 1, 0, 1))
        assertFalse(policy.renewCycling(true, false, interval + 2, interval + 1, 1))
    }

    @Test fun retriesAreBoundedAndStopOnSuccess() {
        assertTrue(policy.retry(success = false, attempt = 0))
        assertTrue(policy.retry(success = false, attempt = 1))
        assertFalse(policy.retry(success = false, attempt = 2))
        assertFalse(policy.retry(success = true, attempt = 0))
    }
}

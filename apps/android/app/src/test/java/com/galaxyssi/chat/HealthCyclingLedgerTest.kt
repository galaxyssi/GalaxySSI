package com.galaxyssi.chat

import java.time.Instant
import java.time.ZoneId
import com.galaxyssi.chat.HealthCyclingMotion.*
import org.junit.Assert.*
import org.junit.Test

class HealthCyclingLedgerTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val wall = Instant.parse("2026-11-15T07:00:00Z").toEpochMilli()
    private val ledger = HealthCyclingLedger(4, -1)
    private val minute = 60_000L
    private fun HealthCyclingLedger.event(motion: HealthCyclingMotion, seconds: Long) =
        observe(HealthCyclingSignal(motion, seconds * 1000), seconds * 1000, wall + seconds * 1000, zone)

    @Test fun periodicSamplesRecoverMissingEnterAndLiveTotalCountsOnce() {
        val candidate = ledger.event(PEDALLING, 60)
        assertFalse(candidate.riding(60_000))
        val active = candidate.event(PEDALLING, 80).event(ENTER, 85).event(PEDALLING, 120)
        assertTrue(active.riding(120_000))
        assertEquals(minute, active.today(wall, zone))
        assertEquals(active, active.event(EXIT, 119))
        val closed = active.event(FOOT, 120 + 1L).event(FOOT, 145).event(FOOT, 171)
        assertFalse(closed.riding(171_000))
        assertEquals(61_000L, closed.today(wall, zone))
        assertEquals(closed, closed.event(FOOT, 171))
    }

    @Test fun ninetyMinuteRideKeepsRedLightsWalkingNoiseAndIntermittentTransitionExitsInOneRide() {
        var log = ledger.event(ENTER, 0)
        for (block in 0L until 9L) {
            val from = 600L * block
            for (offset in 20L..600L step 20L) {
                val motion = when (offset) {
                    200L -> EXIT
                    220L, 240L, 260L, 280L -> STILL
                    400L -> FOOT
                    else -> PEDALLING
                }
                log = log.event(motion, from + offset)
                assertTrue(log.riding((from + offset) * 1000))
                assertTrue(log.days.isEmpty())
            }
        }
        assertEquals(90 * minute, log.today(wall, zone))
        val done = log.event(FOOT, 5401).event(FOOT, 5426).event(FOOT, 5451)
        assertFalse(done.riding(5_451_000))
        assertEquals(90 * minute + 1000, done.today(wall, zone))
    }

    @Test fun aRideCrossingLocalMidnightSplitsAcrossTheCorrectDays() {
        val midnight = Instant.parse("2026-11-15T16:00:00Z").toEpochMilli()
        val started = ledger.observe(HealthCyclingSignal(ENTER, 100_000), 100_000, midnight - 40_000, zone)
        val ended = started.observe(HealthCyclingSignal(MOTOR, 200_000), 230_000, midnight + 90_000, zone)
            .observe(HealthCyclingSignal(MOTOR, 230_000), 230_000, midnight + 90_000, zone)
        assertEquals(40_000L, ended.today(midnight - 1, zone))
        assertEquals(60_000L, ended.today(midnight, zone))
    }

    @Test fun ignoresUncertainClassificationsAndSingleTransientNonCyclingSamples() {
        assertNull(cyclingMotion(64, 0, 68, 3))
        assertEquals(PEDALLING, cyclingMotion(73, 32, 9, 21))
        assertEquals(FOOT, cyclingMotion(3, 78, 21, 2))
        assertEquals(MOTOR, cyclingMotion(10, 30, 82, 4))
        assertEquals(STILL, cyclingMotion(6, 1, 5, 80))
        val active = ledger.event(ENTER, 1).event(MOTOR, 35).event(PEDALLING, 59).event(FOOT, 79).event(PEDALLING, 130)
        assertTrue(active.riding(130_000))
        assertEquals(129_000L, active.today(wall, zone))
        assertEquals(active, active.observe(HealthCyclingSignal(EXIT, 140_000), 131_000, wall + 131_000, zone))
    }

    @Test fun rebootKeepsPriorTotalsAndObservedPartOfAnOpenRideWithoutExtendingIt() {
        val day = HealthCyclingLedger.localDate(wall, zone)
        val active = ledger.copy(days = mapOf(day to 26 * minute)).event(ENTER, 1).event(PEDALLING, 61)
        val restored = active.onBoot(5, wall, zone)
        assertFalse(restored.riding(1_500))
        val strayExit = restored.event(EXIT, 2)
        assertEquals(27 * minute, strayExit.today(wall, zone))
    }

    @Test fun longStopEndsAtFirstConfirmedGapAndDoesNotAddTheStationaryTime() {
        val stopped = ledger.event(ENTER, 0).event(PEDALLING, 100).event(EXIT, 120).event(STILL, 125)
        assertTrue(stopped.riding(290_000))
        assertFalse(stopped.riding(305_000))
        var confirmed = stopped
        for (time in 155L..305L step 30) confirmed = confirmed.event(STILL, time)
        assertNull(confirmed.start)
        assertEquals(2 * minute, confirmed.today(wall, zone))
    }

    @Test fun oneStationarySampleWaitsForEvidenceInsteadOfClosingTheRide() {
        val interrupted = ledger.event(ENTER, 0).event(PEDALLING, 100).event(STILL, 120)
        assertFalse(interrupted.riding(301_000))
        assertTrue(interrupted.awaitingSignal(301_000))
        val resumed = interrupted.event(PEDALLING, 360)
        assertTrue(resumed.riding(360_000))
        assertEquals(6 * minute, resumed.today(wall, zone))
        assertTrue(resumed.start!!.transitionOpen)
    }

    @Test fun sparseStationarySamplesAreNotEvidenceOfContinuousParking() {
        val uncertain = ledger.event(ENTER, 0).event(PEDALLING, 100)
            .event(STILL, 120).event(STILL, 400)
        assertNotNull(uncertain.start)
        val resumed = uncertain.event(PEDALLING, 420)
        assertEquals(7 * minute, resumed.today(wall, zone))
        assertTrue(resumed.riding(420_000))
    }

    @Test fun moderateBicycleConfidenceSustainsTwoAndAHalfHoursWithoutCreatingRides() {
        assertEquals(LIKELY_PEDALLING, cyclingMotion(50, 8, 5, 10, 20))
        assertNull(cyclingMotion(50, 8, 5, 10, 65))
        assertNull(cyclingMotion(50, 45, 5, 10, 20))
        val weakOnly = ledger.event(LIKELY_PEDALLING, 20).event(LIKELY_PEDALLING, 40)
        assertNull(weakOnly.start)
        assertNull(weakOnly.possibleStart)
        var active = ledger.event(ENTER, 0)
        for (time in 20L..9000L step 20) {
            active = active.event(if (time % 600 == 0L) PEDALLING else LIKELY_PEDALLING, time)
        }
        assertTrue(active.riding(9_000_000))
        assertEquals(150 * minute, active.today(wall, zone))
        val ended = active.event(MOTOR, 9001).event(MOTOR, 9030)
        assertNull(ended.start)
        assertEquals(150 * minute + 1000, ended.today(wall, zone))
    }

    @Test fun weakSamplesCannotFillAnOutageOrExtendBeyondTheSessionLimit() {
        val active = ledger.event(ENTER, 0).event(PEDALLING, 1500)
        val uncertain = active.event(LIKELY_PEDALLING, 7200)
        assertEquals(active, uncertain)
        assertEquals(25 * minute, uncertain.today(wall, zone))
        val expired = active.event(LIKELY_PEDALLING, 13 * 3600)
        assertFalse(expired.riding(13 * 3600_000L))
        assertEquals(25 * minute, expired.today(wall, zone))
    }

    @Test fun walkingAndVehicleTransitionsConfirmTheEndOfAnOpenOsRideAfterDelayedDelivery() {
        val active = ledger.event(ENTER, 0).event(PEDALLING, 1500)
        for ((motion, confirmation) in listOf(FOOT to 50L, MOTOR to 30L)) {
            val delayed = active.observe(HealthCyclingSignal(motion, 9000_000, transition = true),
                9100_000, wall + 9100_000, zone)
            assertNotNull(delayed.start)
            val confirmed = delayed.observe(HealthCyclingSignal(motion, (9000 + confirmation) * 1000),
                9100_000, wall + 9100_000, zone)
            assertNull(confirmed.start)
            assertEquals(150 * minute, confirmed.today(wall, zone))
        }
    }

    @Test fun lateWalkingSampleIsNotAnOsIntervalAndCannotInventMissingTime() {
        val active = ledger.event(ENTER, 0).event(PEDALLING, 1500)
        val ended = active.event(FOOT, 9000).event(FOOT, 9050)
        assertEquals(25 * minute, ended.today(wall, zone))
        val sampleOnly = ledger.event(PEDALLING, 0).event(PEDALLING, 20)
        val lateTransition = sampleOnly.observe(HealthCyclingSignal(FOOT, 9000_000, transition = true),
            9000_000, wall + 9000_000, zone)
        assertEquals(20_000L, lateTransition.today(wall, zone))
    }

    @Test fun ambiguousOrMissingSamplesAreNotReportedAsAConfirmedStop() {
        val samples = ledger.event(PEDALLING, 0).event(PEDALLING, 20)
        assertFalse(samples.riding(600_000))
        assertTrue(samples.awaitingSignal(600_000))
        assertEquals(20_000L, samples.today(wall, zone))
        val ended = samples.event(FOOT, 30).event(FOOT, 80)
        assertFalse(ended.awaitingSignal(600_000))
    }

    @Test fun sampleOnlyRideDoesNotBridgeAnUnobservedGap() {
        val opened = ledger.event(PEDALLING, 0).event(PEDALLING, 60)
        val stale = opened.event(EXIT, 1000)
        assertNull(stale.start)
        assertEquals(minute, stale.today(wall, zone))
    }

    @Test fun delayedExitConfirmsTwoHoursEvenWhenSamplesStopAfter25Minutes() {
        val active = ledger.event(ENTER, 0).event(PEDALLING, 1500)
        assertTrue(active.awaitingSignal(7199_000))
        assertEquals(25 * minute, active.today(wall, zone))
        val ended = active.event(EXIT, 7200).settle(wall, zone)
        assertEquals(120 * minute, ended.today(wall, zone))
        assertEquals(120 * minute, active.event(PEDALLING, 7100).event(EXIT, 7200).today(wall, zone))
    }

    @Test fun cannotBridgeAfterContradictoryEvidenceRestartOrNewEnter() {
        val active = ledger.event(ENTER, 0).event(PEDALLING, 1500)
        for (motion in listOf(FOOT, STILL, EXIT, MOTOR)) {
            val interrupted = active.event(motion, 1501).event(EXIT, 7200)
            assertTrue(interrupted.today(wall, zone) <= 1501_000)
        }
        assertEquals(25 * minute, active.onBoot(5, wall, zone).event(EXIT, 7200).today(wall, zone))
        assertEquals(25 * minute, active.event(ENTER, 7200).today(wall, zone))
    }

    @Test fun longGapCannotTurnTwoUnrelatedSamplesIntoOneRide() {
        val isolated = ledger.event(PEDALLING, 2).event(PEDALLING, 100)
        assertFalse(isolated.riding(100_000))
        assertEquals(0L, isolated.today(wall, zone))
        assertNull(isolated.event(STILL, 101).possibleStart)
    }
}

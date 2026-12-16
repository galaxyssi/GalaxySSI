package com.galaxyssi.chat

import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.ZoneId
import org.junit.Assume.assumeTrue
import org.junit.Test

class HealthCyclingDiagnosticsDeviceTest {
    @Test fun readOnlyCurrentCyclingState() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("readOnlyCyclingDiagnostics") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val state = HealthCyclingStore(inst.targetContext).load()
        val ledger = state.ledger
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        fun time(elapsed: Long?) = elapsed?.let { Instant.ofEpochMilli(wall - now + it).atZone(zone).toString() }
        val ride = ledger.start
        val result = linkedMapOf<String, Any?>(
            "enabled" to state.enabled,
            "boot" to ledger.boot,
            "currentBoot" to Settings.Global.getInt(inst.targetContext.contentResolver, Settings.Global.BOOT_COUNT, -1),
            "now" to time(now),
            "lastEvent" to time(ledger.lastEvent.takeIf { it >= 0 }),
            "possibleStart" to time(ledger.possibleStart),
            "start" to ride?.let { Instant.ofEpochMilli(it.wall).atZone(zone).toString() },
            "evidence" to time(ride?.evidence),
            "gap" to time(ride?.gap),
            "stillSince" to time(ride?.stillSince),
            "departure" to ride?.departure?.motion,
            "departureFrom" to time(ride?.departure?.from),
            "departureLast" to time(ride?.departure?.last),
            "transitionOpen" to ride?.transitionOpen,
            "riding" to ledger.riding(now),
            "awaitingSignal" to ledger.awaitingSignal(now),
            "todayMinutes" to ledger.today(wall, zone) / 60000,
            "settledTodayMinutes" to (ledger.days[HealthCyclingLedger.localDate(wall, zone)] ?: 0) / 60000
        )
        inst.sendStatus(2, Bundle().apply {
            putString("cyclingDiagnostics", result.entries.joinToString("\n") { "${it.key}=${it.value}" })
        })
    }
}

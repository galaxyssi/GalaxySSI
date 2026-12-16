package com.galaxyssi.chat

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class HealthCyclingPersistenceDeviceTest {
    private fun isolated(test: (Context) -> Unit) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "cycling-test-${UUID.randomUUID()}-"
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(prefix + name, mode)
            override fun getDatabasePath(name: String) = base.getDatabasePath(prefix + name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                base.openOrCreateDatabase(prefix + name, mode, factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?) =
                base.openOrCreateDatabase(prefix + name, mode, factory, handler)
        }
        try { test(context) } finally {
            base.deleteSharedPreferences(prefix + "health-cycling")
            base.deleteDatabase(prefix + HealthActivityHistoryStore.DEFAULT_DB)
        }
    }

    @Test fun pendingStationaryEvidenceSurvivesReloadAndContinuousRideArchivesOnce() = isolated { context ->
        val zone = ZoneId.of("Asia/Shanghai")
        val wall = Instant.parse("2026-12-14T00:15:00Z").toEpochMilli()
        fun HealthCyclingLedger.event(motion: HealthCyclingMotion, second: Long) = observe(
            HealthCyclingSignal(motion, second * 1000), second * 1000, wall + second * 1000, zone)
        var ledger = HealthCyclingLedger(39, -1).event(HealthCyclingMotion.ENTER, 0)
            .event(HealthCyclingMotion.PEDALLING, 60).event(HealthCyclingMotion.STILL, 80)
        HealthCyclingStore(context).save(HealthCyclingState(true, ledger))
        val restored = HealthCyclingStore(context).load()
        assertEquals(ledger, restored.ledger)
        assertTrue(restored.enabled)
        ledger = restored.ledger.event(HealthCyclingMotion.PEDALLING, 120)
        for (time in 140L..9000L step 20) ledger = ledger.event(HealthCyclingMotion.LIKELY_PEDALLING, time)
        assertEquals(150 * 60_000L, ledger.today(wall, zone))
        ledger = ledger.event(HealthCyclingMotion.MOTOR, 9001).event(HealthCyclingMotion.MOTOR, 9030)
        val state = HealthCyclingState(true, ledger)
        repeat(2) { HealthCyclingStore(context).save(state) }
        assertEquals(state, HealthCyclingStore(context).load())
        val day = HealthCyclingLedger.localDate(wall, zone)
        HealthActivityHistoryStore(context).use { history ->
            val days = history.read(HealthActivityKind.CYCLING, day, day)
            assertEquals(1, days.size)
            assertEquals(150 * 60_000L + 1000, days.single().total)
        }
    }
}

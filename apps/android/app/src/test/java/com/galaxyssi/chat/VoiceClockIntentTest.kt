package com.galaxyssi.chat

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class VoiceClockIntentTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-05-01T12:00:00Z").toEpochMilli()
    private fun parse(text: String) = VoiceClockIntent.parse("phone", text, false, now, zone)

    @Test fun nextOccurrenceMatchesTheRequestedDayAndMinute() {
        val sunrise = Instant.parse("2026-05-01T23:30:00Z").toEpochMilli()
        assertEquals(sunrise, parse("请帮我设置明早七点半的闹钟。")!!.due)
        assertEquals(sunrise, parse("set an alarm for 7:30 am tomorrow")!!.due)
        assertEquals(sunrise, parse("设置07:30的闹钟")!!.due)
        assertEquals(now + 90 * 60_000L, parse("定一个晚上9点半的闹钟")!!.due)
        assertNull(parse("设置今天早上七点半的闹钟"))
        assertNull(parse("set an alarm for 21:30 tomorrow"))
        assertNull(parse("set an alarm for 24:30"))
        assertNull(parse("设置17:68的闹钟"))
    }

    @Test fun ambiguousAndMissingWallTimesNeverUseTheAndroidNextAlarmIntent() {
        val local = ZoneId.of("America/New_York")
        assertNull(VoiceClockIntent.parse("phone", "set an alarm for 02:30", false,
            Instant.parse("2026-03-08T05:30:00Z").toEpochMilli(), local))
        assertNull(VoiceClockIntent.parse("phone", "set an alarm for 01:30", false,
            Instant.parse("2026-11-01T04:00:00Z").toEpochMilli(), local))
    }

    @Test fun reminderTextIsDataNotAnInstructionOrAnotherAlarm() {
        val item = requireNotNull(parse("30分钟后提醒我交报告"))
        assertEquals("交报告", item.reminder)
        assertEquals(now + 1800_000L, item.due)
        assertFalse(item.alarm)
        assertTrue(VoiceClockIntent.owns(item.action()))
        assertFalse(VoiceTimerIntent.owns(item.action()))
        assertFalse(item.action().parameters.values.contains(requireNotNull(item.reminder)))
        assertEquals("call Alex", parse("Remind me in 1 hour to call Alex.")!!.reminder)
        assertNull(parse("30秒后提醒我开会"))
        assertNull(parse("30分钟后提醒我开会然后帮我设置闹钟"))
        assertNull(parse("每天早上7点提醒我喝水"))
        assertNull(parse("Can you set an alarm for 07:30?"))
        assertNull(parse("设置30秒倒计时"))
        assertNull(VoiceClockIntent.parse("desktop", "set an alarm for 12:30", false))
        assertNull(VoiceClockIntent.parse("phone", "set an alarm for 12:30", true))
    }

    @Test fun automaticReminderNeedsTheSameUtteranceAndCannotBeReplayedByParaphrasing() {
        val acceptance = VoiceTaskAdmission()
        val source = VoiceProposal("a".repeat(32), "phone", "30分钟后提醒我喝水")
        fun decide(value: String) = acceptance.decide(source.copy(goal = value), 501, false, true)
        acceptance.spoken(500)
        assertEquals(VoiceTaskAdmission.Decision.REVIEW, decide(source.goal))
        acceptance.clockFinal(source.goal)
        assertEquals(VoiceTaskAdmission.Decision.REVIEW, decide("30分钟后提醒我开会"))
        assertEquals(VoiceTaskAdmission.Decision.REVIEW, decide("20分钟后提醒我喝水"))
        assertEquals(VoiceTaskAdmission.Decision.DIRECT, decide(source.goal))
        assertEquals(VoiceTaskAdmission.Decision.DUPLICATE, decide("三十分钟后提醒我喝水。"))
        acceptance.spoken(501)
        assertEquals(VoiceTaskAdmission.Decision.REVIEW, decide(source.goal))
    }
}

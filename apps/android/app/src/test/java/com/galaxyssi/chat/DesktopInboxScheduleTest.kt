package com.galaxyssi.chat

import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopInboxScheduleTest {
    private val zone = ZoneId.of("America/New_York")
    private fun input() = JSONObject().put("days", "weekdays").put("period", "yesterday")
        .put("time", "08:00").put("importance", "important")
    private val spec get() = requireNotNull(DesktopInboxSchedule.parse(input(), zone))
    private val due = Instant.parse("2026-03-09T12:00:00Z").toEpochMilli()
    private fun task() = AgentProactiveTask("digest-test", "Digest", spec.trigger,
        AgentProactiveAction(AgentProactiveActionKind.NATIVE_TOOL, DesktopInboxSchedule.TOOL,
            conversationId = "chat", clientRouteId = "route", scheduleOrigin = DesktopInboxSchedule.ORIGIN,
            argumentsJson = input().put("account", "me@example.org").put("desktop", "device")
                .put("fingerprint", "original").toString()),
        AgentProactivePolicy(misfire = AgentProactiveMisfirePolicy.CATCH_UP, catchUpLimit = 1),
        nextRunAtMillis = due)

    @Test fun delayedWakeMaintainsLocalDayAndOnlyLatestOccurrence() {
        assertEquals(due, AgentProactiveTaskScheduler.dueOccurrences(task(), due + 240_000).first.single().first)
        assertEquals(due + 86400000L, AgentProactiveTaskScheduler.dueOccurrences(
            task(), due + 86400000L + 240_000).first.single().first)
        val (start, end) = spec.window(due)
        assertEquals(23 * 3600L, end - start)
        assertEquals(86400L, spec.copy(period = "last_24_hours").window(due).let { it.second - it.first })
        assertEquals(25 * 3600L, spec.window(Instant.parse("2026-11-02T13:00:00Z").toEpochMilli())
            .let { it.second - it.first })
    }

    @Test fun repeatedWallClockDoesNotCreateTwoOccurrences() {
        val daily = spec.copy(weekdays = false, time = java.time.LocalTime.of(1, 30))
        val first = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val next = Instant.parse("2026-11-02T06:30:00Z").toEpochMilli()
        val task = task().copy(trigger = daily.trigger, nextRunAtMillis = first)
        assertEquals(first, AgentProactiveTaskScheduler.initialNextRun(task, first - 1))
        assertEquals(next, AgentProactiveTaskScheduler.initialNextRun(task, first))
        assertEquals(first, AgentProactiveTaskScheduler.dueOccurrences(task, first + 3_600_000).first.single().first)
    }

    @Test fun scheduledProgressDoesNotRegressWhenReceiptsAreReordered() {
        val stages = mutableListOf<VoiceDesktopProgress.Stage>()
        val progress = VoiceDesktopProgress("chat", "scheduled") { stages.add(it) }
        progress.advance(VoiceDesktopProgress.Stage.EXECUTING)
        progress.advance(VoiceDesktopProgress.Stage.QUEUED)
        progress.advance(VoiceDesktopProgress.Stage.RECEIVED)
        progress.advance(VoiceDesktopProgress.Stage.EXECUTING)
        progress.advance(VoiceDesktopProgress.Stage.VERIFYING)
        assertEquals(listOf(VoiceDesktopProgress.Stage.EXECUTING, VoiceDesktopProgress.Stage.VERIFYING), stages)
    }

    @Test fun pausedStaleAndManualEventsNeverCreateAnInvocation() {
        val task = task()
        val cause = JSONObject().put("scheduled_for_millis", due).put("type", "cron").put("task_revision", 1)
        val run = AgentProactiveRun("run", task.taskId, due, AgentProactiveRunStatus.QUEUED, causeJson = cause.toString())
        val occurrence = DesktopDigestOccurrence.from(task, run)
        assertEquals("device", occurrence.desktop)
        assertEquals(setOf("from_epoch", "until_epoch", "account", "importance"), occurrence.arguments.keys)
        assertFalse(DesktopInboxSchedule.authorized(task.copy(enabled = false), run))
        assertFalse(DesktopInboxSchedule.authorized(task.copy(revision = 2), run))
        assertFalse(DesktopInboxSchedule.authorized(task, run.copy(status = AgentProactiveRunStatus.CANCELLED)))
        assertFalse(DesktopInboxSchedule.authorized(task, run.copy(causeJson = cause.put("type", "manual").toString())))
        assertFalse(DesktopInboxSchedule.authorized(task, run.copy(scheduledForMillis = due + 1)))
    }

    @Test fun identitiesIncludeMailboxWindowAndPairButNotTheModelGoal() {
        val task = task()
        fun changed(field: String, value: String) = task.copy(action = task.action.copy(
            argumentsJson = JSONObject(task.action.argumentsJson).put(field, value).toString()))
        assertTrue(DesktopInboxSchedule.sameScope(task, changed("account", "ME@example.org")))
        assertFalse(DesktopInboxSchedule.sameScope(task, changed("account", "other@example.org")))
        assertFalse(DesktopInboxSchedule.sameScope(task, changed("fingerprint", "other")))
        assertFalse(DesktopInboxSchedule.sameScope(task, changed("period", "today")))
        assertNull(DesktopInboxSchedule.parse(input().put("period", "today").put("time", "00:00")))
        assertNull(DesktopInboxSchedule.parse(input().put("days", "monthly")))
        assertFalse(DesktopInboxSchedule.TOOL in AgentDesktopRemoteNativeTools.toolIds)
    }
}

package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceTimerIntentTest {
    private fun parse(text: String) = VoiceTimerIntent.parse("phone", text, false)
    private val timer = AgentDeviceOperation("chat", id = "owned", seconds = 30, status = "running")

    @Test fun startsOnlyWithTheExactRequestedDuration() {
        for (text in listOf("再帮我设置一个30秒倒计时。", "请在手机上设个三十秒的计时器",
            "启动倒计时 30 秒", "Start a 30-second timer!", "Please set a timer for thirty seconds.")) {
            val request = parse(text)
            assertEquals(text, VoiceTimerIntent("start", 30), request)
            val action = requireNotNull(request).bind(timer)
            assertTrue(VoiceTimerIntent.owns(action))
            assertEquals(mapOf("timer_operation" to "start", "timer_seconds" to "30"), action.parameters)
        }
        assertEquals(90, parse("设置一个1分钟30秒倒计时")?.seconds)
        assertNull(parse("设置一个30秒30秒倒计时"))
        assertNull(parse("start a 30-second and thirty second timer"))
    }

    @Test fun noShortcutForUnapprovedTargetsQuestionsOrCompoundTasks() {
        for (text in listOf("不要设置一个30秒倒计时", "他说设置30秒倒计时", "设置30秒倒计时？",
            "每天设置30秒倒计时", "设置30秒倒计时并通知客户", "设置两个30秒倒计时",
            "把倒计时改成30秒", "设置0秒倒计时", "暂停", "取消", "继续", "倒计时",
            "stop", "do not start a 30-second timer", "cancel all timers", "start a timer for -30 seconds"))
            assertNull(text, parse(text))
        assertNull(VoiceTimerIntent.parse("desktop", "设置30秒倒计时", false))
        assertNull(VoiceTimerIntent.parse("agent", "设置30秒倒计时", false))
        assertNull(VoiceTimerIntent.parse("phone", "设置30秒倒计时", true))
    }

    @Test fun controlsRequireBoundTimerAndRestartUsesOriginalDuration() {
        mapOf("倒计时还剩多久？" to "inspect", "计时器已经过了多少秒" to "inspect",
            "暂停这个倒计时" to "pause", "继续计时器" to "resume", "取消刚才的倒计时" to "cancel",
            "重新开始倒计时" to "replace", "restart my timer" to "replace",
            "check the timer" to "inspect", "stop my countdown" to "cancel").forEach { (text, operation) ->
            val request = requireNotNull(parse(text)) { text }
            val args = request.bind(timer).parameters
            assertEquals(operation, args["timer_operation"])
            assertEquals(timer.id, args["operation_id"])
            assertEquals(if (operation == "replace") "30" else null, args["timer_seconds"])
            for (stale in listOf(null, timer.copy(status = "cancelled"), timer.copy(kind = "agent"))) {
                val rejected = request.bind(stale)
                assertNull(rejected.parameters["operation_id"])
                assertNull(rejected.parameters["timer_seconds"])
            }
        }
    }

    @Test fun durationSelectorsNeverDefaultToTheMostRecentOrTheOnlyOtherTimer() {
        val other = timer.copy(id = "second", seconds = 120, timerSlot = 1)
        val timers = listOf(timer, other)
        assertEquals(VoiceTimerIntent("start", 120), parse("再设一个两分钟的倒计时"))
        assertEquals(VoiceTimerIntent("start", 120), parse("Start another 2-minute timer"))
        for (text in listOf("取消三十秒的倒计时", "cancel my 30-second timer", "30秒倒计时还剩多久？",
            "How much time is left on my 30-second timer?", "重启30秒的计时器", "暂停30秒倒计时")) {
            val request = requireNotNull(parse(text)) { text }
            assertEquals(text, 30, request.seconds)
            assertEquals(text, "owned", request.bind(timers).parameters["operation_id"])
            assertNull(request.bind(other).parameters["operation_id"])
            assertNull(request.bind(timers + timer.copy(id = "ambiguous")).parameters["operation_id"])
        }
        assertEquals("second", parse("继续两分钟计时器")?.bind(timers)?.parameters?.get("operation_id"))
        assertNull(parse("取消倒计时")?.bind(timers)?.parameters?.get("operation_id"))
        assertNull(parse("取消30秒和60秒的倒计时"))
        assertNull(parse("取消30秒三十秒的倒计时"))
        assertNull(parse("cancel my thirty seconds 30-second timer"))
        assertNull(parse("取消30秒1分钟的倒计时"))
        assertEquals(90, parse("取消一分三十秒的倒计时")?.seconds)
        assertNull(parse("Cancel my 30-second timer?"))
        assertNull(parse("取消别人设置的30秒倒计时"))
        val typed = requireNotNull(VoiceTimerIntent.qualifiedControl("取消30秒的倒计时")).bindText(timers)
        assertEquals("owned", typed.parameters["operation_id"])
        assertTrue(VoiceTimerIntent.textControl(typed))
        assertFalse(VoiceTimerIntent.owns(typed))
        assertNull(VoiceTimerIntent.qualifiedControl("取消倒计时"))
        assertNull(VoiceTimerIntent.qualifiedControl("开始30秒倒计时"))
    }

    @Test fun newSlotsRequireDistinctVerifiedVoiceTimersAndFreshTurns() {
        val owned = timer.copy(dispatched = true, durationVerified = true, sourceTurnId = "rtvoice-old")
        val turn = "rtvoice-new"
        fun choose(first: AgentDeviceOperation, duration: Int = 120) =
            AgentTimerIdentity.newVoiceSlot(listOf(first), duration, turn)
        assertEquals(1, choose(owned))
        assertEquals(1, choose(owned.copy(status = "paused")))
        assertNull(choose(owned, 30))
        assertNull(choose(owned.copy(sourceTurnId = turn)))
        assertNull(choose(owned.copy(status = "unknown")))
        assertNull(choose(owned.copy(durationVerified = false)))
        assertNull(choose(owned.copy(sourceTurnId = "not-voice")))
        assertNull(choose(owned.copy(status = "cancelled", sourceTurnId = turn)))
        val full = AgentDeviceOperationCheckpoint.timerSlots.map {
            owned.copy(timerSlot = it, id = "timer-$it", seconds = 30 + it, sourceTurnId = "rtvoice-$it")
        }
        assertNull(AgentTimerIdentity.newVoiceSlot(full, 120, turn))
        assertTrue(AgentTimerIdentity.canStartVoice(full, full.first().seconds, turn, full.first().id))
        assertFalse(AgentTimerIdentity.canStartVoice(full.dropLast(1) + full.last().copy(status = "unknown"),
            full.first().seconds, turn, full.first().id))
        val ended = full.last().copy(status = "finished")
        val replaced = full.dropLast(1) + ended
        assertEquals(ended.timerSlot, AgentTimerIdentity.newVoiceSlot(replaced, ended.seconds, turn, ended))
        assertNull(AgentTimerIdentity.newVoiceSlot(replaced, ended.seconds, turn, ended.copy(id = "stale")))
    }

    @Test fun unrelatedPlansRetainOneBoundedTimerWithoutCopyingOtherGoals() {
        val state = mapOf("kind" to "timer", "operation_id" to "t", "status" to "paused")
        val saved = AgentDeviceOperationCheckpoint.timer(state + mapOf("goal" to "secret", "completion_json" to "data"))
        assertEquals(state, saved)
        val plan = mapOf("kind" to "agent", "goal" to "another goal", "last_timer" to saved)
        assertEquals(state, AgentDeviceOperationCheckpoint.timer(plan))
        assertNull(AgentDeviceOperationCheckpoint.timer(plan - "last_timer"))
    }

    @Test fun receiptCannotBecomeCompletionOnReplayOrTranscriptRefresh() {
        val progress = VoiceTaskProgress("chat")
        val item = VoiceProposal("t", "phone", "设置30秒倒计时")
        val action = requireNotNull(parse(item.goal)).bind(null)
        progress.admit("turn", item)
        progress.admit("other", item.copy(token = "other"))
        val verified = AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.VERIFIED, "running")
        progress.timerResult("turn", AgentGoalEvidence.result(action, AgentGoalEvidenceStatus.DISPATCHED, "sent"))
        progress.timerResult("turn", verified)
        progress.entries(listOf(AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "sent", 1,
            conversationId = "chat", turnId = "turn")))
        val sent = progress.drain().single()
        assertEquals(R.string.voice_timer_unconfirmed, sent.label)
        assertEquals("stopped", sent.notice)
        progress.timerResult("other", verified)
        progress.timerResult("other", verified)
        val final = progress.drain().single()
        assertEquals("other", final.token)
        assertEquals("answered", final.notice)
        assertEquals("running", final.text)
    }
}

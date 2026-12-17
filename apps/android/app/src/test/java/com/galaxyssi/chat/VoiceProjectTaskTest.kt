package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceProjectTaskTest {
    @Test fun acceptOnlyBoundedNumericStepCountsForLiveAndRecoveredReplies() {
        val counts = mapOf("patches" to 1, "commands_zero" to 3L, "failed" to 2, "unverified" to 0)
        assertEquals(listOf(1, 3, 2, 0), VoiceProjectTask.workCounts(counts))
        assertEquals(listOf(1, 3, 2, 0), VoiceProjectTask.workCounts(org.json.JSONObject(counts)))
        assertNull(VoiceProjectTask.workCounts(null))
        assertNull(VoiceProjectTask.workCounts(counts - "failed"))
        assertNull(VoiceProjectTask.workCounts(counts + ("name" to "private")))
        for (bad in listOf(-1, 9999, Long.MAX_VALUE, "1", true, 1.0)) {
            assertNull(VoiceProjectTask.workCounts(counts + ("commands_zero" to bad)))
        }
    }

    private val task = VoiceProposal("a".repeat(32), "desktop", "接着修刚才的回声问题，跑一下测试。")

    @Test fun onlyNegotiatedProbesDistinguishQueueFromBusyOriginalChat() {
        val progress = VoiceTaskProgress("chat")
        val turn = VoiceProjectTask.PREFIX + "target"
        progress.admit(turn, task)
        for ((label, state) in listOf(R.string.voice_project_queued to "project_queued",
                R.string.voice_project_active to "project_active", R.string.voice_project_occupied to "project_occupied")) {
            progress.desktop(turn, label)
            assertEquals("received", progress.desktopStatus(task.token))
            assertEquals(state, progress.desktopStatus(task.token, projectStatus = true))
        }
        progress.desktop(turn, R.string.voice_desktop_running)
        assertEquals("executing", progress.desktopStatus(task.token, projectStatus = true))
    }

    @Test fun detachedProjectCanOnlyProbeTheOriginalInvocationUntilExpiry() {
        val turn = VoiceProjectTask.PREFIX + "delayed"
        val live = DesktopReceiptRecovery("chat", turn, "call", "f".repeat(64), 10L, 60_010L)
        assertNull(live.probe(90_010L))
        assertNull(live.copy(turn = "rtvoice-ordinary").detach(90_010L))
        var ticket = live.detach(90_010L)!!
        assertNull(ticket.detach(90_011L))
        repeat(6) {
            val now = ticket.next
            val (reserved, query) = ticket.probe(now)!!
            assertEquals("call", query.getString("call_id"))
            assertEquals(turn, query.getString("task_id"))
            assertFalse(query.has("arguments"))
            assertFalse(query.has("confirmation"))
            assertNull(reserved.probe(now + 1000))
            ticket = DesktopReceiptRecovery.decode(reserved.key, reserved.encode())!!
        }
        assertTrue(ticket.next > 180_010L)
        assertNull(ticket.probe(ticket.expires))
    }

    @Test fun lateAnswerReplacesUnknownOnceAndCannotFollowTheUserToANewCall() {
        val turn = VoiceProjectTask.PREFIX + "late"
        val progress = VoiceTaskProgress("chat")
        val answer = VoiceProjectTask.Result("verified answer", R.string.voice_task_reply)
        val unknown = VoiceProjectTask.Result("unconfirmed", R.string.voice_desktop_unknown)
        progress.admit(turn, task)
        progress.projectResult(turn, unknown)
        assertEquals("unconfirmed", progress.drain().single().notice)
        progress.projectResult(turn, answer)
        progress.projectResult(turn, unknown)
        assertEquals("verified answer", progress.drain().single().text)
        progress.projectResult(turn, answer)
        assertTrue(progress.drain().isEmpty())
        val otherCall = VoiceTaskProgress("chat")
        otherCall.projectResult(turn, answer)
        assertTrue(otherCall.drain().isEmpty())
    }

    @Test fun terminalObservationWinsAgainstEitherOrderingOfTheDetachedWaiter() {
        val turn = VoiceProjectTask.PREFIX + "interrupted"
        val unknown = VoiceProjectTask.Result("unconfirmed", R.string.voice_desktop_unknown, recovering = true)
        val failed = VoiceProjectTask.Result("interrupted", R.string.agent_status_failed)
        for (early in listOf(true, false)) {
            val progress = VoiceTaskProgress("chat")
            progress.admit(turn, task)
            if (!early) progress.projectResult(turn, unknown)
            progress.projectResult(turn, failed)
            if (early) progress.projectResult(turn, unknown)
            val change = progress.drain().single()
            assertEquals("stopped", change.notice)
            assertTrue(change.projectFailure)
            assertEquals("interrupted", change.text)
            assertNull(progress.desktopTurn(task.token))
            assertNull(progress.desktopReply(task.token))
        }
    }

    @Test fun projectScopeCannotSwitchFoldersOrBecomeShellAccess() {
        val lookup = mapOf("root" to "project", "extensions" to listOf("pdf"))
        val search = AgentDesktopRemoteNativeTools.FILE_SEARCH
        assertTrue(VoiceDesktopPlan.permitsFolder(search, lookup, true))
        assertFalse(VoiceDesktopPlan.permitsFolder(search, lookup, false))
        assertFalse(VoiceDesktopPlan.permitsFolder(search, lookup + ("root" to "downloads"), true))
        assertFalse(VoiceDesktopPlan.permitsFolder(search, lookup + ("extensions" to listOf("pdf", "txt")), true))
        assertFalse(VoiceDesktopPlan.permitsFolder(AgentDesktopRemoteNativeTools.TERMINAL_RUN, emptyMap(), true))
        val mixed = listOf(mapOf("root" to "project"), mapOf("root" to "documents"))
        assertFalse(VoiceDesktopPlan.permitsFolder(AgentDesktopRemoteNativeTools.FILE_COMPARE, mapOf("files" to mixed), true))
    }

    @Test fun projectDevelopmentAndReadOnlyRequestsNeverBecomeOrdinaryTasks() {
        for (goal in listOf("请继续请让Codex继续开发Galaxy SI的项目开发,请他继续",
            "接着开发一号项目", "Continue development in project two")) {
            val gate = VoiceProjectAdmission()
            val input = task.copy(goal = goal)
            assertTrue(gate.applies(input))
            gate.reset(1)
            gate.finish(goal)
            assertTrue(gate.take(input, 2, linked = true))
            assertFalse(gate.take(input, 3, linked = true))
        }
        for (goal in listOf("一号项目现在什么状态", "查一下Codex项目最新进度", "project status")) {
            val gate = VoiceProjectAdmission()
            gate.reset(1)
            gate.finish(goal)
            val input = task.copy(goal = goal)
            assertTrue(gate.query(input))
            assertFalse(gate.take(input, 2, linked = true))
        }
        val gate = VoiceProjectAdmission()
        gate.reset(1)
        gate.finish("继续一号")
        assertTrue(gate.applies(task.copy(goal = "继续一号")))
        assertTrue(gate.applies(task.copy(goal = "继续")))
        assertFalse(gate.take(task.copy(goal = "继续二号"), 2, linked = true))
        assertFalse(gate.take(task.copy(goal = "继续一号"), 2))
        assertTrue(gate.take(task.copy(goal = "继续一号"), 2, linked = true))
    }

    @Test fun summarizedIntentAndShortAnswersStillRequireNewSpeechAndMatchingProject() {
        val gate = VoiceProjectAdmission()
        val next = task.copy(goal = "修复回声并回归测试")
        assertFalse(gate.takeIntent(next, 1, "一号", false))
        gate.reset(10)
        gate.finish("帮我让一号接着修刚才那个回声问题，跑一下测试")
        assertFalse(gate.takeIntent(next, 11, "二号", false))
        assertTrue(gate.takeIntent(next, 11, "GalaxySSI项目开发#1", false))
        assertFalse(gate.takeIntent(next, 12, "#1", false))
        gate.reset(13)
        gate.finish("只改安卓")
        assertTrue(gate.takeIntent(next.copy(goal = "只修改 Android 端"), 14, "", true))
        gate.reset(15)
        gate.finish("查询项目进度")
        assertFalse(gate.takeIntent(next, 16, "", false))
    }

    @Test fun projectRequiresAnExactFinalAndCannotConsumeTheSameSpeechTwice() {
        val gate = VoiceProjectAdmission()
        assertTrue(gate.applies(task))
        assertFalse(gate.applies(task.copy(goal = "读取今天的邮件")))
        assertFalse(gate.applies(task.copy(goal = "查询上次的报价单")))
        assertFalse(gate.applies(task.copy(target = "phone")))
        gate.reset(100)
        assertFalse(gate.take(task, 101))
        gate.finish("接着修刚才的回声问题, 跑一下测试")
        assertFalse(gate.take(task.copy(goal = "接着修刚才的时钟问题，跑一下测试"), 102))
        assertTrue(gate.take(task, 103))
        assertFalse(gate.take(task.copy(token = "b".repeat(32)), 104))
        gate.reset(105)
        assertFalse(gate.take(task, 106))
        gate.finish(task.goal)
        assertFalse(gate.take(task, 30_106))
    }

    @Test fun lateFinalSpeechCannotRouteAShortenedContinuationToAnOrdinaryExecutor() {
        val gate = VoiceProjectAdmission()
        val shorthand = task.copy(goal = "跑一下测试", target = "agent")
        gate.reset(1)
        assertFalse(gate.applies(shorthand))
        assertTrue(gate.unsafeFallback(shorthand))
        gate.finish(task.goal)
        assertTrue(gate.applies(shorthand))
        assertFalse(gate.take(shorthand, 2))
        assertTrue(gate.unsafeFallback(shorthand.copy(target = "phone")))
        assertTrue(gate.take(task, 3))
        assertTrue(gate.applies(shorthand))
        assertFalse(gate.take(shorthand, 4))
        gate.reset(5)
        gate.finish("在电脑上查一下今天的邮件")
        assertFalse(gate.applies(task.copy(goal = "查邮件")))
    }

    @Test fun recurringProjectTasksCannotUseAnImmediateThread() {
        val gate = VoiceProjectAdmission()
        val code = "请每天早上八点，接着修上次的问题并跑测试"
        gate.reset(10)
        gate.finish(code)
        assertFalse(gate.take(task.copy(goal = code), 15))
    }

    @Test fun mixedConsequentialActionsAndResultsCannotReuseProjectGrant() {
        for (goal in listOf("继续修复项目并删除旧目录", "Continue the fix and push the result",
            "继续修复然后上传报告", "继续修复，然后查我的邮件", "Continue the fix and send to my phone")) {
            val gate = VoiceProjectAdmission()
            gate.reset(30)
            gate.finish(goal)
            assertFalse(gate.take(task.copy(goal = goal), 40))
        }
        val english = task.copy(goal = "Continue the fix and run tests")
        val gate = VoiceProjectAdmission()
        gate.reset(1)
        gate.finish(english.goal)
        assertFalse(gate.take(english.copy(resultOf = "c".repeat(32)), 2))
        assertFalse(gate.take(english.copy(needsDisplay = true), 3))
        assertTrue(gate.take(english, 4))
    }

    @Test fun projectPulseDeduplicatesRetriesAndCannotReturnFromExecutingToWaiting() {
        val lease = VoiceProjectPulse()
        fun frame(stage: String, seq: Any?) = org.json.JSONObject().put("stage", stage)
            .put("project_pulse_v1", seq).put("time", 128)
        assertTrue(lease.accept(frame("received", 1)))
        assertTrue(lease.accept(frame("project_waiting", 3)))
        assertFalse(lease.accept(frame("project_waiting", 3)))
        assertFalse(lease.accept(frame("received", 2)))
        assertFalse(lease.accept(frame("executing", "4")))
        assertFalse(lease.accept(frame("executing", 4.0)))
        assertFalse(lease.accept(frame("executing", null)))
        assertTrue(lease.accept(frame("executing", 4L)))
        assertFalse(lease.accept(frame("project_waiting", 5)))
        assertTrue(lease.accept(frame("executing", 6)))
        val legacy = VoiceProjectPulse()
        val old = frame("project_waiting", null)
        assertTrue(legacy.accept(old))
        assertFalse(legacy.accept(old))
        assertTrue(legacy.accept(old.put("time", 148.5)))
        assertTrue(legacy.accept(frame("executing", 1)))
        assertFalse(legacy.accept(old.put("time", 168)))
    }

    @Test fun onlyMatchingProgressExtendsWaitAndAProbeDoesNotCountAsProgress() {
        var elapsed = 0L
        var evidence = 0L
        var queries = 0
        val answer = VoiceProjectTask.awaitReceipt({ evidence }, { wait ->
            elapsed += wait
            if (elapsed <= 3_600_000) evidence = elapsed
            false
        }, { queries++ }, { elapsed })
        assertFalse(answer)
        assertEquals(3_690_000L, elapsed)
        assertEquals(3, queries)
    }

    @Test fun detachedTaskCanStillBeStoppedWithoutBeingReassignedOrReadAloud() {
        val turn = VoiceProjectTask.PREFIX + "delayed"
        val progress = VoiceTaskProgress("test")
        progress.admit(turn, task)
        progress.desktop(turn, R.string.voice_desktop_unknown)
        progress.projectResult(turn, VoiceProjectTask.Result("offline", R.string.voice_desktop_unknown, true))
        assertEquals(turn, progress.desktopTurn(task.token))
        assertFalse(progress.revisable(task.token, turn))
        progress.stopDesktop(turn)
        progress.projectResult(turn, VoiceProjectTask.Result("not for playback", R.string.voice_task_reply))
        assertEquals("stop_requested", progress.desktopStatus(task.token))
        assertNull(progress.desktopTurn(task.token))
        assertNull(progress.desktopReply(task.token))
    }

    @Test fun repliesAndFailuresAreBoundToDistinctTurnsAndCancellationIsNotSuccess() {
        val a = VoiceProjectTask.PREFIX + "one"
        val b = VoiceProjectTask.PREFIX + "two"
        val progress = VoiceTaskProgress("test")
        progress.admit(a, task)
        val other = task.copy(token = "b".repeat(32))
        progress.admit(b, other)
        progress.projectResult(b, VoiceProjectTask.Result("second answer", R.string.voice_task_reply))
        progress.projectResult(b, VoiceProjectTask.Result("late replay", R.string.voice_task_reply))
        assertEquals("second answer", progress.answerBody(other.token))
        assertEquals("reply", progress.desktopStatus(other.token))
        assertNull(progress.answerBody(task.token))
        progress.stopDesktop(a)
        progress.projectResult(a, VoiceProjectTask.Result("not a rollback", R.string.voice_task_reply))
        assertEquals("stop_requested", progress.desktopStatus(task.token))
        assertNull(progress.desktopReply(task.token))
    }
}

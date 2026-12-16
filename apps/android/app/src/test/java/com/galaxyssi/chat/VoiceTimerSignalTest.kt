package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceTimerSignalTest {
    private val timer = AgentDeviceOperation("chat", id = "12345678-abcd", seconds = 30,
        sourceTurnId = "rtvoice-one", status = "running", dispatched = true, durationVerified = true)
    private val clock = AgentTimerObservation.PACKAGE
    private val firing = "notification_channel_firing_alarm_and_timer_in_dex"
    private val proposal = VoiceProposal("token", "phone", "设置30秒倒计时")

    @Test fun onlyFiringClockNotificationWithOneExactLabelCanMatch() {
        val titles = listOf(timer.label, "Timer", timer.label)
        assertEquals(timer.label, VoiceTimerSignal.notification(clock, firing, titles))
        assertNull(VoiceTimerSignal.notification(clock, "notification_channel_timer", titles))
        assertNull(VoiceTimerSignal.notification("another.app", firing, titles))
        assertNull(VoiceTimerSignal.notification(clock, firing, listOf("Reminder for " + timer.label)))
        assertNull(VoiceTimerSignal.notification(clock, firing, titles + "GalaxySSI-00000000"))
        assertNull(VoiceTimerSignal.notification(clock, firing, listOf("Alarm")))
    }

    @Test fun ordinaryClockPagesAndPausedTimersAreNotEndEvents() {
        fun button(id: String, label: String) = ScreenElement(label, "$clock:id/$id", "button", "")
        val buttons = listOf(button("timer_dismiss", "关闭"), button("timer_restart", "重新开始"))
        val screen = AccessibilityScreenSnapshot(clock, "", "", listOf(timer.label), clickableElements = buttons,
            inputFields = emptyList(), scrollableRegions = emptyList(), sensitiveFlags = emptyList())
        assertEquals(timer.label, VoiceTimerSignal.screen(screen))
        assertNull(VoiceTimerSignal.screen(screen.copy(packageName = "another.app")))
        assertNull(VoiceTimerSignal.screen(screen.copy(visibleTexts = emptyList())))
        assertNull(VoiceTimerSignal.screen(screen.copy(clickableElements = buttons.take(1))))
        assertNull(VoiceTimerSignal.screen(screen.copy(clickableElements = buttons + button("timer_resume_button", "继续"))))
        assertNull(VoiceTimerSignal.screen(screen.copy(clickableElements = buttons + button("timer_pause_button", "暂停"))))
    }

    private fun start(progress: VoiceTaskProgress, state: String = "running") {
        progress.admit(timer.sourceTurnId, proposal)
        progress.timerResult(timer.sourceTurnId, AgentGoalEvidence.result(AgentDeviceIntent.action(30),
            AgentGoalEvidenceStatus.VERIFIED, state, extra = mapOf("operation_id" to timer.id, "timer_state" to state)))
    }

    @Test fun alertUpdatesOriginalRowButCanBeSpokenOnlyOnceAndOnlyOnOriginatingTurn() {
        val progress = VoiceTaskProgress("chat")
        start(progress)
        val initial = progress.drain().single()
        assertEquals("answered", initial.notice)
        progress.timerFinished(timer.copy(sourceTurnId = "rtvoice-other"), "wrong")
        progress.timerFinished(timer.copy(conversationId = "different"), "wrong")
        progress.timerFinished(timer.copy(id = "other"), "wrong")
        assertTrue(progress.drain().isEmpty())
        progress.timerFinished(timer, "elapsed")
        val alert = progress.drain().single()
        assertEquals(initial.token, alert.token)
        assertNotEquals(initial.speechKey, alert.speechKey)
        assertNull(alert.notice)
        progress.timerFinished(timer, "duplicate")
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun independentAlertsFollowTheCreationTurnRegardlessOfInspectionOrFiringOrder() {
        val progress = VoiceTaskProgress("chat")
        start(progress)
        val other = timer.copy(id = "98765432-other", seconds = 120, sourceTurnId = "rtvoice-two", timerSlot = 1)
        val result = AgentGoalEvidence.result(AgentDeviceIntent.action(120), AgentGoalEvidenceStatus.VERIFIED,
            "running", extra = mapOf("operation_id" to other.id, "timer_state" to "running",
                "timer_owner" to "true"))
        progress.admit(other.sourceTurnId, VoiceProposal("two", "phone", "two-minute timer"))
        progress.timerResult(other.sourceTurnId, result)
        progress.admit("rtvoice-inspect", VoiceProposal("query", "phone", "check two-minute timer"))
        progress.timerResult("rtvoice-inspect", result.copy(metadata = result.metadata + ("timer_owner" to "false")))
        progress.drain()
        progress.timerFinished(other, "second expired")
        progress.timerFinished(timer, "first expired")
        val alerts = progress.drain().associate { it.token to it.text }
        assertEquals(mapOf("two" to "second expired", proposal.token to "first expired"), alerts)
        assertEquals("running", progress.phoneReceipt("query")?.text)
    }

    @Test fun aRejoinedCallOnlyHearsNewFiringSignalsForTheSamePairing() {
        val destination = InboxDestination("pc", "route", "peer")
        val route = VoiceTaskRoute("pc", "route", "phone", "codex", fingerprint = "peer")
        val row = org.json.JSONObject().put("sent", 42L).put("voice_input", true)
            .put("voice_route", route.toJson())
        fun eligible(pair: InboxDestination = destination, start: Long = 10L, at: Long = 12L) =
            VoiceTimerSignal.canResumeAlert(row, pair, start, at)
        assertFalse(eligible())
        row.put("voice_timer_alert_v1", true)
        assertTrue(eligible())
        assertFalse(eligible(start = 0))
        assertFalse(eligible(at = 9))
        assertFalse(eligible(destination.copy(desktop = "other")))
        assertFalse(eligible(destination.copy(route = "other")))
        assertFalse(eligible(destination.copy(fingerprint = "new-device")))
        row.put("voice_route", route.copy(fingerprint = "").toJson())
        assertFalse(eligible())
        row.put("voice_route", route.copy(target = "desktop").toJson())
        assertFalse(eligible())
    }

    @Test fun newCallDoesNotAdoptAnOldProposalOrReissueProgress() {
        val progress = VoiceTaskProgress("chat")
        progress.resumedTimerFinished(timer.copy(conversationId = "other"), "wrong")
        progress.resumedTimerFinished(timer, "finished")
        progress.resumedTimerFinished(timer, "duplicate")
        val observed = progress.drain().single()
        assertEquals("finished", observed.text)
        assertNull(observed.notice)
        assertNull(progress.phoneReceipt(observed.token))
        assertEquals("unknown", progress.desktopStatus(observed.token))
    }

    @Test fun staleReadoutsDoNotFollowAnExpiryOrAVerifiedRemoval() {
        val retired = mutableListOf<String>()
        val progress = VoiceTaskProgress("chat") { retired.add(it) }
        start(progress)
        val first = progress.drain().single()
        assertFalse(progress.superseded(first))
        progress.admit("rtvoice-inspect", proposal.copy(token = "query"))
        progress.timerResult("rtvoice-inspect", AgentGoalEvidence.result(AgentDeviceIntent.action(30),
            AgentGoalEvidenceStatus.VERIFIED, "5s left", extra = mapOf("operation_id" to timer.id,
                "timer_state" to "running", "timer_owner" to "false")))
        assertTrue(progress.superseded(first))
        progress.timerFinished(timer, "finished")
        val readings = progress.drain().filterNot(progress::superseded)
        assertEquals("finished", readings.single().text)
        assertEquals(listOf(proposal.token, "query"), retired)
        progress.clear()
        start(progress)
        progress.admit("rtvoice-replace", proposal.copy(token = "replace"))
        progress.timerResult("rtvoice-replace", AgentGoalEvidence.result(AgentDeviceIntent.action(30),
            AgentGoalEvidenceStatus.FAILED, "failed to restart", extra = mapOf("removed_timer_id" to timer.id)))
        assertTrue(progress.superseded(first))
        progress.drain()
        progress.timerFinished(timer, "late")
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun selectionQuestionIsAReadoutNotACompletedTimer() {
        val progress = VoiceTaskProgress("chat")
        progress.admit("rtvoice-select", proposal)
        progress.timerResult("rtvoice-select", AgentGoalEvidence.result(AgentDeviceIntent.action(null, "cancel"),
            AgentGoalEvidenceStatus.BLOCKED, "which duration?", extra = mapOf("timer_selection" to "blocked")))
        val change = progress.drain().single()
        assertTrue(change.readFailure)
        assertEquals("stopped", change.notice)
        assertEquals(R.string.agent_status_blocked, change.label)
    }

    @Test fun privateQuestionsWaitForBothClockDispatchesNotTheirCountdownDurations() {
        val progress = VoiceTaskProgress("chat")
        val first = timer.sourceTurnId
        progress.admit(first, proposal)
        progress.admit("rtvoice-mail", VoiceProposal("mail", "desktop", "Read mail"))
        progress.admit("rtvoice-two", VoiceProposal("two", "phone", "Set another 2-minute timer"))
        assertTrue(progress.awaitingClockWindow())
        progress.timerResult(first, AgentGoalEvidence.result(AgentDeviceIntent.action(30),
            AgentGoalEvidenceStatus.VERIFIED, "running", extra = mapOf("operation_id" to timer.id, "timer_state" to "running")))
        assertTrue(progress.awaitingClockWindow())
        progress.phase("rtvoice-two", AgentPhase.BLOCKED)
        assertFalse(progress.awaitingClockWindow())
        assertTrue(progress.canAskMail("rtvoice-mail"))
        progress.admit("rtvoice-other", VoiceProposal("other", "phone", "open settings"))
        assertFalse(progress.awaitingClockWindow())
        progress.admit("rtvoice-three", proposal)
        assertTrue(progress.awaitingClockWindow())
        progress.clear()
        assertFalse(progress.awaitingClockWindow())
    }

    @Test fun deferredReadoutSupersedesStartAndPreservesOneReceipt() {
        val progress = VoiceTaskProgress("chat")
        start(progress)
        progress.timerFinished(timer, "elapsed")
        val alert = progress.drain().single()
        assertEquals("elapsed", alert.text)
        assertEquals("answered", alert.notice)
        assertEquals(proposal.token, alert.token)
    }

    @Test fun phoneReplaysAreLocalSnapshotsAndNeverProduceAnotherTask() {
        val progress = VoiceTaskProgress("chat")
        progress.admit("rtvoice-mail", VoiceProposal("mail", "desktop", "Read mail"))
        progress.admit(timer.sourceTurnId, proposal)
        assertTrue(progress.phonePending(proposal.token))
        assertFalse(progress.phonePending("mail"))
        start(progress)
        val started = progress.drain().single()
        assertFalse(progress.phonePending(proposal.token))
        assertSame(started, progress.phoneReceipt(proposal.token))
        assertNull(progress.phoneReceipt("mail"))
        assertNull(progress.desktopReply(proposal.token))
        progress.timerFinished(timer, "elapsed")
        val latest = progress.drain().single()
        assertSame(latest, progress.phoneReceipt(proposal.token))
        assertEquals("elapsed", latest.text)
        assertTrue(progress.drain().isEmpty())
        progress.clear()
        assertNull(progress.phoneReceipt(proposal.token))
    }

    @Test fun cancellationAndHangupPreventFurtherReadout() {
        val progress = VoiceTaskProgress("chat")
        start(progress)
        start(progress, "cancelled")
        progress.drain()
        progress.timerFinished(timer, "wrong")
        assertTrue(progress.drain().isEmpty())
        start(progress)
        progress.clear()
        progress.timerFinished(timer, "wrong")
        assertTrue(progress.drain().isEmpty())
    }
}

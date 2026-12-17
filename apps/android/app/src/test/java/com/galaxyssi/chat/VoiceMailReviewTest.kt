package com.galaxyssi.chat

import com.galaxyssi.chat.VoiceMailReview.Decision
import com.galaxyssi.chat.VoiceMailReview.Scope
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class VoiceMailReviewTest {
    private val body = "first passage\n\nsecond passage\nthird passage"
    private fun excerpt() = VoiceExcerptQuestion("rtvoice-direct-parent",
        InboxDestination("pc", "route", "fingerprint"), "Which lines?", 60_000,
        VoiceProposal("new", "desktop", "What changed?", resultOf = "original"),
        VoiceResultSelection("original", body))

    @Test fun excerptOnlyUsesExplicitPostPlaybackSelectionOnceAndRechecksTheSource() {
        for (words in listOf("第二段。", "第 2 段", "只选第二行", "Line two.", "the second paragraph", "line 2")) {
            val prompt = excerpt()
            prompt.answer(prompt.id, "整条回复", 5)
            assertTrue(prompt.played(10))
            prompt.answer(prompt.id, "整条回复", 15)
            prompt.listenerReady(20)
            prompt.answer(excerpt().id, "整条回复", 21)
            assertNull(prompt.resolve(body))
            prompt.answer(prompt.id, words, 25)
            prompt.answer(prompt.id, "整条回复", 30)
            assertEquals(words, Decision.REPLIED, prompt.result)
            assertEquals(words, "second passage", prompt.resolve(body))
            assertNull(prompt.resolve(body + " changed"))
            assertNull(prompt.resolve(null))
            assertFalse(prompt.manual)
        }
    }

    @Test fun excerptNeverTreatsAmbiguitySilenceOrManualReviewAsConsent() {
        for (words in listOf("嗯", "好", "yes", "别发整条回复", "不要选第二段", "取消", "line 0",
                "line 4", "第2段和全部", "第二段吗？", "", "手动选择", "select manually", "late", "closed")) {
            val prompt = excerpt()
            prompt.played(10)
            prompt.listenerReady(20)
            if (words == "closed") prompt.abort()
            prompt.answer(prompt.id, if (words == "late") "整条回复" else words, if (words == "late") 20_020 else 30)
            prompt.answer(prompt.id, "整条回复", 35)
            assertEquals(words, words in setOf("手动选择", "select manually"), prompt.manual)
            assertNull(words, prompt.resolve(body))
        }
    }

    @Test fun explicitWholeReplyIsBoundedAndCannotSelectAnotherReply() {
        for (words in listOf("整条回复", "Whole reply.")) {
            val prompt = excerpt()
            prompt.played(1)
            prompt.listenerReady(2)
            prompt.answer(prompt.id, words, 3)
            assertEquals("first passage\nsecond passage\nthird passage", prompt.resolve(body))
            assertNull(prompt.source.resolve("other", body, prompt.source.rows))
        }
        val long = "x".repeat(VoiceInlineInput.MAX_BYTES + 1)
        val source = VoiceResultSelection("original", long)
        assertNull(source.resolve("original", long, source.rows))
    }

    @Test fun followupUsesOnlyTheFreshCallerQuestionNotModelHistoryOrAPreviousTask() {
        val admission = VoiceTaskAdmission()
        assertNull(admission.followupText(1))
        admission.spoken(5)
        assertNull(admission.followupText(6))
        admission.desktopCaption("What changed?")
        assertEquals("What changed?", admission.followupText(7))
        admission.clockFinal("What changed in the second paragraph?")
        assertEquals("What changed in the second paragraph?", admission.followupText(8))
        assertNull(admission.followupText(46_000))
        assertEquals(VoiceTaskAdmission.Decision.DIRECT, admission.decide(
            VoiceProposal("one", "desktop", "Check again"), 9, false, true))
        assertNull(admission.followupText(10))
        admission.spoken(12)
        assertNull(admission.followupText(13))
    }

    private fun clarification() = VoiceTaskClarification("rtvoice-direct-test",
        InboxDestination("pc", "route", "fingerprint"), "Which copy?", 45_000, "proposal", "question")

    @Test fun onlyTheFreshAnswerAfterPlayoutIsReturnedAndNeverGrantsPermission() {
        val prompt = clarification()
        prompt.answer(prompt.id, "before", 0)
        assertTrue(prompt.played(10))
        prompt.answer(prompt.id, "not armed", 11)
        prompt.listenerReady(20)
        prompt.answer(clarification().id, "other", 25)
        assertNull(prompt.result)
        assertNull(prompt.reply)
        prompt.answer(prompt.id, " 只看签字的第二份。 ", 30)
        prompt.answer(prompt.id, "再发一份", 40)
        assertEquals("只看签字的第二份。", prompt.reply)
        assertEquals(Decision.REPLIED, prompt.result)
        val approval = clarification()
        approval.played(10)
        approval.listenerReady(20)
        approval.answer(approval.id, "同意查询", 22)
        assertNotEquals(Decision.APPROVE, approval.result)
    }

    @Test fun cancelledAmbiguousLateOrClosedQuestionsDoNotSupplyAnyText() {
        for (answer in listOf("取消", "", "x".repeat(97), "late", "closed")) {
            val prompt = clarification()
            prompt.played(10)
            prompt.listenerReady(20)
            if (answer == "closed") prompt.abort()
            prompt.answer(prompt.id, answer, if (answer == "late") 20_021L else 25L)
            assertNull(prompt.reply)
            assertNotEquals(Decision.REPLIED, prompt.result)
        }
    }

    @Test fun onlyAnExplicitFreshStopWithdrawsTheAskingTask() {
        for (text in listOf("取消。", "stop", "Cancel!", "no", "不同意", "过期")) {
            val prompt = clarification()
            prompt.played(10)
            prompt.listenerReady(20)
            if (text == "过期") prompt.closeFromDesktop()
            prompt.answer(prompt.id, if (text == "过期") "取消" else text, 22)
            assertEquals(text in listOf("取消。", "stop", "Cancel!"), prompt.withdraw)
            assertNull(prompt.reply)
        }
    }

    private val route = VoiceTaskRoute("pc", "route", "desktop", "codex")
    private fun request(scope: Scope = Scope.PREVIEWS) = VoiceMailReview(route.newTurn(),
        InboxDestination("pc", "route", "fingerprint"), scope, "question", 45_000)

    @Test fun playoutAloneCannotAdmitAnAnswerAndTimingsContainOnlyFirstOffsets() {
        var now = 100L
        val timing = VoiceMailReview.Timing { now }
        val review = VoiceMailReview("sensitive-turn", InboxDestination("pc", "route", "secret"),
            Scope.PREVIEWS, "private@example.com", 45_000, timing = timing)
        now += 50
        assertTrue(review.played(now))
        review.answer(review.id, "同意查询", now)
        assertNull(review.result)
        now += 30
        assertFalse(review.played(now))
        review.listenerReady(now)
        review.answer("wrong", "取消", now)
        now += 200
        review.answer(review.id, "取消", now)
        assertEquals(Decision.DECLINE, review.result)
        assertEquals("elapsed_ms=280 PLAYED_ms=50 LISTENING_ms=80 ANSWER_ms=280", timing.summary())
    }

    @Test fun missingStaleOrRepeatedListenerAcknowledgementsCannotGrantOrExtendAccess() {
        val stalled = request()
        assertTrue(stalled.played(20))
        assertEquals(Decision.ANSWER_UNAVAILABLE, stalled.await({}, { 4020 }))
        stalled.listenerReady(4021)
        stalled.answer(stalled.id, "同意查询", 4100)
        assertEquals(Decision.ANSWER_UNAVAILABLE, stalled.result)
        val review = request()
        review.listenerReady(10)
        assertTrue(review.played(20))
        review.answer(review.id, "同意查询", 30)
        assertNull(review.result)
        review.listenerReady(4020)
        review.answer(review.id, "同意查询", 4021)
        assertEquals(Decision.ANSWER_UNAVAILABLE, review.result)
        val other = request()
        assertTrue(other.played(100))
        other.listenerReady(200)
        other.answer(other.id, "同意查询", 150)
        assertNull(other.result)
        other.listenerReady(1_000)
        other.answer(other.id, "同意查询", 20_200)
        assertEquals(Decision.EXPIRED, other.result)
    }

    @Test fun sharedReviewSlotCanRecoverButDoesNotResetThePromptDeadline() {
        val review = request()
        val slot = AtomicBoolean(true)
        var elapsed = 200L
        assertTrue(review.acquire(slot, {}, { elapsed }) {
            elapsed += 2_000L
            review.answer(review.id, "同意查询", elapsed)
            if (elapsed >= 6_200) slot.set(false)
        })
        assertTrue(slot.get())
        assertNull(review.result)
        assertTrue(review.defer(Decision.NOT_VISIBLE, 12_199))
        assertFalse(review.defer(Decision.NOT_VISIBLE, 12_200))
    }

    @Test fun timeoutOrCancellationCannotStealOrReleaseAnUnrelatedReviewSlot() {
        val slot = AtomicBoolean(true)
        var elapsed = 0L
        assertFalse(request().acquire(slot, {}, { elapsed }) { elapsed += 1_000 })
        assertEquals(12_000L, elapsed)
        assertTrue(slot.get())
        val cancelled = request()
        assertFalse(cancelled.acquire(slot, {}, { elapsed }) {
            cancelled.abort(Decision.CALL_CHANGED)
            slot.set(false)
        })
        assertFalse(slot.get())
        assertEquals(Decision.CALL_CHANGED, cancelled.result)
    }

    @Test fun briefFocusLossAndMutedInputShareOneBoundedWaitBeforeSpeech() {
        val review = request()
        assertTrue(review.defer(Decision.NOT_VISIBLE, 100))
        review.answer(review.id, "同意查询", 200)
        assertNull(review.result)
        assertTrue(review.defer(Decision.MIC_OFF, 6_000))
        assertTrue(review.defer(Decision.OUTPUT_OFF, 12_099))
        assertFalse(review.defer(Decision.BUSY, 12_100))
        assertFalse(request().defer(Decision.MIC_OFF, 25_000))
        review.abort(Decision.MIC_OFF)
        assertFalse(review.played(12_200))
        assertEquals(Decision.MIC_OFF, review.result)
    }

    @Test fun resumingFocusMayAskOnceButCannotRestorePermissionOrChangeTheOwner() {
        val review = request()
        assertTrue(review.defer(Decision.BUSY, 50))
        assertTrue(review.played(2700))
        assertFalse(review.defer(Decision.NOT_VISIBLE, 2701))
        review.abort(Decision.CALL_CHANGED)
        review.answer(review.id, "同意查询", 2702)
        assertEquals(Decision.CALL_CHANGED, review.result)
        for (why in listOf(Decision.CALL_CHANGED, Decision.TARGET_CHANGED, Decision.PLAYBACK_FAILED,
            Decision.DECLINE, Decision.UNCLEAR, Decision.EXPIRED)) assertFalse(request().defer(why, 0))
        assertTrue(runCatching { request().abort(Decision.APPROVE) }.isFailure)
    }

    @Test fun promptMustFinishAndOnlyOneAnswerFromThisReviewCounts() {
        val review = request()
        review.answer(review.id, "同意查询", 10)
        assertNull(review.result)
        assertTrue(review.played(20))
        review.listenerReady(20)
        review.answer(request().id, "同意查询", 21)
        assertNull(review.result)
        review.answer(review.id, "同意 查询。", 30)
        review.answer(review.id, "取消", 31)
        assertEquals(Decision.APPROVE, review.await({}, { 32 }))
        assertFalse(review.played(50))
    }

    @Test fun accountScopeCannotExpandAndTheFirstNoEndsTheRequest() {
        for (scope in Scope.values()) {
            for (phrase in listOf("同意查询", "同意读正文", "同意查文件", "Check mail.",
                    "Read excerpts", "Find files", "可以", "同意查询但改成昨天", "同意查询？", "请说同意查询或取消")) {
                val review = request(scope)
                review.played(100)
                review.listenerReady(100)
                review.answer(review.id, phrase, 200)
                assertEquals(phrase, phrase.lowercase().trimEnd('.') in scope.answers, review.result == Decision.APPROVE)
            }
        }
        val review = request()
        review.played(100)
        review.listenerReady(100)
        review.answer(review.id, "取消。", 200)
        review.answer(review.id, "同意查询", 201)
        assertEquals(Decision.DECLINE, review.result)
    }

    @Test fun urgentQuestionsWaitForAnAcknowledgedBoundaryAndResumeTheRightAnswer() {
        val queue = VoiceReadoutQueue()
        val review = request()
        queue.add(listOf("first", "second", "third"))
        queue.add(listOf("unrelated task"))
        assertEquals("first", queue.segment())
        queue.add(listOf("private filters", "exact question"), review)
        assertNull(queue.currentReview)
        assertNull(queue.finishSegment(true))
        assertEquals("private filters", queue.segment())
        queue.add(listOf("timer alert"), urgent = true)
        assertNull(queue.finishSegment(true))
        assertEquals("exact question", queue.segment())
        assertEquals(review, queue.finishSegment(true))
        assertNull(review.result)
        assertEquals("timer alert", queue.segment())
        queue.finishSegment(true)
        assertEquals("second", queue.segment())
        queue.finishSegment(false)
        assertEquals("unrelated task", queue.segment())
    }

    @Test fun expiredOrInterruptedPromptsNeverAuthorizeAndOtherReadoutsSurvive() {
        val q = VoiceReadoutQueue()
        val review = request()
        q.add(listOf("date", "question"), review)
        q.add(listOf("timer"))
        assertNull(q.finishSegment(true))
        assertNull(q.finishSegment(false))
        assertEquals(Decision.UNAVAILABLE, review.result)
        assertFalse(review.played(10))
        assertEquals("timer", q.segment())
        q.finishSegment(true)
        val other = request()
        q.add(listOf("question"), other)
        assertSame(other, q.finishSegment(true))
        other.played(2000)
        other.listenerReady(2000)
        other.answer(other.id, "同意查询", 22_000)
        assertEquals(Decision.EXPIRED, other.result)
        val waiting = request()
        q.add(listOf("question"), waiting)
        q.clear()
        assertEquals(Decision.UNAVAILABLE, waiting.result)
        assertEquals(Decision.EXPIRED, request().await({}, { 45_001 }))
    }

    @Test fun clearingTheAudioQueuePreservesTheFirstSpecificReasonEvenBeforeTheQuestionStarts() {
        for (reason in listOf(Decision.NOT_VISIBLE, Decision.OUTPUT_OFF, Decision.CALL_CHANGED, Decision.PLAYBACK_FAILED)) {
            val review = request()
            val queue = VoiceReadoutQueue()
            queue.add(listOf("an unrelated result"))
            queue.segment()
            queue.add(listOf("scope", "question"), review)
            queue.clear(reason)
            assertTrue(queue.empty)
            review.abort()
            assertFalse(review.played(1000))
            review.answer(review.id, "同意查询", 2000)
            assertEquals(reason, review.result)
            assertNotEquals(VoiceMailReview.Issue.NO_DECISION, VoiceMailReview.Issue.local(review.result!!))
        }
    }

    @Test fun onlyBoundMailRefusalStopsReplanning() {
        val turn = route.newTurn()
        val denied = AgentActionResult("read", false, "not approved", metadata = mapOf(
            "native_tool_error" to VoiceMailReview.NOT_APPROVED,
            "native_tool_id" to AgentDesktopRemoteNativeTools.CONNECTED_INBOX))
        assertTrue(VoiceMailReview.stopsPlanning(turn, denied))
        assertFalse(VoiceMailReview.stopsPlanning("text", denied))
        assertFalse(VoiceMailReview.stopsPlanning(turn, denied.copy(success = true)))
        assertFalse(VoiceMailReview.stopsPlanning(turn, denied.copy(metadata = denied.metadata +
            ("native_tool_id" to AgentDesktopRemoteNativeTools.FILE_SEARCH))))
        assertFalse(VoiceMailReview.stopsPlanning(turn, denied.copy(metadata = denied.metadata +
            ("native_tool_error" to "network_error"))))
    }

    @Test fun explicitMailOutcomesSurviveFailureButCannotMoveToAnotherTaskOrAuthorizeWork() {
        val progress = VoiceTaskProgress("chat")
        val a = VoiceProposal("a", "desktop", "email")
        progress.admit("one", a)
        progress.admit("two", a.copy(token = "b"))
        progress.mailReview("one", true)
        assertEquals("mail_confirming", progress.desktopStatus("a", mailStatus = true))
        assertEquals("approval", progress.desktopStatus("a"))
        assertEquals("submitted", progress.desktopStatus("b", mailStatus = true))
        progress.mailIssue("one", VoiceMailReview.Issue.EXPIRED)
        progress.mailIssue("one", VoiceMailReview.Issue.LOGIN)
        progress.phase("one", AgentPhase.FAILED)
        assertEquals("mail_expired", progress.desktopStatus("a", mailStatus = true))
        assertEquals(VoiceMailReview.Issue.EXPIRED, progress.drain().single().mailIssue)
        assertEquals("failed", progress.desktopStatus("a"))
        assertFalse(progress.canAskMail("one"))
        assertNull(progress.desktopReply("a"))
        assertTrue(progress.detachForRevision("b", "two"))
        progress.admit("new", a.copy(token = "b"))
        progress.mailIssue("two", VoiceMailReview.Issue.DECLINED)
        assertEquals("submitted", progress.desktopStatus("b", mailStatus = true))
        progress.desktop("new", R.string.voice_desktop_failed)
        progress.mailIssue("new", VoiceMailReview.Issue.INTERACTION)
        assertEquals("mail_interaction_required", progress.desktopStatus("b", mailStatus = true))
        progress.phase("new", AgentPhase.CANCELLED)
        assertEquals("cancelled", progress.desktopStatus("b", mailStatus = true))
        assertNull(progress.drain().single().mailIssue)
        progress.clear()
        assertEquals("unknown", progress.desktopStatus("a", mailStatus = true))
    }

    @Test fun earlyFailureTranscriptDoesNotBecomeAReplyOrTriggerTwoNotices() {
        val progress = VoiceTaskProgress("chat")
        progress.admit("one", VoiceProposal("a", "desktop", "mail"))
        progress.mailIssue("one", VoiceMailReview.Issue.PLAYBACK)
        val failure = AgentTranscriptEntry("failure", AgentTranscriptRole.ASSISTANT, "private text", 1,
            conversationId = "chat", turnId = "one", taskId = "plan")
        progress.entries(listOf(failure))
        val notice = progress.drain().single()
        assertEquals("stopped", notice.notice)
        assertEquals(VoiceMailReview.Issue.PLAYBACK, notice.mailIssue)
        assertNull(progress.answerBody("a"))
        progress.phase("one", AgentPhase.FAILED)
        progress.entries(listOf(failure))
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun providerDiagnosticsMustBeScopedAndNeverInferredFromArbitraryText() {
        assertNull(VoiceMailReview.Issue.local(VoiceMailReview.Decision.APPROVE))
        assertEquals(VoiceMailReview.Issue.NO_OFFLINE_VOICE,
            VoiceMailReview.Issue.local(VoiceMailReview.Decision.NO_OFFLINE_VOICE))
        assertEquals(VoiceMailReview.Issue.READOUT_RESTRICTED,
            VoiceMailReview.Issue.local(VoiceMailReview.Decision.READOUT_RESTRICTED))
        assertEquals(VoiceMailReview.Issue.ANSWER_UNAVAILABLE,
            VoiceMailReview.Issue.local(VoiceMailReview.Decision.ANSWER_UNAVAILABLE))
        assertEquals(VoiceMailReview.Issue.DECLINED, VoiceMailReview.Issue.local(VoiceMailReview.Decision.DECLINE))
        assertNull(VoiceMailReview.Issue.remote("not logged in: private@example.org"))
        assertEquals(VoiceMailReview.Issue.CONNECTION, VoiceMailReview.Issue.remote("mail_login_required"))
        assertEquals(VoiceMailReview.Issue.LOGIN, VoiceMailReview.Issue.remote("mail_sign_in_required"))
        assertEquals(VoiceMailReview.Issue.INTERACTION, VoiceMailReview.Issue.remote("mail_interaction_required"))
        assertEquals(VoiceMailReview.Issue.AMBIGUOUS, VoiceMailReview.Issue.remote("mail_clue_ambiguous"))
        assertEquals(VoiceMailReview.Issue.NO_REFERENCE, VoiceMailReview.Issue.remote("mail_clue_missing"))
        assertEquals(VoiceMailReview.Issue.PARTIAL, VoiceMailReview.Issue.remote("mail_scope_partial"))
        assertEquals(VoiceMailReview.Issue.FILTER, VoiceMailReview.Issue.remote("mail_filter_invalid"))
        assertEquals(VoiceMailReview.Issue.LOOKUP_STOPPED, VoiceMailReview.Issue.remote("mail_pair_changed"))
        assertEquals(VoiceMailReview.Issue.READ, VoiceMailReview.Issue.remote("mail_source_invalid"))
        val failed = AgentActionResult("test", false, "test", metadata = mapOf(
            "native_tool_error" to "mail_interaction_required",
            "native_tool_id" to AgentDesktopRemoteNativeTools.CONNECTED_INBOX))
        assertTrue(VoiceMailReview.stopsPlanning("rtvoice-one", failed))
        assertFalse(VoiceMailReview.stopsPlanning("rtvoice-one", failed.copy(metadata = failed.metadata +
            ("native_tool_id" to AgentDesktopRemoteNativeTools.FILE_SEARCH))))
    }

    @Test fun settledQuestionCannotReopenBeforeTheFinalReceiptOrConsumeTheNextRequest() {
        val progress = VoiceTaskProgress("chat")
        progress.admit("first", VoiceProposal("a", "desktop", "mail"))
        progress.mailReview("first", true)
        assertTrue(progress.canAskMail("first"))
        progress.mailReview("first", false)
        assertFalse(progress.canAskMail("first"))
        progress.mailReview("first", true)
        assertEquals("submitted", progress.desktopStatus("a", mailStatus = true))
        progress.admit("second", VoiceProposal("b", "desktop", "mail"))
        assertTrue(progress.canAskMail("second"))
        progress.mailIssue("second", VoiceMailReview.Issue.BUSY)
        assertFalse(progress.canAskMail("second"))
    }

    @Test fun statusIsLimitedToTheActualWaitingTurn() {
        val progress = VoiceTaskProgress("chat")
        progress.admit("one", VoiceProposal("a", "desktop", "email"))
        progress.admit("two", VoiceProposal("b", "desktop", "another job"))
        progress.mailReview("one", true)
        assertEquals("approval", progress.desktopStatus("a"))
        assertEquals("submitted", progress.desktopStatus("b"))
        progress.phase("one", AgentPhase.FAILED)
        assertFalse(progress.canAskMail("one"))
        assertEquals("failed", progress.desktopStatus("a"))
        progress.clear()
        assertFalse(progress.canAskMail("two"))
    }
}

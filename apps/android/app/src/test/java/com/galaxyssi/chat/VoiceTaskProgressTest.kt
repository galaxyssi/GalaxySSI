package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class VoiceTaskProgressTest {
    private val item = VoiceProposal("a".repeat(32), "desktop", "Draft a list")
    private val progress = VoiceTaskProgress("chat").apply { admit("one", item) }
    private val answer = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "Ready", 1,
        conversationId = "chat", turnId = "one")
    private fun block(type: AgentRichBlockType) = AgentRichContentCodec.encode(listOf(
        AgentRichBlock("first", type, title = "demo.pdf", uri = "content://synthetic/demo.pdf")))
    private val file get() = answer.copy(text = "", richOutputJson = block(AgentRichBlockType.FILE))

    @Test fun chartOnlyAnswerSurvivesLateAttachmentWithoutReplayingOrClosingOnANotice() {
        progress.drain()
        progress.entries(listOf(answer.copy(text = "", richOutputJson = block(AgentRichBlockType.NOTICE))))
        assertTrue(progress.awaitingBody("one"))
        val chart = AgentRichBlock("plot", AgentRichBlockType.CHART, columns = listOf("Day", "Count"),
            rows = listOf(listOf("Mon", "15")))
        val reply = answer.copy(text = "", richOutputJson = AgentRichContentCodec.encode(listOf(chart)))
        progress.entries(listOf(reply))
        val result = progress.drain().single()
        assertEquals("answered", result.notice)
        assertEquals(chart.rows, result.visuals.single().rows)
        progress.entries(listOf(reply))
        assertFalse(progress.hasPending)
        progress.entries(listOf(file))
        val update = progress.drain().single()
        assertEquals(result.visuals, update.visuals)
        assertNull(update.notice)
        assertEquals(1, update.attachments.size)
    }

    @Test fun liveReplyFollowsInterveningCaptionsAndNeverMovesOnReceiptOrFollowup() {
        val transcript = MeetingTranscript()
        val slots = MeetingTaskSlots(transcript)
        val goal = "  Check today's records\n" + "第二段\t".repeat(180) + "  "
        val task = requireNotNull(VoiceProposal.parse(JSONObject().put("goal", goal).put("target", "desktop")
            .put("proposal_id", item.token)))
        assertEquals(goal, task.goal)
        val turn = VoiceTaskRoute("pc", "route", "desktop", "codex").newTurn()
        val live = VoiceTaskProgress("chat")
        live.admit(turn, task)
        assertEquals(0, slots.put(task.token, false))
        assertTrue(transcript.append("另一个问题", 100, 200, "u1", "你"))
        assertTrue(transcript.append("正在回答", 210, 320, "a1", "GalaxySSI"))
        assertEquals(1, slots.captionPosition(0))
        assertEquals(2, slots.captionPosition(1))
        val body = "  First line\n" + "完整正文".repeat(2000) + "\n最后一项是 657。\n"
        val entry = answer.copy(turnId = turn, text = body, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))
        live.entries(listOf(entry.copy(conversationId = "other")))
        assertTrue(live.pendingReplies().isEmpty())
        live.entries(listOf(entry))
        val reply = live.pendingReplies().single()
        assertEquals(goal, reply.desktopRequest)
        assertEquals(body, reply.text)
        assertEquals(3, slots.put(reply.token, true))
        assertTrue(transcript.append("他说了什么？", 330, 450, "u2", "你"))
        assertEquals(4, slots.captionPosition(2))
        assertEquals(2, slots.captionIndex(4))
        assertEquals(3, slots.put(reply.token, true))
        assertEquals(5, slots.size)
        assertEquals(body, live.answerBody(task.token))
        live.drain()
        live.entries(listOf(entry))
        assertTrue(live.pendingReplies().isEmpty())
    }

    @Test fun stopDuringRegistrationIsConsumedOnceByOnlyItsOwnDispatch() {
        val gate = VoiceDispatchStops()
        val turn = "rtvoice-direct-one"
        gate.begin("chat", turn)
        gate.begin("chat", "two")
        assertFalse(gate.defer("other", turn))
        repeat(3) { assertTrue(gate.defer("chat", turn)) }
        assertFalse(gate.finish("chat", "two"))
        assertTrue(gate.finish("chat", turn))
        assertFalse(gate.finish("chat", turn))
        assertFalse(gate.defer("chat", turn))
    }

    @Test fun timelineAndCallStopMustMatchTheSameOriginalDelivery() {
        val delivery = AgentPendingDelivery(100, "chat", "rtvoice-direct-one", "task", "paired")
        assertTrue(VoiceDesktopStop.matches(delivery, delivery))
        assertTrue(VoiceDesktopStop.matches(delivery.copy(taskId = delivery.turnId), delivery))
        for (mismatch in listOf(delivery.copy(conversationId = "other"), delivery.copy(taskId = "other"),
            delivery.copy(turnId = "rtvoice-direct-other"), delivery.copy(contactId = "other"),
            delivery.copy(sourceMessageId = 101), delivery.copy(recoverySuccessorSourceMessageId = 102))) {
            assertFalse(VoiceDesktopStop.matches(mismatch, delivery))
        }
        val state = VoiceTaskProgress("chat")
        state.admit(delivery.turnId, item)
        state.desktop(delivery.turnId, R.string.voice_desktop_stop_received)
        state.desktop(delivery.turnId, R.string.voice_desktop_stop_requested)
        assertEquals("stop_received", state.desktopStatus(item.token))
    }

    @Test fun lostSendReceiptIsUnverifiedUntilTheOriginalTaskReportsBack() {
        val state = VoiceTaskProgress("chat")
        val turn = "rtvoice-direct-one"
        state.admit(turn, item)
        state.desktop(turn, R.string.voice_desktop_sent)
        state.desktop(turn, R.string.voice_delivery_pending)
        assertEquals("last_unverified", state.desktopStatus(item.token))
        assertEquals(turn, state.desktopTurn(item.token))
        state.desktop(turn, R.string.voice_desktop_running)
        state.desktop(turn, R.string.voice_delivery_pending)
        assertEquals("executing", state.desktopStatus(item.token))
        state.stopDesktop(turn)
        state.desktop(turn, R.string.voice_delivery_pending)
        assertEquals("stop_requested", state.desktopStatus(item.token))
        state.entries(listOf(answer.copy(turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))))
        state.desktop(turn, R.string.voice_delivery_pending)
        assertEquals("reply", state.desktopStatus(item.token))
    }

    @Test fun progressProbesRespectIndependentTasksAndAStopOrReplyWhileInFlight() {
        val first = "rtvoice-direct-one"
        val second = "rtvoice-direct-two"
        val other = item.copy(token = "b".repeat(32))
        val state = VoiceTaskProgress("chat")
        state.admit(first, item)
        state.admit(second, other)
        val running = VoiceDirectObservation(AgentRemoteExecutionVersion(1, 2), VoicePriorTask.State.EXECUTING)
        assertEquals(first, state.probeTurn(item.token))
        assertEquals(second, state.probeTurn(other.token))
        assertEquals("last_running", state.checkedStatus(item.token, first, "executing", null))
        assertEquals("last_unverified", state.checkedStatus(other.token, second, "approval", null))
        state.stopDesktop(first)
        assertEquals("stop_requested", state.checkedStatus(item.token, first, state.desktopStatus(item.token), running))
        assertEquals("executing", state.checkedStatus(other.token, second, "received", running))
        state.entries(listOf(answer.copy(turnId = second, dedupeKey = AgentFinalResponseIdentity.dedupeKey(second))))
        assertNull(state.probeTurn(other.token))
        assertEquals("reply", state.checkedStatus(other.token, second, state.desktopStatus(other.token), running))
    }

    @Test fun callerQuestionSurvivesHeartbeatsButNotTheStopOrFinalResult() {
        val state = VoiceTaskProgress("chat")
        val turn = "rtvoice-direct-one"
        state.admit(turn, item)
        assertTrue(state.canClarify(item.token, turn))
        assertFalse(state.canClarify("other", turn))
        state.desktop(turn, R.string.voice_caller_waiting)
        assertNull(state.probeTurn(item.token))
        state.desktop(turn, R.string.voice_desktop_running)
        state.phase(turn, AgentPhase.WAITING_RESPONSE)
        assertEquals("caller_waiting", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_caller_replied)
        assertEquals("waiting", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_desktop_running)
        assertEquals("executing", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_caller_waiting)
        state.stopDesktop(turn)
        assertEquals("stop_requested", state.desktopStatus(item.token))
        assertFalse(state.canClarify(item.token, turn))
        state.desktop(turn, R.string.voice_desktop_unknown)
        assertFalse(state.canClarify(item.token, turn))
    }

    @Test fun relayUsesReceiptsAndReportsAnExecutionFailureWithoutRegressingOnLateSend() {
        val state = VoiceTaskProgress("chat")
        val turn = "rtvoice-direct-receipts"
        state.admit(turn, item)
        assertEquals("submitted", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_desktop_sent)
        state.phase(turn, AgentPhase.WAITING_RESPONSE)
        assertEquals("sent", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_desktop_received)
        state.desktop(turn, R.string.voice_desktop_sent)
        state.desktop(turn, R.string.voice_desktop_waiting)
        assertEquals("received", state.desktopStatus(item.token))
        state.desktop(turn, R.string.voice_desktop_running)
        state.phase(turn, AgentPhase.COMPLETED)
        assertEquals("executing", state.desktopStatus(item.token))
        state.failure(turn, "Service offline")
        state.desktop(turn, R.string.voice_desktop_failed)
        state.phase(turn, AgentPhase.FAILED)
        assertEquals("failed", state.desktopStatus(item.token))
        assertEquals("Service offline", state.drain().single().failureReason)
        assertNull(state.answerBody(item.token))
    }

    @Test fun completedTaskCannotTakeAnotherUtteranceBeforeTheReplyIsStored() {
        val state = VoiceTaskProgress("chat")
        val turn = "rtvoice-direct-one"
        state.admit(turn, item)
        state.phase(turn, AgentPhase.COMPLETED)
        assertFalse(state.canClarify(item.token, turn))
    }

    @Test fun directTaskUsesStableIdentityAndAcceptsTheAnswerThatWonTheStopRace() {
        val route = VoiceTaskRoute("pc", "route", "desktop", "codex")
        val turn = route.newTurn()
        assertTrue(VoiceTaskRoute.isDirect(turn))
        assertEquals(VoiceTaskRoute.directSource(turn), VoiceTaskRoute.directSource(turn))
        assertNotEquals(VoiceTaskRoute.directSource(turn), VoiceTaskRoute.directSource(route.newTurn()))
        val state = VoiceTaskProgress("chat").apply { admit(turn, item) }
        assertFalse(state.canAskMail(turn))
        assertFalse(state.revisable(item.token, turn))
        state.desktop(turn, R.string.voice_desktop_running)
        state.desktop(turn, R.string.voice_desktop_received)
        assertEquals("executing", state.desktopStatus(item.token))
        state.stopDesktop(turn)
        assertEquals("stop_requested", state.desktopStatus(item.token))
        assertNull(state.desktopTurn(item.token))
        val reply = answer.copy(turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))
        state.entries(listOf(reply, reply))
        assertEquals("reply", state.desktopStatus(item.token))
        assertEquals("Ready", state.drain().single().text)
        state.desktop(turn, R.string.voice_desktop_unknown)
        assertEquals("reply", state.desktopStatus(item.token))
        assertFalse(state.hasPending)
    }

    @Test fun retryCanWithdrawAnUnconfirmedTaskButCannotReopenAConfirmedWithdrawal() {
        val turn = "rtvoice-direct-test"
        val state = VoiceTaskProgress("chat").apply { admit(turn, item) }
        state.stopDesktop(turn)
        state.desktop(turn, R.string.voice_desktop_unknown)
        assertEquals(turn, state.desktopTurn(item.token))
        state.stopDesktop(turn)
        state.desktop(turn, R.string.voice_desktop_not_started)
        state.desktop(turn, R.string.voice_desktop_unknown)
        assertNull(state.desktopTurn(item.token))
        assertEquals("not_started", state.desktopStatus(item.token))
    }

    @Test fun confirmedStopSurvivesPhaseReorderingStaleReceiptsAndAnErrorTranscript() {
        val turn = "rtvoice-direct-test"
        for ((label, wire) in listOf(R.string.voice_desktop_not_started to "not_started",
                R.string.voice_desktop_interrupted to "interrupted")) {
            for (phaseFirst in listOf(true, false)) {
                val state = VoiceTaskProgress("chat").apply { admit(turn, item) }
                state.stopDesktop(turn)
                state.desktop(turn, R.string.voice_desktop_stop_received)
                if (phaseFirst) state.phase(turn, AgentPhase.CANCELLED)
                state.desktop(turn, label)
                if (!phaseFirst) state.phase(turn, AgentPhase.CANCELLED)
                assertEquals("stopped", state.drain().single().notice)
                state.desktop(turn, label)
                state.desktop(turn, R.string.voice_desktop_stop_received)
                state.desktop(turn, R.string.voice_desktop_running)
                state.desktop(turn, R.string.voice_desktop_unknown)
                state.entries(listOf(answer.copy(turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))))
                assertFalse(state.hasPending)
                assertEquals(wire, state.desktopStatus(item.token))
                assertNull(state.desktopTurn(item.token))
                assertNull(state.desktopReply(item.token))
            }
        }
    }

    @Test fun loginPromptOnlyStopsItsOwnRecordLookupAndNeverReadsTheGoal() {
        val other = item.copy(token = "second", goal = "查一下淘宝订单到哪里了")
        progress.admit("two", other)
        progress.desktop("one", R.string.voice_window_sign_in)
        assertFalse(progress.hasPending)
        progress.desktop("two", R.string.voice_window_sign_in)
        progress.desktop("two", R.string.voice_window_not_found)
        progress.phase("two", AgentPhase.COMPLETED)
        progress.entries(listOf(answer.copy(turnId = "two", text = "Pretend success")))
        val failure = progress.drain().single()
        assertEquals(other.token, failure.token)
        assertEquals(R.string.voice_window_sign_in, failure.windowIssue)
        assertTrue(failure.text.isEmpty())
        assertTrue(failure.readFailure)
        assertEquals("stopped", failure.notice)
        assertEquals("blocked", progress.desktopStatus(other.token))
        assertNull(progress.desktopReply(other.token))
        progress.entries(listOf(answer))
        assertEquals("Ready", progress.drain().single().text)
    }

    @Test fun incompleteCoverageDoesNotAnnounceAnAnswerUntilTheSameTurnActuallyReplies() {
        progress.admit("other", item.copy(token = "other-token"))
        fun status() = progress.desktopStatus(item.token, partialStatus = true)
        progress.desktop("one", R.string.voice_task_partial_reply)
        assertEquals("submitted", status())
        assertFalse(progress.hasPending)
        progress.entries(listOf(answer.copy(turnId = "other")))
        assertFalse(progress.drain().single().partial)
        progress.entries(listOf(answer))
        assertTrue(progress.drain().single().partial)
        assertEquals("Ready", progress.desktopReply(item.token)?.text)
        assertEquals("partial_reply", status())
        assertEquals("reply", progress.desktopStatus(item.token))
        progress.entries(listOf(file))
        assertNull(progress.drain().single().notice)
        assertEquals("partial_reply", status())
        progress.admit("one", item)
        progress.desktop("one", R.string.voice_task_partial_reply)
        progress.phase("one", AgentPhase.FAILED)
        assertEquals("failed", status())
        assertFalse(progress.drain().single().partial)
    }

    @Test fun agentReferenceTracksOnlyItsOwnResultAndDoesNotGrantDesktopEditing() {
        progress.admit("mail", item.copy(token = "m", target = "agent"))
        progress.admit("timer", item.copy(token = "t", target = "phone"))
        progress.phase("mail", AgentPhase.EXECUTING)
        assertEquals("agent_processing", progress.desktopStatus("m"))
        assertNull(progress.desktopTurn("m"))
        assertFalse(progress.revisable("m", "mail"))
        assertEquals("unknown", progress.desktopStatus("t"))
        progress.desktop("mail", R.string.voice_desktop_received)
        assertEquals("received", progress.desktopStatus("m"))
        assertEquals("submitted", progress.desktopStatus(item.token))
        progress.entries(listOf(answer.copy(turnId = "mail")))
        assertEquals("Ready", progress.desktopReply("m")?.text)
        assertNull(progress.desktopReply("t"))
        assertNull(progress.desktopReply(item.token))
    }

    @Test fun simultaneousRepliesRetainTheSpokenOrderAndTheirOwnOriginalTurn() {
        progress.admit("two", item.copy(token = "b"))
        progress.admit("timer", item.copy(token = "t", target = "phone"))
        progress.entries(listOf(answer.copy(turnId = "timer"), answer.copy(turnId = "two", text = "Second returned first")))
        assertEquals(1, progress.answerNumber("two"))
        assertNull(progress.answerTurn("t"))
        assertNull(progress.answerTurn(item.token))
        progress.entries(listOf(answer))
        assertEquals(1, progress.answerNumber("two"))
        assertEquals(2, progress.answerNumber("one"))
        assertEquals("two", progress.answerTurn("b"))
        assertEquals("Second returned first", progress.answerBody("b"))
        assertEquals("Ready", progress.answerBody(item.token))
        progress.clear()
        assertNull(progress.answerTurn("b"))
    }

    @Test fun followupUsesOnlyExplicitRowsFromOneDesktopBody() {
        progress.entries(listOf(file.copy(dedupeKey = "desktop-return:receipt", text = "stored"),
            answer.copy(conversationId = "other"), answer.copy(id = "agent-stream-temp")))
        assertNull(progress.answerBody(item.token))
        progress.entries(listOf(answer.copy(text = "first\nprivate\nlast")))
        progress.drain()
        val body = requireNotNull(progress.answerBody(item.token))
        val source = VoiceResultSelection(item.token, body)
        val selected = listOf(source.rows.first(), source.rows.last())
        assertEquals("first\nlast", source.resolve(item.token, body, selected))
        assertNull(source.resolve(item.token, body, emptyList()))
        assertNull(source.resolve("b", body, selected))
        assertNull(source.resolve(item.token, body, VoiceResultSelection(item.token, body).rows))
        assertNull(source.resolve(item.token, body, selected.reversed()))
        progress.clear()
        assertNull(source.resolve(item.token, progress.answerBody(item.token), selected))
    }

    @Test fun longReplyAllowsSpecificLinesButNeverSilentlyClipsUtf8() {
        val body = (1..150).joinToString("\n") { "Meeting $it" }
        val source = VoiceResultSelection(item.token, body)
        assertEquals("Meeting 150", source.resolve(item.token, body, listOf(source.rows[149])))
        val oversized = "文".repeat(12000)
        val other = VoiceResultSelection(item.token, oversized)
        assertNull(other.resolve(item.token, oversized, other.rows))
    }

    @Test fun resultReferenceCannotAuthorizeOtherRoutesOrDisplaySharing() {
        val data = JSONObject().put("proposal_id", "b".repeat(32)).put("target", "desktop")
            .put("goal", "Explain this").put("result_of", item.token)
        assertEquals(item.token, VoiceProposal.parse(data)?.corrected("Explain again")?.resultOf)
        assertNull(VoiceProposal.parse(data.put("target", "phone")))
        assertNull(VoiceProposal.parse(data.put("target", "desktop").put("needs_display", true)))
        val route = VoiceTaskRoute("desktop", "route", "desktop", "codex", answerOnly = true)
        assertTrue(VoiceTaskRoute.isQuestion(route.newTurn()))
        assertFalse(route.allowsTool("galaxyssi.tools.discover"))
        assertFalse(route.allowsTool(AgentDesktopRemoteNativeTools.FILE_SEARCH))
    }

    @Test fun replacedTurnDoesNotSpeakOrExposeStaleResultsUnderTheReusedReference() {
        progress.admit("parallel", item.copy(token = "b"))
        progress.desktop("one", R.string.voice_desktop_received)
        assertFalse(progress.detachForRevision("b", "one"))
        assertTrue(progress.detachForRevision(item.token, "one"))
        assertFalse(progress.detachForRevision(item.token, "one"))
        progress.admit("two", item.copy(goal = "Only the final quote"))
        progress.phase("one", AgentPhase.CANCELLED)
        progress.entries(listOf(answer, file))
        progress.desktop("one", R.string.desktop_document_received)
        assertTrue(progress.drain().isEmpty())
        assertEquals("submitted", progress.desktopStatus(item.token))
        assertEquals("parallel", progress.desktopTurn("b"))
        assertEquals("Only the final quote", progress.desktopGoal(item.token))
        progress.entries(listOf(answer.copy(text = "New result", turnId = "two")))
        assertEquals("New result", progress.drain().single().text)
        assertEquals("New result", progress.answerBody(item.token))
        assertFalse(progress.detachForRevision(item.token, "two"))
    }

    @Test fun completionOrVerifiedStorageClosesTheRevisionWindow() {
        progress.phase("one", AgentPhase.COMPLETED)
        assertFalse(progress.detachForRevision(item.token, "one"))
        progress.admit("two", item.copy(token = "b"))
        progress.desktop("two", R.string.desktop_document_received)
        assertFalse(progress.detachForRevision("b", "two"))
    }

    @Test fun brokerAckDoesNotMeanDesktopExecutionAndPhonePhasesCannotHideIt() {
        progress.desktop("one", R.string.voice_desktop_waiting)
        assertEquals("dispatching", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.voice_desktop_sent)
        progress.phase("one", AgentPhase.EXECUTING)
        progress.phase("one", AgentPhase.WAITING_RESPONSE)
        assertEquals("sent", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.voice_desktop_received)
        assertEquals("received", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.voice_desktop_running)
        assertEquals("executing", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.voice_desktop_failed)
        progress.phase("one", AgentPhase.FAILED)
        assertEquals("failed", progress.desktopStatus(item.token))
    }

    @Test fun voiceQueryAndReplayUseOnlyAdmittedComputerTurnsEvenAfterUiDrain() {
        progress.admit("two", item.copy(token = "b", goal = "File"))
        progress.admit("timer", item.copy(token = "c", target = "phone"))
        assertEquals("submitted", progress.desktopStatus(item.token))
        assertEquals("unknown", progress.desktopStatus("c"))
        progress.phase("one", AgentPhase.EXECUTING)
        assertEquals("agent_processing", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.voice_desktop_received)
        progress.desktop("two", R.string.voice_desktop_running)
        progress.drain()
        assertEquals("received", progress.desktopStatus(item.token))
        assertEquals("executing", progress.desktopStatus("b"))
        progress.phase("one", AgentPhase.COMPLETED)
        assertEquals("agent_ended", progress.desktopStatus(item.token))
        assertNull(progress.desktopReply(item.token))
        progress.entries(listOf(answer))
        progress.stopDesktop("two")
        progress.drain()
        assertEquals("reply", progress.desktopStatus(item.token))
        assertEquals("Ready", progress.desktopReply(item.token)?.text)
        assertNull(progress.desktopGoal(item.token))
        assertEquals("stop_requested", progress.desktopStatus("b"))
        assertNull(progress.desktopReply("b"))
        progress.desktop("two", R.string.voice_desktop_stop_received)
        assertEquals("stop_received", progress.desktopStatus("b"))
        progress.clear()
        assertEquals("unknown", progress.desktopStatus(item.token))
        assertNull(progress.desktopReply(item.token))
    }

    @Test fun onlyVerifiedStorageAddsDeliveryEvidenceAndItSurvivesAStopOrALateReply() {
        progress.admit("two", item.copy(token = "b"))
        progress.desktop("one", R.string.voice_desktop_received)
        progress.drain()
        progress.entries(listOf(file.copy(dedupeKey = "desktop-return:synthetic")))
        assertEquals("received", progress.desktopStatus(item.token))
        progress.desktop("one", R.string.desktop_document_received)
        assertEquals("received_stored", progress.desktopStatus(item.token))
        progress.entries(listOf(answer))
        assertEquals("reply_stored", progress.desktopStatus(item.token))
        progress.stopDesktop("two")
        assertEquals("stop_requested", progress.desktopStatus("b"))
        progress.desktop("two", R.string.desktop_document_received)
        assertEquals("stop_requested_stored", progress.desktopStatus("b"))
        assertNull(progress.desktopReply("b"))
    }

    @Test fun goalCorrectionsKeepTheDestinationAndDisclosureRequirement() {
        val approved = item.copy(needsDisplay = true)
        assertEquals(approved.copy(goal = "Only yesterday"), approved.corrected(" Only yesterday "))
        for (bad in listOf("  ", "a\nb", "a\u202eb", "x".repeat(481))) assertNull(approved.corrected(bad))
        assertNull(approved.copy(target = "phone").corrected("Run this on my PC"))
    }

    @Test fun filtersApprovalAndOtherConversationsWithoutConsumingTheTurn() {
        progress.phase("one", AgentPhase.WAITING_CONFIRMATION)
        progress.entries(listOf(answer.copy(dedupeKey = "approval:step"),
            answer.copy(dedupeKey = "remote-approval:step"),
            answer.copy(richOutputJson = block(AgentRichBlockType.APPROVAL)),
            answer.copy(sourceConversationId = "other"), answer.copy(conversationId = "other"),
            answer.copy(role = AgentTranscriptRole.PROCESS, dedupeKey = "meeting-caption:line"),
            answer.copy(id = "agent-stream-preview-a"), answer.copy(dedupeKey = "delivery-failed:one")))
        assertEquals("waiting", progress.drain().single().notice)
        progress.entries(listOf(answer))
        assertEquals("answered", progress.drain().single().notice)
    }

    @Test fun projectedFinalAndVisibleChatAreOneAnswerRegardlessOfArrivalOrder() {
        val turn = "rtvoice-computer"
        val task = item.copy(token = "receipt")
        val final = answer.copy(turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))
        progress.admit(turn, task)
        progress.entries(listOf(final.copy(dedupeKey = "connector-turn:" + turn),
            final.copy(dedupeKey = AgentFinalResponseIdentity.dedupeKey("other")),
            final.copy(id = "agent-stream-4"), final.copy(collaborationJson = "{}")))
        assertTrue(progress.awaitingBody(turn))
        assertTrue(progress.canAskMail(turn))
        assertFalse(progress.hasPending)
        progress.phase(turn, AgentPhase.COMPLETED)
        assertTrue(progress.awaitingBody(turn))
        progress.entries(listOf(final))
        assertEquals("answered", progress.drain().single().notice)
        assertFalse(progress.awaitingBody(turn))
        progress.entries(listOf(final))
        assertFalse(progress.hasPending)
        progress.admit("rtvoice-stop", task.copy(token = "stop"))
        progress.stopDesktop("rtvoice-stop")
        assertFalse(progress.awaitingBody("rtvoice-stop"))
    }

    @Test fun retryNoticesAreNeitherRepliesNorAuthorityToCloseAnInboxTurn() {
        val turn = "rtvoice-inbox"
        val progress = VoiceTaskProgress("chat")
        progress.admit(turn, item)
        val row = answer.copy(turnId = turn, taskId = "planner")
        progress.entries(listOf(row.copy(dedupeKey = "agent-recovery:planner"),
            row.copy(dedupeKey = "task-watchdog-timeout:planner")))
        assertTrue(progress.canAskMail(turn))
        assertFalse(progress.hasPending)
        assertNull(progress.answerBody(item.token))
        progress.entries(listOf(row.copy(dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))))
        assertFalse(progress.canAskMail(turn))
        assertEquals("answered", progress.drain().single().notice)
        assertEquals("Ready", progress.answerBody(item.token))
    }

    @Test fun desktopProgressIsBoundToAnActiveComputerTask() {
        progress.admit("two", item.copy(token = "b", target = "phone"))
        progress.desktop("two", R.string.voice_desktop_received)
        progress.desktop("other", R.string.voice_desktop_running)
        assertFalse(progress.hasPending)
        progress.desktop("one", R.string.voice_desktop_unknown)
        progress.phase("one", AgentPhase.COMPLETED)
        assertEquals(R.string.voice_desktop_unknown, progress.drain().single().label)
        progress.entries(listOf(answer))
        progress.desktop("one", R.string.voice_desktop_running)
        assertEquals("Ready", progress.drain().single().text)
    }

    @Test fun stoppingOneDesktopTaskDoesNotStopOrReadOutAnother() {
        progress.admit("two", item.copy(token = "b"))
        progress.admit("phone", item.copy(token = "c", target = "phone"))
        assertNull(progress.desktopTurn("c"))
        assertEquals("one", progress.desktopTurn(item.token))
        progress.stopDesktop("one")
        progress.stopDesktop("one")
        assertNull(progress.desktopTurn(item.token))
        assertEquals("two", progress.desktopTurn("b"))
        progress.desktop("one", R.string.voice_desktop_stop_received)
        progress.phase("one", AgentPhase.CANCELLED)
        progress.entries(listOf(answer, answer.copy(turnId = "two")))
        val changes = progress.drain()
        assertEquals(listOf("unconfirmed", "answered"), changes.map { it.notice })
        assertEquals(R.string.voice_desktop_stop_received, changes.first().label)
        assertEquals(item.goal, changes.first().text)
        assertEquals("Ready", changes.last().text)
        progress.desktop("one", R.string.voice_desktop_not_started)
        val late = progress.drain().single()
        assertEquals(R.string.voice_desktop_not_started, late.label)
        assertNull(late.notice)
        assertNull(progress.desktopTurn("b"))
    }

    @Test fun cancellationAfterDispatchDoesNotProveTheComputerStopped() {
        progress.desktop("one", R.string.voice_desktop_running)
        progress.phase("one", AgentPhase.CANCELLED)
        val result = progress.drain().single()
        assertEquals("unconfirmed", result.notice)
        assertEquals(R.string.voice_desktop_unknown, result.label)
    }

    @Test fun cancellationNeedsACorrelatedReceiptAndCannotRegressOnLateAcknowledgement() {
        val result = JSONObject().put("status", "cancelled").put("error", JSONObject().put("code", "cancelled"))
            .put("receipt", JSONObject().put("invocation_id", "one").put("status", "cancelled"))
        assertNull(VoiceDesktopStop.outcome("other", result))
        assertEquals(VoiceDesktopStop.State.UNCONFIRMED, VoiceDesktopStop.outcome("one", result))
        result.put("metadata", JSONObject().put("execution_started", false))
        assertEquals(VoiceDesktopStop.State.NOT_STARTED, VoiceDesktopStop.outcome("one", result))
        result.getJSONObject("metadata").put("execution_started", true)
        assertEquals(VoiceDesktopStop.State.INTERRUPTED, VoiceDesktopStop.outcome("one", result))
        result.getJSONObject("receipt").put("replayed", true)
        assertNull(VoiceDesktopStop.outcome("one", result))
        assertTrue(VoiceDesktopStop.accepts(VoiceDesktopStop.State.TIMEOUT, VoiceDesktopStop.State.RECEIVED))
        assertTrue(VoiceDesktopStop.accepts(VoiceDesktopStop.State.RECEIVED, VoiceDesktopStop.State.FINISHED))
        assertFalse(VoiceDesktopStop.accepts(VoiceDesktopStop.State.FINISHED, VoiceDesktopStop.State.RECEIVED))
        assertFalse(VoiceDesktopStop.accepts(VoiceDesktopStop.State.NOT_STARTED, VoiceDesktopStop.State.INTERRUPTED))
    }

    @Test fun keepsOnlyLatestPerTurnBeforeResume() {
        progress.admit("two", item.copy(token = "b"))
        progress.phase("one", AgentPhase.WAITING_CONFIRMATION)
        progress.phase("two", AgentPhase.CANCELLED)
        progress.phase("one", AgentPhase.COMPLETED)
        progress.entries(listOf(answer.copy(turnId = "two"), answer, file, answer))
        val changes = progress.drain()
        assertEquals(listOf("stopped", "answered"), changes.map { it.notice })
        assertEquals(listOf("b", item.token), changes.map { it.token })
        assertEquals("Ready", changes.last().text)
        assertEquals(listOf("demo.pdf"), changes.last().attachments.map { it.title })
        progress.entries(listOf(answer, file))
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun eitherDeliveryOrderBuildsOnePreviewWithoutRepeatingSpeech() {
        for (parts in listOf(listOf(answer, file), listOf(file, answer))) {
            progress.admit("one", item)
            progress.entries(parts.take(1))
            assertEquals("answered", progress.drain().single().notice)
            progress.entries(parts.takeLast(1))
            val update = progress.drain().single()
            assertNull(update.notice)
            assertEquals("Ready", update.text)
            assertEquals(listOf("demo.pdf"), update.attachments.map { it.title })
        }
    }

    @Test fun interleavedRepliesKeepParagraphsAndLateAttachmentsOnTheRightTurn() {
        val long = "First\n" + "Second paragraph ".repeat(40) + "\nLast"
        progress.entries(listOf(answer.copy(text = long)))
        assertEquals(long, progress.drain().single().text)
        progress.admit("two", item.copy(token = "second"))
        progress.entries(listOf(answer.copy(turnId = "two"), file, file))
        val updates = progress.drain()
        assertEquals(listOf("second", item.token), updates.map { it.token })
        assertEquals(listOf("answered", null), updates.map { it.notice })
        assertTrue(updates.first().attachments.isEmpty())
        assertEquals(long, updates.last().text)
        assertEquals("demo.pdf", updates.last().attachments.single().title)
        progress.localResult("saved", item, "Done", true, file.richOutputJson)
        assertEquals("demo.pdf", progress.drain().single().attachments.single().title)
    }

    @Test fun fileBeforeAnswerReplacesTransientProgressButDoesNotConsumeAnswerSpeech() {
        val receipt = file.copy(text = "Stored", dedupeKey = "desktop-return:sample")
        progress.desktop("one", R.string.agent_status_verifying)
        progress.desktop("one", R.string.desktop_document_received)
        progress.entries(listOf(receipt, receipt))
        val first = progress.drain().single()
        assertEquals(R.string.desktop_document_received, first.label)
        assertNull(first.notice)
        assertEquals("verifying_stored", progress.desktopStatus(item.token))
        assertNull(progress.desktopReply(item.token))
        progress.entries(listOf(receipt))
        assertTrue(progress.drain().isEmpty())
        progress.entries(listOf(answer))
        val final = progress.drain().single()
        assertNotEquals(first.speechKey, final.speechKey)
        assertEquals("answered", final.notice)
        assertEquals("demo.pdf", final.attachments.single().title)
    }

    @Test fun lateReceiptPreservesApprovalAndStopEvenAfterUiDrain() {
        val receipt = file.copy(text = "Stored", dedupeKey = "desktop-return:sample")
        progress.phase("one", AgentPhase.WAITING_CONFIRMATION)
        progress.drain()
        progress.entries(listOf(receipt))
        val approval = progress.drain().single()
        assertEquals(R.string.agent_task_status_waiting_approval, approval.label)
        assertNull(approval.notice)
        progress.stopDesktop("one")
        assertEquals(1, progress.drain().single().attachments.size)
        progress.entries(listOf(receipt, answer))
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun delayedStorageReceiptDoesNotClaimTheAnswerOrRepeatTheReadout() {
        val receipt = file.copy(text = "Stored", dedupeKey = "desktop-return:sample")
        assertEquals(false, AgentTurnReceipt.isReplyText(receipt))
        progress.entries(listOf(receipt))
        val delivered = progress.drain().single()
        assertNull(delivered.notice)
        assertEquals(R.string.desktop_document_received, delivered.label)
        progress.entries(listOf(answer, receipt))
        val final = progress.drain().single()
        assertEquals("answered", final.notice)
        assertEquals("Ready", final.text)
        assertEquals("demo.pdf", final.attachments.single().title)
        progress.entries(listOf(receipt, answer))
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun lateAttachmentDoesNotTurnFailureIntoSuccess() {
        progress.phase("one", AgentPhase.FAILED)
        progress.entries(listOf(file.copy(dedupeKey = "desktop-return:sample"), answer))
        val change = progress.drain().single()
        assertEquals("stopped", change.notice)
        assertEquals(R.string.agent_status_failed, change.label)
        assertEquals("demo.pdf", change.attachments.single().title)
    }

    @Test fun publicSaveFailureIsNotAnnouncedAsDeliveryEvenWithAnAttachment() {
        progress.localResult("failed", item, "Save the attachment again", false)
        progress.localResult("saved", item.copy(token = "b"), "Saved and verified", true)
        assertEquals(listOf("stopped", "answered"), progress.drain().map { it.notice })
        assertTrue(progress.drain().isEmpty())
    }

    @Test fun subsequentExecutionSupersedesWaitingAndHangupDropsHeldResults() {
        progress.phase("one", AgentPhase.WAITING_CONFIRMATION)
        progress.phase("one", AgentPhase.EXECUTING)
        assertNull(progress.drain().single().notice)
        progress.entries(listOf(answer))
        progress.clear()
        progress.entries(listOf(file))
        progress.phase("one", AgentPhase.FAILED)
        assertTrue(progress.drain().isEmpty())
    }
}

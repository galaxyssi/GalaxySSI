package com.galaxyssi.chat

import com.galaxyssi.chat.DesktopStepReceipt.Event
import com.galaxyssi.chat.DesktopToolReply.Kind
import com.galaxyssi.chat.VoiceDesktopProgress.Stage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopToolReplyTest {
    private val tool = AgentDesktopRemoteNativeTools.FILE_SEARCH
    private val version = AgentDesktopRemoteNativeTools.VERSION
    private val input = "a".repeat(64)
    private val expected = DesktopToolReply("call", tool, version, input, "private-claim")
    private val key = AgentNativeJsonCodec.sha256("call")
    private val peer = InboxDestination("pc", "route", "fingerprint")
    private val ticket = DesktopReceiptRecovery("chat", "rtvoice-test", "call", expected.binding(), 100, 30_100)

    private fun dispatched(toolId: String = tool) = JSONObject().apply {
        put("sent", 90L).put("voice_input", true).put("voice_recall", true)
        put("voice_route", VoiceTaskRoute("pc", "route", "desktop", "codex", fingerprint = "fingerprint").toJson())
        VoiceDesktopRevision.begin(this)
        DesktopStepReceipt.add(this, key, toolId, Event.DISPATCH, 100, ticket.binding)
    }

    @Test fun onlyOldProcessesCanProbeAndTheBudgetSurvivesRestarts() {
        assertNull(ticket.probe(1000))
        assertFalse(ticket.key.contains("chat"))
        assertFalse(ticket.encode().contains("private-claim"))
        assertNull(DesktopReceiptRecovery.decode(ticket.key + "0", ticket.encode()))
        val old = ticket.copy(process = "old")
        val restored = requireNotNull(DesktopReceiptRecovery.decode(ticket.key, old.encode()))
        assertEquals(old, restored)
        val (first, query) = requireNotNull(restored.probe(1000))
        assertEquals(expected.lookup(ticket.turn, ticket.chat).toString(), query.toString())
        val next = requireNotNull(DesktopReceiptRecovery.decode(ticket.key, first.encode()))
        assertNull(next.probe(31_099))
        val (second, same) = requireNotNull(next.probe(31_100))
        assertEquals(query.toString(), same.toString())
        assertNull(second.probe(40_000))
        assertTrue(second.expired(39_100))
        assertFalse(second.expired(39_099))
        assertTrue(old.expired(99))
        assertNull(old.probe(180_100))
    }

    @Test fun cannotRecheckPrivateStoppedDiscardedRepairedOrSensitiveSteps() {
        assertEquals(tool, ticket.pending(dispatched(), peer))
        for (other in listOf(peer.copy(route = "other"), peer.copy(desktop = "other"),
            peer.copy(fingerprint = "other"))) assertNull(ticket.pending(dispatched(), other))
        for (event in listOf(Event.STOP_REQUESTED, Event.STOP_RECEIVED, Event.SEND_FAILED, Event.TIMEOUT,
            Event.REPLAYED, Event.FAILED, Event.RETURNED, Event.EXPIRED, Event.INTERRUPTED, Event.NOT_STARTED)) {
            val row = dispatched()
            DesktopStepReceipt.add(row, key, tool, event, 200)
            assertNull(event.name, ticket.pending(row, peer))
        }
        for (id in listOf(AgentDesktopRemoteNativeTools.CONNECTED_INBOX, AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS,
            AgentDesktopRemoteNativeTools.WINDOW_REVIEW)) assertNull(ticket.pending(dispatched(id), peer))
        assertNull(ticket.pending(dispatched().put("voice_recall", false), peer))
        assertNull(ticket.pending(dispatched().put("voice_phase", AgentPhase.CANCELLED.name), peer))
        assertNull(ticket.copy(binding = "other").pending(dispatched(), peer))
        assertNull(ticket.copy(created = 99).pending(dispatched(), peer))
        val row = dispatched()
        assertTrue(VoiceDesktopRevision.retire(row, peer.desktop, peer.route))
        assertNull(ticket.pending(row, peer))
    }

    @Test fun unverifiedAfterRestartCanBeClarifiedButNotMarkedDelivered() {
        val row = dispatched()
        DesktopStepReceipt.markRecovering(row, key)
        DesktopStepReceipt.add(row, key, tool, Event.UNKNOWN, 200)
        assertEquals(VoicePriorTask.State.UNKNOWN, VoicePriorTask.status(DesktopStepReceipt.read(row), false))
        DesktopStepReceipt.reconcile(row, "pc", "route", payload().put("request_sha256", "wrong"), 300)
        assertTrue(DesktopStepReceipt.recovering(row, key))
        val replay = payload().apply { receipt().put("replayed", true).put("original_invocation_id", "call") }
        DesktopStepReceipt.reconcile(row, "pc", "route", replay, 400)
        DesktopStepReceipt.reconcile(row, "pc", "route", payload(), 500)
        assertFalse(DesktopStepReceipt.recovering(row, key))
        assertTrue(DesktopStepReceipt.settled(row, key))
        assertEquals(Event.REPLAYED.label, DesktopStepReceipt.recoveryLabel(row, key))
        assertEquals(VoicePriorTask.State.RETURNED, VoicePriorTask.status(DesktopStepReceipt.read(row), false))
        assertEquals(listOf(Event.DISPATCH, Event.UNKNOWN, Event.REPLAYED),
            DesktopStepReceipt.read(row).single().times.map { it.first })
        assertFalse(row.toString().contains("private"))
    }

    @Test fun interruptedVoiceToolIsNotARequestForAnotherModelPlan() {
        val step = AgentAction("write", AgentActionKind.CALL_NATIVE_TOOL, "pc", AgentRisk.LOW,
            AgentActionStatus.RUNNING, "Write", mapOf("tool_id" to AgentDesktopRemoteNativeTools.FILE_WRITE_TEXT,
                INTERNAL_TURN_ID to ticket.turn))
        fun plan(action: AgentAction) = AgentPlan("test", ScreenContext(foregroundApp = "test", pageTitle = "test"),
            emptyList(), listOf(action))
        assertTrue(DesktopReceiptRecovery.interrupted(plan(step).recoverInterruptedExecution(), ""))
        assertFalse(DesktopReceiptRecovery.interrupted(plan(step), ticket.turn))
        val text = step.copy(parameters = step.parameters + (INTERNAL_TURN_ID to "text"))
        assertFalse(DesktopReceiptRecovery.interrupted(plan(text).recoverInterruptedExecution(), ""))
        val phone = step.copy(parameters = step.parameters + ("tool_id" to "phone"))
        assertFalse(DesktopReceiptRecovery.interrupted(plan(phone).recoverInterruptedExecution(), ticket.turn))
    }

    @Test fun lookupContainsOnlyIdentityAndOriginalBinding() {
        val lookup = expected.lookup("task", "conversation")
        assertEquals(setOf("type", "call_id", "task_id", "conversation_id", "binding"),
            lookup.keys().asSequence().toSet())
        assertEquals("desktop_tool_receipt_request", lookup.getString("type"))
        assertEquals("dc53446ad664aecdb24748569ecd3add81dc9cbfc3042cb30e490574955532d0", lookup.getString("binding"))
        assertFalse(lookup.toString().contains("private-claim"))
    }

    @Test fun recoveryWaitIncludesLookupLatencyAndCannotRepeatOrExtendTheWait() {
        var left = 30_000L
        var attempts = 0
        val waits = mutableListOf<Long>()
        val done = DesktopToolReply.awaitReceipt(true, { left }, { ms ->
            waits.add(ms)
            left -= ms
            false
        }) {
            attempts++
            left -= 850L
        }
        assertFalse(done)
        assertEquals(1, attempts)
        assertEquals(listOf(24_000L, 5_150L), waits)
        assertEquals(0L, left)
    }

    @Test fun noProbeOnUnsupportedPeersShortBudgetsOrAlreadyReleasedWaiters() {
        for (enabled in listOf(true, false)) {
            for (ms in listOf(200L, 30_000L)) {
                assertTrue(DesktopToolReply.awaitReceipt(enabled, { ms }, { true }) { fail() })
                if (!enabled || ms < 6_000L) {
                    assertFalse(DesktopToolReply.awaitReceipt(enabled, { ms }, { assertEquals(ms, it); false }) { fail() })
                }
            }
        }
        var left = 9_000L
        assertFalse(DesktopToolReply.awaitReceipt(true, { left }, { left = 0L; false }) { fail() })
    }

    private fun payload(code: String? = null): JSONObject {
        val status = if (code == null) "succeeded" else "failed"
        val receipt = JSONObject().put("status", status).put("invocation_id", "call")
            .put("idempotency_key", "private-claim").put("input_sha256", input).put("replayed", false)
        val result = JSONObject().put("status", status).put("receipt", receipt)
            .put("provenance", JSONObject().put("tool_id", tool).put("tool_version", version).put("location", "desktop"))
            .put("output", JSONObject().put("filename", "private.pdf"))
        if (code != null) result.put("error", JSONObject().put("code", code))
        return JSONObject().put("type", "desktop_tool_call_result").put("call_id", "call")
            .put("invocation_id", "call").put("desktop_id", "pc").put("client_route_id", "route")
            .put("request_sha256", input).put("result", result)
    }

    private fun JSONObject.receipt() = getJSONObject("result").getJSONObject("receipt")

    @Test fun interruptedProjectCanBeSettledOnlyByTheVerifiedOriginalNegativeReceipt() {
        val proposal = "b".repeat(32)
        val id = VoiceProjectTask.TOOL
        val project = DesktopToolReply("call", id, version, input, "private-claim", proposal)
        val row = dispatched(id).also {
            it.getJSONArray("desktop_steps").getJSONObject(0).put("binding", project.binding())
        }
        val lookup = ticket.copy(binding = project.binding(), turn = VoiceProjectTask.PREFIX + "job")
        fun response(code: String) = payload(code).apply {
            getJSONObject("result").getJSONObject("provenance").put("tool_id", id)
        }
        DesktopStepReceipt.reconcile(row, "pc", "route", response("project_receipt_pending"), 200)
        assertEquals(id, lookup.pending(row, peer))
        assertFalse(DesktopStepReceipt.settled(row, key))
        val lost = response("project_record_interrupted")
        val result = lost.getJSONObject("result")
        val proof = JSONObject().put("matched_user_turn", true).put("project_reconciled_v1", true)
        result.getJSONObject("error").put("retryable", false)
        result.put("verification", JSONObject().put("status", "passed").put("evidence", proof))
        result.put("output", JSONObject().put("proposal", proposal))
        assertEquals(Kind.INVALID, project.classify(lost))
        lost.receipt().put("replayed", true).put("original_invocation_id", "call")
        proof.put("matched_user_turn", false)
        assertEquals(Kind.INVALID, project.classify(lost))
        proof.put("matched_user_turn", true)
        result.getJSONObject("output").put("proposal", "another")
        assertEquals(Kind.INVALID, project.classify(lost))
        result.getJSONObject("output").put("proposal", proposal)
        assertEquals(Kind.FAILED, project.classify(lost))
        assertEquals(R.string.voice_project_record_interrupted, VoiceProjectTask.observedFailure(result))
        DesktopStepReceipt.reconcile(row, "pc", "route", lost, 300)
        assertEquals(Event.FAILED.label, DesktopStepReceipt.recoveryLabel(row, key))
        assertNull(lookup.pending(row, peer))
        assertFalse(row.toString().contains(proposal))
    }

    @Test fun duplicateIsNotTheOutcomeAndInvalidReceiptsCannotSettleTheWaiter() {
        assertEquals(Kind.PENDING, expected.classify(payload("desktop_tool_in_progress")))
        assertEquals(Kind.INVALID, expected.classify(payload().put("invocation_id", "other")))
        assertEquals(Kind.INVALID, expected.classify(payload().put("request_sha256", "different")))
        for (field in listOf("invocation_id", "status", "input_sha256", "idempotency_key")) {
            assertEquals(field, Kind.INVALID, expected.classify(payload().apply { receipt().put(field, "other") }))
        }
        for (field in listOf("tool_id", "tool_version", "location")) {
            assertEquals(field, Kind.INVALID, expected.classify(payload().apply {
                getJSONObject("result").getJSONObject("provenance").put(field, "other")
            }))
        }
        assertEquals(Kind.RESULT, expected.classify(payload()))
        assertEquals(Kind.FAILED, expected.classify(payload("permission_denied")))
    }

    @Test fun replayMustIdentifyTheOriginalClaimAndNeverRepresentsFreshExecution() {
        val replay = payload()
        replay.receipt().put("invocation_id", "original").put("replayed", true)
        assertEquals(Kind.INVALID, expected.classify(replay))
        replay.receipt().put("original_invocation_id", "original")
        assertEquals(Kind.REPLAY, expected.classify(replay))
        replay.receipt().put("idempotency_key", "different")
        assertEquals(Kind.INVALID, expected.classify(replay))
        replay.receipt().put("idempotency_key", JSONObject.NULL)
        assertEquals(Kind.INVALID, DesktopToolReply("call", tool, version, input, "").classify(replay))
    }

    private fun pending() = JSONObject().put("voice_route", VoiceTaskRoute("pc", "route", "desktop", "codex").toJson())
        .also { DesktopStepReceipt.add(it, key, tool, Event.SENT, 100L, expected.binding()) }

    @Test fun searchScopeIsBoundToTheVerifiedStepAndKeepsOnlyCounts() {
        val row = pending()
        val output = mapOf("files" to listOf(mapOf("name" to "private-name.pdf")), "count" to 1,
            "depth_limited" to false, "truncated" to false, "unreadable" to 1)
        val partial = requireNotNull(DesktopStepReceipt.documents(tool, output))
        assertTrue(partial.incomplete)
        assertNull(DesktopStepReceipt.documents(tool, output + ("count" to 2)))
        DesktopStepReceipt.attach(row, key, tool, expected.binding(), partial)
        assertNull(DesktopStepReceipt.read(row).single().documents)
        DesktopStepReceipt.add(row, key, tool, Event.VERIFYING, 200L)
        DesktopStepReceipt.attach(row, key, tool, "different", partial)
        assertNull(DesktopStepReceipt.read(row).single().documents)
        DesktopStepReceipt.attach(row, key, tool, expected.binding(), partial)
        DesktopStepReceipt.attach(row, key, tool, expected.binding(), partial.copy(incomplete = false))
        assertEquals(partial, DesktopStepReceipt.read(row).single().documents)
        assertFalse(row.toString().contains("private-name"))
    }

    @Test fun documentCountsDoNotConflateTextMatchWithDelivery() {
        val compare = AgentDesktopRemoteNativeTools.FILE_COMPARE
        val output = mapOf("files" to listOf(mapOf("status" to "matches_text"), mapOf("status" to "unreadable")),
            "checked" to 2, "matched" to 1, "partial" to true)
        assertEquals(DesktopStepReceipt.Documents(2, 1, true), DesktopStepReceipt.documents(compare, output))
        assertNull(DesktopStepReceipt.documents(compare, output + ("matched" to 3)))
        assertNull(DesktopStepReceipt.documents(AgentDesktopRemoteNativeTools.FILE_RETURN, output))
    }

    @Test fun comparisonReceiptRetainsDecisionButNotFileMetadata() {
        val compare = AgentDesktopRemoteNativeTools.FILE_COMPARE
        val output = mapOf("files" to List(2) { mapOf("relative_path" to "private-v1.pdf") },
            "checked" to 2, "matched" to 2, "partial" to false, "selection" to "highest_version",
            "return_eligible" to true)
        val docs = requireNotNull(DesktopStepReceipt.documents(compare, output))
        assertEquals(DesktopStepReceipt.Choice.VERSION, docs.choice)
        assertEquals(DesktopStepReceipt.Choice.UNRESOLVED,
            DesktopStepReceipt.documents(compare, output + ("return_eligible" to false))?.choice)
        val row = JSONObject()
        DesktopStepReceipt.add(row, key, compare, Event.SENT, 100L, expected.binding())
        DesktopStepReceipt.add(row, key, compare, Event.VERIFYING, 200L)
        DesktopStepReceipt.attach(row, key, compare, expected.binding(), docs)
        assertEquals(docs, DesktopStepReceipt.read(row).single().documents)
        assertFalse(row.toString().contains("private-v1"))
    }

    @Test fun delayedResultCanClarifyTimeoutWithoutClaimingStorageOrRetainingData() {
        val row = pending()
        DesktopStepReceipt.add(row, key, tool, Event.TIMEOUT, 120L)
        fun deliver(data: JSONObject, at: Long = 140L) = DesktopStepReceipt.reconcile(row, "pc", "route", data, at)
        deliver(payload("desktop_tool_in_progress"))
        deliver(payload().put("client_route_id", "different"))
        deliver(payload().put("desktop_id", "different"))
        deliver(payload().put("request_sha256", "different"))
        deliver(payload().apply { remove("request_sha256") })
        deliver(payload().apply { receipt().put("idempotency_key", "different") })
        deliver(payload(), 100L + 86_400_000L)
        val initial = listOf(Event.SENT to 100L, Event.TIMEOUT to 120L)
        assertEquals(initial, DesktopStepReceipt.read(row).single().times)
        deliver(payload(), 150L)
        deliver(payload(), 160L)
        deliver(payload("denied"), 170L)
        assertEquals(initial + (Event.RETURNED to 150L), DesktopStepReceipt.read(row).single().times)
        assertFalse(row.toString().contains("private"))
    }

    @Test fun expiredBeforeStartCannotTurnIntoASuccess() {
        val row = pending()
        val expired = payload("dispatch_expired")
        expired.getJSONObject("result").put("metadata", JSONObject().put("execution_started", false))
        DesktopStepReceipt.reconcile(row, "pc", "route", expired, 150L)
        DesktopStepReceipt.reconcile(row, "pc", "route", payload(), 180L)
        assertEquals(listOf(Event.SENT, Event.EXPIRED), DesktopStepReceipt.read(row).single().times.map { it.first })
    }

    @Test fun onlyRecentInvocationsAreKeptAndOldReceiptsCannotRecreateEvictedSteps() {
        val row = pending()
        repeat(65) { DesktopStepReceipt.add(row, AgentNativeJsonCodec.sha256(it), tool, Event.RECEIVED,
            200L + it, AgentNativeJsonCodec.sha256("binding-" + it)) }
        DesktopStepReceipt.add(row, key, tool, Event.STOP_RECEIVED, 390L)
        DesktopStepReceipt.reconcile(row, "pc", "route", payload(), 400L)
        val steps = DesktopStepReceipt.read(row)
        assertEquals(64, steps.size)
        assertEquals(2, row.getInt("desktop_omitted_count"))
        assertEquals(Event.RECEIVED to 201L, steps.first().times.single())
        assertEquals(Event.RECEIVED to 264L, steps.last().times.single())
    }

    @Test fun returnReceiptAndStoredFileAreIndependentAndElapsedIsNotInferredFromWallClock() {
        val row = JSONObject()
        val transfer = AgentDesktopRemoteNativeTools.FILE_RETURN
        DesktopStepReceipt.add(row, key, transfer, Event.DISPATCH, 1000L, expected.binding())
        DesktopStepReceipt.add(row, key, transfer, Event.RETURNED, 9000L, replyMs = 431L)
        DesktopStepReceipt.add(row, key, transfer, Event.RETURNED, 9001L, replyMs = 999L)
        val returned = DesktopStepReceipt.read(row).single()
        assertEquals(431L, returned.replyMs)
        assertEquals(listOf(Event.DISPATCH, Event.RETURNED), returned.times.map { it.first })
        DesktopStepReceipt.add(row, key, transfer, Event.STORED, 9010L)
        DesktopStepReceipt.add(row, key, transfer, Event.STORED, 9020L)
        val stored = DesktopStepReceipt.read(row).single()
        assertEquals(returned.times + (Event.STORED to 9010L), stored.times)
        assertNull(DesktopStepReceipt.read(pending()).single().replyMs)
    }

    @Test fun signedPreviewDoesNotRecordDisclosureUntilAttachmentAndCannotAcceptNativeReceipts() {
        val row = JSONObject().put("voice_route", VoiceTaskRoute("pc", "route", "desktop", "codex").toJson())
        val window = AgentDesktopRemoteNativeTools.WINDOW_REVIEW
        DesktopStepReceipt.add(row, key, window, Event.PREVIEW_WINDOW, 100L)
        DesktopStepReceipt.reconcile(row, "pc", "route", payload(), 105L)
        assertEquals(Event.PREVIEW_WINDOW, DesktopStepReceipt.read(row).single().times.single().first)
        DesktopStepReceipt.add(row, key, window, Event.RETURNED, 110L, replyMs = 10L)
        val preview = DesktopStepReceipt.read(row).single()
        assertEquals(listOf(Event.PREVIEW_WINDOW, Event.RETURNED), preview.times.map { it.first })
        DesktopStepReceipt.add(row, key, window, Event.ATTACHED_WINDOW, 120L)
        assertEquals(preview.times + (Event.ATTACHED_WINDOW to 120L), DesktopStepReceipt.read(row).single().times)
    }

    @Test fun fastResultSealsTransportButAllowsVerification() {
        val events = mutableListOf<Stage>()
        val progress = VoiceDesktopProgress("chat", "fast") { events.add(it) }
        progress.track("fast")
        progress.finishTransport()
        VoiceDesktopProgress.brokerAccepted("fast")
        progress.advance(Stage.QUEUED)
        progress.advance(Stage.EXECUTING)
        progress.advance(Stage.VERIFYING)
        progress.close()
        assertEquals(listOf(Stage.VERIFYING), events)
    }

    @Test fun brokerCallbacksAreScopedMonotonicAndIgnoredAfterClose() {
        val a = mutableListOf<Stage>()
        val b = mutableListOf<Stage>()
        val first = VoiceDesktopProgress("chat", "one") { a.add(it) }
        val second = VoiceDesktopProgress("chat", "two") { b.add(it) }
        try {
            first.track("packet1")
            second.track("packet2")
            VoiceDesktopProgress.brokerAccepted("packet1")
            first.advance(Stage.QUEUED)
            VoiceDesktopProgress.brokerAccepted("packet1")
            first.advance(Stage.RECEIVED)
            second.advance(Stage.EXECUTING)
            second.close()
            VoiceDesktopProgress.brokerAccepted("packet2")
            second.advance(Stage.UNKNOWN)
            assertEquals(listOf(Stage.SENT, Stage.RECEIVED), a)
            assertEquals(listOf(Stage.EXECUTING), b)
        } finally {
            first.close()
            second.close()
        }
    }
}

package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteCodexTimelineTest {
    @Test fun onlyExplicitSendsIncludeTheDesktopDraft() {
        assertFalse(DraftMode.PHONE.applyTo(JSONObject()).has("draft_mode"))
        assertEquals("merge", DraftMode.MERGE.applyTo(JSONObject()).getString("draft_mode"))
        val view = RemoteCodexTimeline()
        view.awaitDot("mobile", DraftMode.SEPARATE)
        assertEquals("separate", view.requestedMode.applyTo(JSONObject()).getString("draft_mode"))
        view.editDot("changed")
        assertFalse(view.waitingToSendDot)
        assertEquals(DraftMode.PHONE, view.requestedMode)
    }

    @Test fun mergedSteerNeedsBothTheCorrectTurnAndPhoneSuffix() {
        val turn = RemoteCodexTurn("m", "phone", followup = true, mode = DraftMode.MERGE)
        assertTrue(turn.accept(JSONObject().put("request_id", "m").put("op", "steered").put("turn_id", "t")))
        assertTrue(turn.owns(CodexEntry("t:2", "user", "pc\r\n\r\nphone\n")))
        assertFalse(turn.owns(CodexEntry("t:1", "user", "phone")))
        assertFalse(turn.owns(CodexEntry("x:2", "user", "pc\n\nphone")))
    }

    @Test fun confirmedFirstSendRestoresOnlyTheUnsentPhoneDraft() {
        val turn = RemoteCodexTurn("s", "phone", mode = DraftMode.SEPARATE)
        assertTrue(turn.accept(JSONObject().put("request_id", "s").put("op", "error")
            .put("code", "native_draft_partial")))
        assertEquals("phone", turn.unsentDraft(""))
        assertNull(turn.unsentDraft("new draft"))
    }
    @Test fun followUpsKeepTheOriginalReceiptAndCanFinishOutOfOrder() {
        val requests = RemoteCodexTurns()
        val view = RemoteCodexTimeline()
        val original = RemoteCodexTurn("first", "start")
        requests.add("new", original)
        assertEquals("first", requests.steering("new", view)!!.getString("parent_request"))
        val early = RemoteCodexTurn("second", "more", followup = true)
        requests.add("new", early)
        requests.move("new", "chat")
        assertEquals("chat", requests.threadFor("second"))
        assertTrue(original.accept(JSONObject().put("request_id", "first").put("op", "running").put("turn_id", "t")))
        assertEquals("t", requests.steering("chat", view)!!.getString("expected_turn"))
        val later = RemoteCodexTurn("third", "extra", followup = true)
        requests.add("chat", later)
        val ack = JSONObject().put("op", "steered").put("turn_id", "t").put("request_id", "third")
        assertFalse(early.accept(ack))
        assertTrue(later.accept(ack))
        assertFalse(later.accept(ack.put("op", "received")))
        assertTrue(early.accept(JSONObject().put("request_id", "second").put("op", "error")
            .put("code", "steer_stale")))
        assertEquals("more", early.unsentDraft(""))
        assertNull(early.unsentDraft("new draft"))
        assertSame(original, requests["chat"])
        assertTrue(original.pending)
        assertFalse(later.pending)
        assertFalse(later.owns(CodexEntry("t:1", "user", "start")))
        assertTrue(later.owns(CodexEntry("t:3", "user", "extra\r\n")))
        assertTrue(original.accept(JSONObject().put("request_id", "first").put("op", "done")
            .put("turn_id", "t").put("text", "final")))
        assertEquals("final", original.reply)
    }

    @Test fun busyHistoryAllowsSteeringButNeverReusesTheLastTurnForNewWorkOrDot() {
        val requests = RemoteCodexTurns()
        val view = RemoteCodexTimeline()
        view.merge(page("t:a" to "working").put("busy", true).put("active_turn", "t"), false)
        view.merge(page("prev:a" to "old").put("active_turn", "prev"), true)
        assertEquals("t", requests.steering("chat", view)!!.getString("expected_turn"))
        assertNull(requests.steering(DOT, view))
        val first = RemoteCodexTurn("d1", "one", "target")
        val second = RemoteCodexTurn("d2", "two", "target")
        requests.add(DOT, first)
        requests.add(DOT, second)
        requests.remove(DOT, second)
        assertSame(first, requests[DOT])
        requests.add("chat", RemoteCodexTurn("new", "next"))
        assertFalse(requests.steering("chat", view)!!.has("expected_turn"))
        view.merge(page("t:a" to "done"), false)
        requests.clear()
        assertNull(requests.steering("chat", view))
    }

    @Test fun quotaResponseIsLocalAndFinalWithoutCreatingATurn() {
        val turn = RemoteCodexTurn("request", "/usage")
        val reply = JSONObject().put("op", "limits").put("text", "81% remaining")
        assertFalse(turn.accept(reply.put("request_id", "other")))
        assertTrue(turn.accept(reply.put("request_id", "request")))
        assertFalse(turn.pending)
        assertFalse(turn.needsProof)
        assertFalse(turn.restoreDraft)
        assertFalse(turn.accept(reply.put("op", "error")))
        assertEquals("81% remaining", turn.reply)
    }

    @Test fun lateReceiptResolvesOnlyTheNewTurnEvenOnAnUnchangedPage() {
        val view = RemoteCodexTimeline()
        val prompt = "\u63d0\u4ea4\u65b0\u7684PR"
        val turn = RemoteCodexTurn("request", prompt)
        val history = page("old:u:0" to "$prompt\n", "new:u:0" to "$prompt\r\n", "next:a:0" to "later")
        for (i in 0..1) history.getJSONArray("items").getJSONObject(i).put("role", "user")
        view.merge(history, false)
        assertTrue(turn.accept(JSONObject().put("op", "error").put("request_id", "request").put("code", "native_verify")))
        assertNull(turn.unsentDraft(""))
        val query = view.query(false, turn = turn)
        assertEquals("request", query.getString("verify_request"))
        assertFalse(query.has("text"))
        assertFalse(view.query(true, turn = turn).has("verify_request"))
        val result = JSONObject().put("unchanged", true)
        assertFalse(turn.reconcile(result, view))
        assertFalse(turn.reconcile(result.put("verified_request", "wrong").put("verified_turn", "old"), view))
        assertFalse(turn.reconcile(result.put("verified_request", "request").put("verified_turn", "missing"), view))
        assertFalse(turn.reconcile(result.put("verified_turn", "next"), view))
        assertTrue(turn.reconcile(result.put("verified_turn", "new"), view))
        assertFalse(turn.owns(view.items[0]))
        assertTrue(turn.owns(view.items[1]))
        assertEquals(2, view.items.count { it.role == "user" })
    }

    @Test fun historyCanReplaceBubbleBeforeRunningButCannotCompleteExecution() {
        val turn = RemoteCodexTurn("request", "same")
        val view = RemoteCodexTimeline()
        val event = page("new:u:0" to "same\n").put("busy", true)
            .put("verified_request", "request").put("verified_turn", "new")
        event.getJSONArray("items").getJSONObject(0).put("role", "user")
        view.merge(event, false)
        assertFalse(turn.reconcile(event, view))
        assertTrue(turn.pending)
        assertTrue(turn.owns(view.items.single()))
        assertFalse(view.query(false, turn = turn).has("verify_request"))
        assertFalse(turn.accept(JSONObject().put("op", "running").put("request_id", "request").put("turn_id", "old")))
        assertTrue(turn.accept(JSONObject().put("op", "unknown").put("request_id", "request")))
        assertTrue(turn.reconcile(JSONObject().put("unchanged", true), view))
        assertEquals("unknown", turn.phase)
    }

    @Test fun receiptCannotHideAnUnsentDraft() {
        val turn = RemoteCodexTurn("request", "text")
        val view = RemoteCodexTimeline()
        val event = page("new:u:0" to "text").put("verified_request", "request").put("verified_turn", "new")
        event.getJSONArray("items").getJSONObject(0).put("role", "user")
        view.merge(event, false)
        assertTrue(turn.accept(JSONObject().put("request_id", "request").put("op", "error").put("code", "offline")))
        assertFalse(view.query(false, turn = turn).has("verify_request"))
        assertFalse(turn.reconcile(event, view))
        assertFalse(turn.owns(view.items.single()))
        assertEquals("text", turn.unsentDraft(""))
    }

    @Test fun lateDotFailureIsRestoredOnlyToTheSendingTarget() {
        val target = "a".repeat(64)
        val turn = RemoteCodexTurn("one", "draft", target)
        assertTrue(turn.accept(JSONObject().put("request_id", "one").put("op", "error").put("code", "dot_closed")))
        assertFalse(turn.matchesEditor(DOT, ""))
        assertFalse(turn.matchesEditor(DOT, "b".repeat(64)))
        assertTrue(turn.matchesEditor(DOT, target))
        assertEquals(DOT + target, turn.draftKey(DOT))
        assertEquals("draft", turn.unsentDraft(""))
        assertNull(turn.unsentDraft("new message"))
        assertEquals("thread", RemoteCodexTurn("two", "draft").draftKey("thread"))
    }

    @Test fun failedOriginalThreadSendRestoresOnlyAnEmptyDraftBeforeAcknowledgement() {
        val prompt = "  \u63d0\u4ea4\u65b0\u7684PR\n"
        fun failure() = JSONObject().put("request_id", "one").put("op", "error").put("code", "native_target")
        val turn = RemoteCodexTurn("one", prompt)
        assertTrue(turn.accept(failure()))
        assertEquals(prompt, turn.unsentDraft(null))
        assertEquals(prompt, turn.unsentDraft(""))
        assertNull(turn.unsentDraft("newer text"))
        val acknowledged = RemoteCodexTurn("one", prompt)
        assertTrue(acknowledged.accept(failure().put("turn_id", "started")))
        assertNull(acknowledged.unsentDraft(""))
    }

    @Test fun draftOrPendingSendSkipsVisionAndFailedEditorKeepsPhoneText() {
        val timeline = RemoteCodexTimeline()
        assertFalse(timeline.query(false, wantHint = false).has("prompt_hint"))
        assertTrue(timeline.query(false, wantHint = true).getBoolean("prompt_hint"))
        assertFalse(timeline.query(true).has("prompt_hint"))
        for (code in listOf("native_write", "native_button")) {
            val turn = RemoteCodexTurn("req", "phone text")
            assertTrue(turn.accept(JSONObject().put("request_id", "req").put("op", "received")))
            assertTrue(turn.accept(JSONObject().put("request_id", "req").put("op", "error").put("code", code)))
            assertEquals(code, turn.failureCode)
            assertTrue(turn.restoreDraft)
            assertFalse(turn.pending)
        }
    }

    @Test fun oldDesktopQuestionRepliesShowAnswersNotProtocolOrIdentifiers() {
        val view = RemoteCodexTimeline()
        val replies = JSONArray().put(JSONObject().put("answer", "first").put("questionItemId", "hidden"))
            .put(JSONObject().put("answer", "second"))
        val tag = "send_user_message_question_reply"
        val raw = "<$tag>\n$replies\n</$tag>"
        val batch = page("1" to raw, "2" to "example: $raw", "3" to raw,
            "4" to "<$tag>invalid</$tag>", "5" to replies.toString())
        listOf(0, 1, 3, 4).forEach { batch.getJSONArray("items").getJSONObject(it).put("role", "user") }
        view.merge(batch, false)
        assertEquals(listOf("first\n\nsecond", "example: $raw", raw, replies.toString()), view.items.map { it.text })
    }

    @Test fun recoveredPollClearsReadErrorsIndependentlyOfUnsentDraft() {
        val view = RemoteCodexTimeline()
        val turn = RemoteCodexTurn("send", "unsent")
        view.merge(page("first" to "ok"), false)
        assertFalse(view.readFailed())
        assertEquals(1500L, view.retryDelay)
        assertTrue(view.readFailed())
        assertTrue(turn.accept(JSONObject().put("request_id", "send").put("op", "error").put("code", "offline")))
        view.merge(JSONObject().put("unchanged", true), false)
        assertFalse(view.readFailed())
        assertTrue(turn.restoreDraft)
        assertEquals("offline", turn.failureCode)
        assertFalse(turn.pending)
    }

    @Test fun lateSuggestionDoesNotReplacePhoneDraftOrAnOutstandingSend() {
        val view = RemoteCodexTimeline()
        view.merge(page("first" to "answer"), false)
        assertEquals("", view.availableHint(true, false))
        view.merge(JSONObject().put("unchanged", true).put("prompt_hint", "next step"), false)
        assertEquals("", view.availableHint(false, false))
        assertEquals("", view.availableHint(true, true))
        assertEquals("next step", view.availableHint(true, false))
        view.merge(JSONObject().put("unchanged", true), false)
        assertEquals("next step", view.promptHint)
        view.merge(page("new" to "new response"), false)
        assertEquals("", view.promptHint)
    }

    @Test fun queueHeartbeatsKeepRequestAliveAndUncertainClicksNeverRestoreDraft() {
        fun event(op: String) = JSONObject().put("request_id", "one").put("op", op)
        val turn = RemoteCodexTurn("one", "do it")
        assertTrue(turn.accept(event("queued")))
        val progress = turn.progress
        assertTrue(turn.accept(event("queued")))
        assertTrue(turn.progress > progress)
        assertFalse(turn.accept(event("queued").put("request_id", "another")))
        assertTrue(turn.accept(event("error").put("code", "native_verify")))
        assertFalse(turn.restoreDraft)
        val blocked = RemoteCodexTurn("one", "hold")
        assertTrue(blocked.accept(event("error").put("code", "native_draft")))
        assertTrue(blocked.restoreDraft)
        val active = RemoteCodexTurn("one", "sent")
        assertTrue(active.accept(event("running").put("turn_id", "a")))
        assertTrue(active.accept(event("error").put("code", "project_unavailable")))
        assertFalse(active.restoreDraft)
    }

    @Test fun fastRefreshOnlyPollsVisibleActiveThreadsBetweenFullPasses() {
        val rows = listOf("completed", "input", "approval", "running", "queued", "input", "failed")
        assertEquals(listOf("input", "approval", "running", "queued"),
            RemoteCodexPolling.threads(rows, false) { it })
        assertEquals(rows.distinct(), RemoteCodexPolling.threads(rows, true) { it })
        assertTrue(RemoteCodexPolling.threads(rows, false) { "completed" }.isEmpty())
        assertEquals(24, RemoteCodexPolling.threads((1..30).map { it.toString() }, false) { "input" }.size)
        assertEquals(4000L, RemoteCodexPolling.SIDEBAR_MS)
    }

    @Test fun historyRefreshSlowsDownAfterCompletion() {
        for (state in listOf("input", "approval", "running", "sent", "queued")) {
            assertEquals(1000L, RemoteCodexPolling.historyDelay(false, state))
        }
        assertEquals(1000L, RemoteCodexPolling.historyDelay(true, ""))
        assertEquals(2000L, RemoteCodexPolling.historyDelay(false, "completed"))
    }

    @Test fun suggestionIsSeparateFromHistoryAndNeverChangesPhoneInput() {
        val view = RemoteCodexTimeline()
        assertTrue(view.query(false).getBoolean("prompt_hint"))
        assertFalse(view.query(true).has("prompt_hint"))
        view.merge(page("a" to "desktop input").put("prompt_hint", "one"), false)
        val phone = RemoteCodexTurn("one", "phone input")
        view.merge(JSONObject().put("unchanged", true).put("prompt_hint", "two"), false)
        assertEquals("two", view.promptHint)
        assertEquals("desktop input", view.items.single().text)
        view.merge(page("b" to "older"), true)
        assertEquals("two", view.promptHint)
        view.merge(JSONObject().put("unchanged", true).put("prompt_hint", ""), false)
        assertEquals("", view.promptHint)
        assertEquals("phone input", phone.prompt)
    }

    @Test fun dotTapDuringOpenDispatchesOnceOnlyAfterTheCompletePage() {
        val view = RemoteCodexTimeline()
        view.dotQuery(false, activate = true)
        assertTrue(view.openingDot)
        view.awaitDot("hello")
        assertTrue(view.waitingToSendDot)
        assertNull(view.dotMessage("hello"))
        fun part(n: Int) = page("row$n" to "body").put("dot_target", "first")
            .put("parts", 2).put("part", n)
        assertNull(view.dotPage(part(1)))
        assertNull(view.dotPage(part(0).put("dot_target", "other")))
        assertTrue(view.waitingToSendDot)
        view.mergeDot(view.dotPage(part(0))!!, false)
        assertTrue(view.finishDotOpen("hello", ""))
        assertFalse(view.openingDot)
        assertFalse(view.waitingToSendDot)
        assertEquals("first", view.dotMessage("hello")!!.getString("dot_target"))
        assertFalse(view.finishDotOpen("hello", ""))
    }

    @Test fun dotEditOrLostConnectionCannotDeferASendToALaterPoll() {
        for (edit in listOf(true, false)) {
            val view = RemoteCodexTimeline()
            view.dotQuery(false, activate = true)
            view.awaitDot("original")
            if (edit) {
                view.editDot("different")
                view.editDot("original")
            } else view.dotReadFailed()
            assertFalse(view.waitingToSendDot)
            view.mergeDot(page().put("dot_target", "first"), false)
            assertFalse(view.finishDotOpen("original", ""))
        }
    }

    @Test fun targetlessDotSnapshotMustStillMatchWhenTheRouteBecomesAvailable() {
        val view = RemoteCodexTimeline()
        view.mergeDot(page("row" to "old"), false)
        view.dotQuery(false, activate = true)
        view.awaitDot("draft")
        assertFalse(view.finishDotOpen("draft", "rev"))
        view.awaitDot("draft")
        view.dotQuery(false, activate = true)
        view.mergeDot(JSONObject().put("unchanged", true).put("dot_target", "ready"), false)
        assertTrue(view.finishDotOpen("draft", "rev"))
        val changed = RemoteCodexTimeline()
        changed.mergeDot(page("row" to "old"), false)
        changed.awaitDot("draft")
        changed.dotQuery(false, activate = true)
        changed.mergeDot(page("new" to "different").put("dot_target", "other").put("revision", "new"), false)
        assertFalse(changed.finishDotOpen("draft", "rev"))
    }

    @Test fun dotActivationIsNeverPartOfPollingOrLoadingOlderMessages() {
        val view = RemoteCodexTimeline()
        assertTrue(view.dotQuery(false, true).getBoolean("activate"))
        assertFalse(view.dotQuery(false).getBoolean("activate"))
        assertFalse(view.dotQuery(true, true).getBoolean("activate"))
    }

    @Test fun dotHintsCanChangeWithoutNewMessagesButNeverReplaceADraft() {
        val view = RemoteCodexTimeline()
        assertTrue(view.dotQuery(false, wantHint = true).getBoolean("prompt_hint"))
        assertFalse(view.dotQuery(true, wantHint = true).has("prompt_hint"))
        assertTrue(view.dotMessage("test") == null)
        view.mergeDot(page("a" to "old").put("dot_target", "first"), false)
        assertFalse(view.mergeDot(JSONObject().put("unchanged", true).put("dot_target", "first")
            .put("prompt_hint", "Check the next step"), false))
        assertEquals("Check the next step", view.availableHint(true, false))
        assertEquals("", view.availableHint(false, false))
        assertEquals("", view.availableHint(true, true))
        assertFalse(view.mergeDot(page("b" to "other").put("dot_target", "other"), false))
        val message = view.dotMessage(" My own prompt ")!!
        assertEquals(" My own prompt ", message.getString("text"))
        assertEquals("first", message.getString("dot_target"))
        assertFalse(message.has("prompt_hint"))
        assertTrue(view.dotMessage(" ") == null)
        assertEquals("first", view.dotQuery(false).getString("dot_target"))
    }

    @Test fun dotReadFailureClearsOnlyStaleHintsAndKeepsTheSendTarget() {
        val view = RemoteCodexTimeline()
        assertFalse(view.canSendDot)
        view.mergeDot(page("b" to "current").put("dot_target", "first").put("prompt_hint", "old"), false)
        view.dotReadFailed()
        assertEquals("", view.promptHint)
        assertTrue(view.canSendDot)
        val msg = view.dotMessage("unsent draft")!!
        assertEquals("first", msg.getString("dot_target"))
        assertTrue(msg.getBoolean("reopen"))
        assertEquals("current", view.items.single().text)
    }

    @Test fun dotPullCollectsReorderedPacketsOnceAndKeepsOlderRowsOnUpdate() {
        val view = RemoteCodexTimeline()
        fun window(key: String) = page(key to key).put("dot_target", "first").put("dot_window", true)
        view.mergeDot(window("c").put("before", "row:anchor"), false)
        val pull = view.dotQuery(true)
        assertEquals(30, pull.getInt("page_size"))
        assertTrue(pull.getBoolean("pull"))
        assertEquals("rev", pull.getString("revision"))
        assertFalse(view.dotQuery(false).has("pull"))
        val end = window("b").put("parts", 2).put("part", 1)
        assertNull(view.dotPage(end))
        assertNull(view.dotPage(end))
        assertNull(view.dotPage(window("x").put("dot_target", "other").put("parts", 2).put("part", 0)))
        val complete = view.dotPage(window("a").put("parts", 2).put("part", 0))!!
        assertTrue(view.mergeDot(complete, true))
        assertEquals(listOf("a", "b", "c"), view.items.map { it.key })
        assertFalse(view.hasOlder)
        view.mergeDot(page("c" to "fresh", "d" to "reply").put("dot_target", "first")
            .put("revision", "new").put("dot_window", true), false)
        assertEquals(listOf("a", "b", "fresh", "reply"), view.items.map { it.text })
    }

    @Test fun incompleteDotPacketsNeverReplaceTheLastGoodPage() {
        val view = RemoteCodexTimeline()
        val key = "a".repeat(32)
        view.mergeDot(page("old" to "saved").put("dot_target", "first"), false)
        fun packet(n: Int, id: Int = n) = page("$key:$id" to "line$n")
            .put("dot_target", "first").put("dot_count", 3).put("dot_window", true)
            .put("part", n).put("parts", 3)
        view.dotQuery(false)
        assertNull(view.dotPage(packet(2)))
        assertNull(view.dotPage(packet(0)))
        assertNull(view.dotPage(packet(2)))
        assertNull(view.dotPage(packet(1).put("before", "different")))
        assertNull(view.dotPage(packet(1).put("dot_count", 4)))
        assertNull(view.dotPage(packet(1, 2)))
        assertEquals("saved", view.items.single().text)
        view.dotReadFailed()
        view.dotQuery(false)
        assertNull(view.dotPage(packet(1)))
        assertNull(view.dotPage(packet(2)))
        view.mergeDot(view.dotPage(packet(0))!!, false)
        assertEquals("line0line1line2", view.items.single().text)
    }

    @Test fun dotRendersWholeMarkdownBeforeTablesAndKeepsTheNextRowSeparate() {
        val view = RemoteCodexTimeline()
        val a = "a".repeat(32)
        val b = "b".repeat(32)
        val data = page("$a:0" to "See [Site](<https://ex", "$a:1" to "ample.org/a(b)>)",
            "$a:2" to "[[\"column\"]]", "$a:3" to "after", "$b:0" to "after")
            .put("dot_count", 5).put("dot_window", true).put("dot_partial", true)
        data.getJSONArray("items").getJSONObject(2).put("role", "dotTable")
        view.mergeDot(view.dotPage(data)!!, false)
        assertTrue(view.dotPartial)
        val parts = AgentInlineMarkdown.parse(view.items.first().text)
        assertEquals("https://example.org/a(b)", parts.single { it.style == AgentInlineStyle.LINK }.url)
        assertEquals(listOf("dotTable", "assistant", "assistant"), view.items.drop(1).map { it.role })
        assertTrue(view.dotPartial)
        view.mergeDot(JSONObject().put("unchanged", true), false)
        assertTrue(view.dotPartial)
        view.mergeDot(data.put("dot_partial", false), false)
        assertFalse(view.dotPartial)
        assertNull(view.dotPage(data.put("dot_count", 6)))
        assertNull(view.dotPage(data.put("dot_count", 5).apply {
            getJSONArray("items").getJSONObject(1).put("key", "$a:9")
        }))
    }

    @Test fun dotReloadDoesNotMergeSnapshotsOrDuplicateMessages() {
        val view = RemoteCodexTimeline()
        assertTrue(view.mergeDot(page("b" to "newest").put("before", "b"), false))
        assertTrue(view.hasOlder)
        assertEquals("b", view.query(true).getString("before"))
        assertTrue(view.mergeDot(page("a" to "older"), true))
        assertFalse(view.mergeDot(JSONObject().put("unchanged", true), false))
        assertEquals(listOf("older", "newest"), view.items.map { it.text })
        assertTrue(view.mergeDot(page("b" to "replaced").put("revision", "next"), false))
        assertFalse(view.mergeDot(page("a" to "stale"), true))
        assertEquals(listOf("replaced"), view.items.map { it.text })
        assertFalse(view.hasOlder)
    }

    @Test fun emptyDotSnapshotClearsTheLastConversation() {
        val view = RemoteCodexTimeline()
        view.mergeDot(page("a" to "old"), false)
        view.mergeDot(page().put("revision", "empty"), false)
        assertTrue(view.items.isEmpty())
        assertEquals("empty", view.query(false).getString("revision"))
    }

    @Test fun nativeInputAndApprovalReplaceTheSpinnerEvenDuringStreaming() {
        for (phase in listOf(null, "sent", "queued", "running", "stream", "unknown")) {
            assertEquals("input", remoteCodexState("input", phase))
            assertEquals("approval", remoteCodexState("approval", phase))
        }
    }

    @Test fun spinnerOnlyRepresentsActualWorkAndClearsAfterCompletion() {
        assertEquals("sent", remoteCodexState("", "sent"))
        assertEquals("queued", remoteCodexState("", "queued"))
        assertEquals("running", remoteCodexState("", "running"))
        assertEquals("running", remoteCodexState("", "stream"))
        assertEquals("running", remoteCodexState("running", null))
        assertEquals("completed", remoteCodexState("completed", "done"))
        assertEquals("interrupted", remoteCodexState("interrupted", null))
    }

    @Test fun waitingForUserSurvivesHistoryLoadAndClearsOnResumption() {
        val view = RemoteCodexTimeline()
        view.merge(page("q" to "Question").put("busy", true).put("state", "input"), false)
        view.merge(page("old" to "Older text").put("state", "completed"), true)
        assertEquals("input", remoteCodexState(view.state, "stream"))
        view.merge(page("q" to "Question").put("busy", true).put("state", "running"), false)
        assertEquals("running", remoteCodexState(view.state, null))
    }

    private fun page(vararg entries: Pair<String, String>, cursor: String = "") = JSONObject()
        .put("cursor", cursor).put("revision", "rev")
        .put("items", JSONArray().apply {
            for ((key, text) in entries) put(JSONObject().put("key", key).put("role", "assistant").put("text", text))
        })

    @Test fun newerPagesKeepOlderHistoryAndReplacePartialText() {
        val view = RemoteCodexTimeline()
        view.merge(page("b" to "second", "c" to "par", cursor = "old"), false)
        assertEquals("old", view.query(true).getString("cursor"))
        view.merge(page("a" to "first", "b" to "second"), true)
        view.merge(page("c" to "partial", "d" to "last", cursor = "new"), false)
        assertEquals(listOf("first", "second", "partial", "last"), view.items.map { it.text })
        assertFalse(view.hasOlder)
        view.merge(JSONObject().put("unchanged", true), false)
        assertEquals(4, view.items.size)
        assertEquals("rev", view.query(false).getString("revision"))
    }

    @Test fun historyPagesKeepThirtyMessagesAndOnlyRequestOlderRowsOnDemand() {
        val view = RemoteCodexTimeline()
        fun batch(start: Int) = page(*(start until start + 30).map { "$it" to "Entry $it" }.toTypedArray(),
            cursor = if (start == 0) "" else "before-$start")
        assertEquals(30, view.query(false).getInt("page_size"))
        assertEquals(30, view.dotQuery(false).getInt("page_size"))
        view.merge(batch(60).put("head_rev", "latest"), false)
        assertEquals(30, view.items.size)
        for (start in listOf(30, 0)) {
            val older = view.query(true)
            assertEquals(30, older.getInt("page_size"))
            assertEquals("before-${start + 30}", older.getString("cursor"))
            assertFalse(older.has("head_rev"))
            view.merge(batch(start), true)
            val poll = view.query(false)
            assertFalse(poll.has("cursor"))
            assertEquals("latest", poll.getString("head_rev"))
            view.merge(JSONObject().put("unchanged", true), false)
        }
        assertFalse(view.hasOlder)
        assertEquals((0 until 90).map { "$it" }, view.items.map { it.key })
    }

    @Test fun receiptIsNotExecutionAndCannotUndoRunning() {
        val request = RemoteCodexTurn("id", "check")
        fun update(op: String) = request.accept(JSONObject().put("request_id", "id").put("op", op))
        assertTrue(update("received"))
        assertTrue(request.pending)
        assertEquals("received", remoteCodexState("", request.phase))
        assertTrue(RemoteCodexPolling.active(request.phase))
        assertTrue(update("queued"))
        assertFalse(update("received"))
        assertTrue(update("running"))
        assertFalse(update("received"))
    }

    @Test fun disconnectDoesNotSpliceDifferentHistoryTogether() {
        val view = RemoteCodexTimeline()
        view.merge(page("old" to "one"), false)
        view.merge(page("new" to "two", cursor = "older"), false)
        assertTrue(view.hasOlder)
        assertEquals("two", view.items.single().text)
    }

    @Test fun turnAndRequestBothHaveToMatchAndOldDeltasCannotRegress() {
        val turn = RemoteCodexTurn("request", "same prompt")
        fun event(version: Int, op: String = "stream") = JSONObject().put("request_id", "request")
            .put("op", op).put("version", version).put("text", "output $version").put("turn_id", "turn")
        assertFalse(turn.accept(event(1).put("request_id", "other")))
        assertTrue(turn.accept(event(2)))
        assertFalse(turn.accept(event(1)))
        assertFalse(turn.accept(event(3).put("turn_id", "wrong")))
        assertFalse(turn.accept(event(3, "running")))
        assertFalse(turn.owns(CodexEntry("older:1:0", "user", "same prompt")))
        assertTrue(turn.owns(CodexEntry("turn:1:0", "user", "same prompt")))
        assertEquals("output 2", turn.reply)
        assertTrue(turn.accept(event(4, "done")))
        assertFalse(turn.pending)
        assertFalse(turn.accept(event(5)))
        assertEquals("output 4", turn.reply)
    }
}

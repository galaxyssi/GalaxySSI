package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteCodexTimelineTest {
    @Test fun dotActivationIsNeverPartOfPollingOrLoadingOlderMessages() {
        val view = RemoteCodexTimeline()
        assertTrue(view.dotQuery(false, true).getBoolean("activate"))
        assertFalse(view.dotQuery(false).getBoolean("activate"))
        assertFalse(view.dotQuery(true, true).getBoolean("activate"))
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

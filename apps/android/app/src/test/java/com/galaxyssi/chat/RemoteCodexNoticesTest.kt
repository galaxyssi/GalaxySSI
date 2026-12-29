package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteCodexNoticesTest {
    private val thread = "11111111-2222-3333-4444-555555555555"
    private val now = 1_800_000_000_000L
    private fun packet(state: String, id: String = thread) = JSONObject()
        .put("event_id", "c".repeat(32)).put("thread", id).put("issued_ms", now).put("state", state)
        .put("title", "Project\n\u202etitle").put("text", "not a notification preview")

    @Test fun acceptsOnlyKnownStatusAndOriginalDestinations() {
        for (state in listOf("completed", "input", "approval", "clear")) {
            val item = requireNotNull(RemoteCodexNotices.parse(packet(state), now))
            assertEquals("Projecttitle", item.title)
            assertEquals(thread, item.thread)
            assertNotNull(RemoteCodexNotices.parse(packet(state, DOT), now))
        }
        assertNotNull(RemoteCodexNotices.parse(packet("message", DOT), now))
        assertNull(RemoteCodexNotices.parse(packet("message"), now))
        assertNull(RemoteCodexNotices.parse(packet("completed", "new"), now))
        assertNull(RemoteCodexNotices.parse(packet("running"), now))
        assertNull(RemoteCodexNotices.parse(packet("completed").put("event_id", "bad"), now))
    }

    @Test fun lateQuestionsAndRetriedNoticesCannotReplaceANewerResult() {
        val p = packet("input")
        val event = requireNotNull(RemoteCodexNotices.parse(p, now))
        assertTrue(RemoteCodexNotices.accept(event, now - 1))
        assertFalse(RemoteCodexNotices.accept(event, now))
        assertFalse(RemoteCodexNotices.accept(event, now + 1))
        assertNull(RemoteCodexNotices.parse(p, now + 901_000L))
        assertNull(RemoteCodexNotices.parse(p, now - 121_000L))
    }

    @Test fun collapsedShowsTheActualReplyAndExpandedIncludesItsTask() {
        val item = requireNotNull(RemoteCodexNotices.parse(packet("completed")
            .put("task", "Run tests").put("detail", "All 12\npassed.\u202e"), now))
        assertEquals("All 12 passed.", item.compact("Completed"))
        assertEquals("Task: Run tests\nResult: All 12 passed.", item.expanded("Task: Run tests",
            "Result: All 12 passed.", "Completed"))
        val waiting = requireNotNull(RemoteCodexNotices.parse(packet("input")
            .put("task", "Publish").put("detail", "Which branch?"), now))
        assertEquals("Which branch?", waiting.compact("Waiting"))
    }

    @Test fun unknownFieldsAreNotPublishedAndDotCountsStayWithDot() {
        val legacy = requireNotNull(RemoteCodexNotices.parse(packet("approval").put("dot_unread", 4), now))
        assertEquals(0, legacy.unread)
        assertEquals("Waiting", legacy.compact("Waiting"))
        val taskOnly = requireNotNull(RemoteCodexNotices.parse(packet("approval").put("task", "Publish"), now))
        assertEquals("Publish", taskOnly.compact("Waiting"))
        assertEquals("Task: Publish", taskOnly.expanded("Task: Publish", "Approval: ", "Waiting"))
        val dot = requireNotNull(RemoteCodexNotices.parse(packet("message", DOT).put("dot_unread", 4), now))
        assertEquals(4, dot.unread)
        assertEquals("4 unread", dot.expanded("", "", "4 unread"))
    }

    @Test fun capsUnicodeDetailsWithoutSplittingPairs() {
        val raw = "\uD83C\uDF0D".repeat(481)
        val event = requireNotNull(RemoteCodexNotices.parse(packet("message", DOT).put("detail", raw), now))
        assertEquals(raw.take(960) + "…", event.detail)
    }

    @Test fun notificationCannotSelectAnotherPairingOrLimitedGrant() {
        val target = CodexVoiceLink.Companion.PairedTarget("pc", "route", "contact", "Work", "key", true)
        val key = AgentNativeJsonCodec.sha256("pc\u0000route\u0000key")
        val notice = RemoteCodexNotices.Destination(key, thread)
        assertTrue(notice.matches(target.copy(label = "New name")))
        assertFalse(notice.matches(target.copy(fingerprint = "new key")))
        assertFalse(notice.matches(target.copy(route = "another")))
        assertFalse(notice.matches(target.copy(desktop = "other")))
        assertFalse(notice.matches(target.copy(fullExecutor = false)))
    }
}

package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class MeetingSelectionTest {
    @Test fun onlyOriginalMeetingSpeechFromTheSelectedConnectionIsFrozen() {
        val history = MeetingTranscript()
        history.append("Other computer", 10, 30, "old")
        history.newConnection()
        history.append("Friday", 65_000, 66_000, "first")
        history.lines.last().translation = "Local translation"
        history.addWritten("Unrelated reply", 69_000, "Assistant")
        history.append("Phone conversation", 72_000, 74_000, "second", "You")
        history.append("Alex will review", 131_000, 135_000, "third")
        val selection = MeetingSelection(history.lines, 1)
        history.lines.last().original = "new text"
        assertEquals(2, selection.sections.size)
        assertEquals(listOf(0..1), selection.minuteRanges())
        assertEquals("01:05  Friday", selection.selected(0, 0))
        assertEquals("01:05  Friday\n02:11  Alex will review", selection.selected(0, 1))
        assertNull(selection.selected(1, 0))
        assertNull(selection.selected(-1, 1))
        assertNull(selection.selected(1, 2))
        assertNull(MeetingSelection(history.lines, history.lines.size).selected(0, 0))
    }

    @Test fun utf8LimitNeverReturnsAPartialTranscript() {
        val history = MeetingTranscript()
        val size = VoiceInlineInput.MAX_BYTES
        history.append("x".repeat(size - 7), 0, 0, "a")
        history.append("\u4e00".repeat(size / 3), 60_000, 60_100, "b")
        val selection = MeetingSelection(history.lines)
        assertEquals(size, selection.selected(0, 0)!!.toByteArray().size)
        assertNull(selection.selected(0, 1))
        assertNull(selection.selected(1, 1))
        assertEquals(0..0, selection.segment(0))
        assertNull(selection.segment(1))
        assertNull(selection.segment(-1))
        assertTrue(selection.minuteRanges().isEmpty())
    }

    @Test fun segmentPreviewLeavesTheNextWholeSectionForSeparateReview() {
        val history = MeetingTranscript()
        val text = "x".repeat(VoiceInlineInput.MAX_BYTES / 3)
        repeat(3) { n -> history.append(text, n * 60_000L, n * 60_000L + 500L, "item-$n") }
        val selection = MeetingSelection(history.lines)
        assertNull(selection.selected(0, 2))
        assertEquals(0..1, selection.segment(0))
        assertEquals(2..2, selection.segment(2))
        assertEquals(listOf(0..1, 2..2), selection.minuteRanges())
        assertEquals(selection.sections.indices.toList(), selection.minuteRanges().flatMap { it.toList() })
        assertNull(selection.segment(3))
    }

    @Test fun decisionsArePinnedToTheExactReviewedCaptionsAndMode() {
        val notebook = MeetingResults()
        val original = "09:10  Delivery is confirmed"
        val key = notebook.key(true, original)
        notebook.put(key, "First", true)
        assertNull(notebook[notebook.key(false, original)])
        assertNull(notebook[notebook.key(true, "09:10  Delivery is not confirmed")])
        val other = notebook.key(true, "09:55  Date to follow")
        notebook.put(other, "Unable to connect", false)
        assertFalse(notebook[other]!!.answered)
        assertEquals("First", notebook[notebook.key(true, original)]?.text)
        notebook.clear()
        assertNull(notebook[key])
    }

    @Test fun minutesArePickableOnlyInOneConnectionAndNeverInjectedIntoHistory() {
        val history = MeetingTranscript()
        assertFalse(history.offerMinutes("Notes", "line\n".repeat(129)))
        assertTrue(history.writtenChoices().isEmpty())
        assertTrue(history.offerMinutes("Notes", "Issue one\n\nReview scope\nIssue one"))
        assertTrue(history.lines.isEmpty())
        val rows = history.writtenChoices()
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.fromMinutes })
        assertNull(history.reviewedText(emptyList()))
        assertNull(history.reviewedText(listOf(rows[0], rows[0])))
        assertNull(history.reviewedText(listOf(MeetingTranscript.Written(rows[0].time, rows[0].text))))
        assertEquals("Review scope", history.reviewedText(listOf(rows[1])))
        assertFalse(history.offerMinutes("Notes", "replacement"))
        history.newConnection()
        assertTrue(history.writtenChoices().isEmpty())
        assertNull(history.reviewedText(rows))
    }

    @Test fun answersNeverConsumeAnUnrelatedOrInterimResponse() {
        val ticket = MeetingAnswer("chat-a", "rtvoice-answer-notes")
        val final = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "No date yet", 0L,
            conversationId = ticket.conversation, turnId = ticket.turn)
        val others = listOf(
            final.copy(id = "agent-stream-one"), final.copy(conversationId = "other"),
            final.copy(turnId = "rtvoice-answer-other"), final.copy(sourceConversationId = "copied"),
            final.copy(role = AgentTranscriptRole.USER), final.copy(dedupeKey = "delivery-failed:voice"),
            final.copy(dedupeKey = "approval:ask"), final.copy(dedupeKey = "agent-recovery:voice")
        )
        assertNull(ticket.reply(others))
        assertEquals(final.text, ticket.reply(others + final))
        assertNull(MeetingAnswer(ticket.conversation, "rtvoice-other")
            .reply(listOf(final.copy(turnId = "rtvoice-other"))))
        val route = VoiceTaskRoute("desktop", "paired", "desktop", "codex", answerOnly = true)
        assertTrue(VoiceTaskRoute.isQuestion(route.newTurn()))
        assertFalse(route.allowsTool("galaxyssi.tools.discover"))
        assertFalse(route.allowsTool("galaxyssi.desktop.files.return"))
    }
}

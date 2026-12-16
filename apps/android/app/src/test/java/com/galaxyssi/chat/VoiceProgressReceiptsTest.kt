package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceProgressReceiptsTest {
    private var now = 0L
    private val deferred = ArrayDeque<() -> Unit>()
    private val writes = mutableListOf<Pair<VoiceProgressReceipts.Notice, String?>>()
    private val sent = mutableListOf<Pair<String, String>>()
    private val replies = VoiceCallerReplies({ _, task -> deferred.addLast(task) }, { now }) { token, request ->
        sent.add(token to request)
    }

    @Test fun stopRetiresOnlyTheOriginalReplyIncludingAlreadyQueuedWrites() {
        replies.offer("a", "first", "second draft")
        deferred.removeFirst()()
        replies.retire("b")
        replies.retire("a", "wrong")
        assertEquals("second draft", replies.current("a", "first")?.text)
        replies.retire("a")
        assertNull(replies.current("a", "first"))
        while (deferred.isNotEmpty()) deferred.removeFirst()()
        assertEquals(listOf("a" to "first"), sent)
    }

    @Test fun staleCloseSleepOrHangupCannotResendAnOldReply() {
        replies.offer("a", "one", "old")
        replies.offer("a", "two", "new")
        replies.retire("a", "one")
        assertEquals("new", replies.current("a", "two")?.text)
        now = 9000
        assertNull(replies.current("a", "two"))
        while (deferred.isNotEmpty()) deferred.removeFirst()()
        replies.offer("b", "three", null)
        replies.clear()
        while (deferred.isNotEmpty()) deferred.removeFirst()()
        assertTrue(sent.isEmpty())
    }

    @Test fun repeatedQuestionDoesNotChangeTheFirstAnswerOrRetryForever() {
        replies.offer("a", "first", "first answer")
        replies.offer("a", "first", "replacement")
        assertEquals("first answer", replies.current("a", "first")?.text)
        while (deferred.isNotEmpty()) deferred.removeFirst()()
        assertEquals(List(4) { "a" to "first" }, sent)
        assertNull(replies.current("a", "first"))
    }
    private val receipts = VoiceProgressReceipts({ _, task -> deferred.addLast(task) }, { now }) { notice, id ->
        writes.add(notice to id)
    }

    @Test fun onlyTheMatchingAcknowledgementRetiresAStatus() {
        val failed = VoiceProgressReceipts.Notice("mail", "stopped", mail = VoiceMailReview.Issue.UNCLEAR)
        receipts.offer(failed)
        receipts.offer(failed)
        val first = writes.single()
        val id = requireNotNull(first.second)
        receipts.acknowledge(id, "different")
        receipts.acknowledge("wrong", "mail")
        deferred.removeFirst()()
        assertEquals(listOf(first, first), writes)
        receipts.acknowledge(id, "mail")
        deferred.removeFirst()()
        assertEquals(2, writes.size)
        assertTrue(deferred.isEmpty())
    }

    @Test fun aPhoneSleepOrHangupStopsRetriesAndNeverResendsCommands() {
        receipts.offer(VoiceProgressReceipts.Notice("one", "submitted"))
        now = 90_000
        deferred.removeFirst()()
        assertEquals(1, writes.size)
        receipts.offer(VoiceProgressReceipts.Notice("two", "answered", local = true))
        receipts.close()
        deferred.removeFirst()()
        receipts.offer(VoiceProgressReceipts.Notice("other", "stopped"))
        assertEquals(2, writes.size)
        assertTrue(deferred.isEmpty())
    }

    @Test fun noRetryForApprovalOrEditsAndBoundedRepetitionForAReceipt() {
        for (state in listOf("waiting", "replanned", "revision_refused", "scheduled", "declined")) {
            receipts.offer(VoiceProgressReceipts.Notice("one", state))
            assertNull(writes.last().second)
            assertTrue(deferred.isEmpty())
        }
        receipts.offer(VoiceProgressReceipts.Notice("two", "unconfirmed"))
        repeat(3) { deferred.removeFirst()() }
        assertTrue(deferred.isEmpty())
        assertEquals(4, writes.count { it.first.token == "two" })
        assertEquals(1, writes.takeLast(4).distinct().size)
    }

    @Test fun negotiatedResumeRetriesOnlyStateWithItsOriginalIdAcrossAShortOutage() {
        for (state in listOf("declined", "routine_saved", "scheduled", "submitted", "answered")) {
            val attempts = mutableListOf<Long>()
            val delayed = ArrayDeque<() -> Unit>()
            val tracker = VoiceProgressReceipts({ delay, task ->
                delayed.addLast { now += delay; task() }
            }, { now }) { notice, id -> attempts.add(now); writes.add(notice to id) }
            now = 0L
            tracker.offer(VoiceProgressReceipts.Notice(state, state), resume = true)
            while (delayed.isNotEmpty()) delayed.removeFirst()()
            assertEquals(listOf(0L, 900L, 2900L, 6900L, 14900L, 29900L, 44900L), attempts)
            assertNotNull(writes.filter { it.first.token == state }.distinct().single().second)
        }
        for (status in listOf("waiting", "replanned", "revision_refused")) {
            receipts.offer(VoiceProgressReceipts.Notice("edit", status), resume = true)
            assertNull(writes.last().second)
            assertTrue(deferred.isEmpty())
        }
    }

    @Test fun resumedProgressStillExpiresOnLongSleep() {
        receipts.offer(VoiceProgressReceipts.Notice("mail", "declined"), resume = true)
        now = 48_001L
        deferred.removeFirst()()
        assertEquals(1, writes.size)
        assertTrue(deferred.isEmpty())
    }
}

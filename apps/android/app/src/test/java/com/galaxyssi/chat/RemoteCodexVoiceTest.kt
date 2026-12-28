package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class RemoteCodexVoiceTest {
    @Test fun remoteHistoryUsesOnlyBoundedConversationTextInOriginalOrder() {
        val rows = (0..30).map { CodexEntry("$it", "assistant", "reply$it") } +
            CodexEntry("me", "user", "hello") + CodexEntry("i", "image", "private") +
            CodexEntry("a", "activity", "tool calls")
        val history = remoteVoiceHistory(rows)
        assertEquals(16, history.length())
        assertEquals("reply16", history.getJSONObject(0).getString("text"))
        assertEquals("user", history.getJSONObject(15).getString("role"))
        assertEquals("hello", history.getJSONObject(15).getString("text"))
        assertFalse(history.toString().contains("private"))
        assertEquals(0, remoteVoiceHistory(emptyList()).length())
    }

    @Test fun longHistoryDoesNotSplitASurrogatePairOrExceedServerLimits() {
        val rows = (0..20).map { CodexEntry("$it", "user", "\uD840\uDC00" + "t".repeat(1199)) }
        val history = remoteVoiceHistory(rows)
        val texts = (0 until history.length()).map { history.getJSONObject(it).getString("text") }
        assertTrue(texts.sumOf { it.length } <= 6000)
        assertTrue(texts.all { it.length <= 1200 && !it.first().isLowSurrogate() })
    }

    @Test fun proposalIsNotProofOfSpeechAndCannotReplaceTheTranscript() {
        val intent = RemoteVoiceIntent()
        val token = "a".repeat(32)
        assertFalse(intent.register("invalid"))
        assertTrue(intent.register(token))
        assertFalse(intent.register(token))
        intent.caption("run the tests", 2)
        assertNull(intent.take("run the tests", 3))
        intent.beginSpeech()
        assertNull(intent.take("run the tests", 4))
        intent.caption("Run the tests.", 5)
        assertNull(intent.take("run other tests", 6))
        assertEquals("Run the tests.", intent.take("run the tests", 7))
        intent.caption("Run the tests.", 8)
        assertNull(intent.take("run the tests", 9))
    }

    @Test fun nextSpeechMuteAndExpiryInvalidateThePreviousInstruction() {
        val state = RemoteVoiceIntent()
        state.beginSpeech()
        state.caption("send", 0)
        assertNull(state.take("send", 45001))
        state.beginSpeech()
        state.caption("send", 50000)
        state.beginSpeech()
        assertNull(state.take("send", 50100))
        state.caption("stop", 50101)
        state.clear()
        assertNull(state.take("stop", 50102))
    }

    @Test fun dotWaitsForANewMatchingQuestionAndStableAnswer() {
        val history = listOf(CodexEntry("old1", "user", "run"), CodexEntry("old2", "assistant", "prior"))
        val reply = RemoteVoiceDotReply("run", history)
        assertNull(reply.observe(history, 0))
        assertNull(reply.observe(history, 8000))
        val first = history + CodexEntry("u", "user", "run") + CodexEntry("a", "assistant", "partial")
        assertNull(reply.observe(first, 9000))
        val full = first.dropLast(1) + CodexEntry("a", "assistant", "done")
        assertNull(reply.observe(full, 12000))
        assertNull(reply.observe(full, 12500))
        assertEquals("done", reply.observe(full, 14000))
    }

    @Test fun dotNeverUsesAnswerToADifferentUserMessage() {
        val reply = RemoteVoiceDotReply("run", emptyList())
        val rows = listOf(CodexEntry("u", "user", "run"), CodexEntry("other", "user", "wait"),
            CodexEntry("a", "assistant", "another task"))
        assertNull(reply.observe(rows, 0))
        assertNull(reply.observe(rows, 4000))
    }
}

package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class RemoteCodexDictationTest {
    private val computer = CodexVoiceLink.Companion.PairedTarget("desktop", "route", "contact", "pc", "key", true)
    private val thread = RemoteVoiceTarget(computer, "thread", "")
    private val dot = RemoteVoiceTarget(computer, DOT, "dot-1")

    @Test fun holdOnAnUneditedBlankInputCanSendToTheSameTarget() {
        for (target in listOf(thread, dot, thread.copy(thread = "new", privateChat = true))) {
            val result = RemoteCodexRecording(target, 5).resolve(target, 5, "", false, "  hello  ")
            assertEquals("hello", result?.text)
            assertTrue(result!!.send)
        }
    }

    @Test fun neverRedirectAcrossSessionsDotTargetsOrComputerPairings() {
        val capture = RemoteCodexRecording(dot, 2)
        for (other in listOf(null, thread, dot.copy(dot = "dot-2"), dot.copy(peer = computer.copy(fingerprint = "other")))) {
            assertNull(capture.resolve(other, 2, "", false, "hello"))
        }
        assertNull(RemoteCodexRecording(thread, 1).resolve(thread.copy(thread = "another"), 1, "", false, "hello"))
    }

    @Test fun editsIncludingTypingAndClearingPreventAutomaticSubmission() {
        val capture = RemoteCodexRecording(thread, 2)
        assertFalse(capture.resolve(thread, 4, "", false, "test")!!.send)
        assertFalse(capture.resolve(thread, 2, "", true, "test")!!.send)
        assertNull(capture.resolve(thread, 2, "", false, "  \n"))
    }

    @Test fun existingDraftUsesTheOrdinaryAgentMergeWithoutSubmittingIt() {
        val result = RemoteCodexRecording(dot, 7).resolve(dot, 7, "Review", false, "then test")
        assertEquals("Review, then test", result?.text)
        assertFalse(result!!.send)
    }
}

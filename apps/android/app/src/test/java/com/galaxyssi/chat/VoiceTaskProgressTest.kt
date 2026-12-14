package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceTaskProgressTest {
    private val item = VoiceProposal("a".repeat(32), "desktop", "Draft a list")
    private val progress = VoiceTaskProgress("chat").apply { admit("one", item) }
    private val answer = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "Ready", 1,
        conversationId = "chat", turnId = "one")
    private fun block(type: AgentRichBlockType) = AgentRichContentCodec.encode(listOf(
        AgentRichBlock("first", type, title = "demo.pdf", uri = "content://synthetic/demo.pdf")))
    private val file get() = answer.copy(text = "", richOutputJson = block(AgentRichBlockType.FILE))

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

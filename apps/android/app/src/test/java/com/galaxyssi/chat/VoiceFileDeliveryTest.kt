package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceFileDeliveryTest {
    private val turn = "rtvoice-direct-one"
    private val task = AgentPendingDelivery(42L, "chat", turn, "task", "paired")
    private val proposal = VoiceProposal("a".repeat(32), "desktop", "Return the selected files")
    private val progress = VoiceTaskProgress("chat").apply { admit(turn, proposal) }
    private val digest = "a".repeat(64)
    private val first = AgentRichBlock("same-bytes", AgentRichBlockType.FILE, uri = "galaxyssi-artifact://task/a",
        fallbackText = "outputs/a",
        metadata = mapOf("size_bytes" to "18", "sha256" to digest, "storage" to "app_private"))
    private val second = first.copy(uri = "galaxyssi-artifact://task/b", fallbackText = "outputs/b")
    private fun reply(vararg cards: AgentRichBlock) = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT,
        "Prepared", 1L, conversationId = "chat", turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn),
        richOutputJson = AgentRichContentCodec.encode(cards.toList()))
    private fun status() = progress.desktopStatus(proposal.token, fileStatus = true)
    private fun record() = JSONObject().put("task_id", "task").put("artifact_uri", first.uri)
        .put("sha256", digest).put("artifact_id", "b".repeat(64)).put("size_bytes", 18).put("stored_at", 12)

    @Test fun cardDoesNotProveStorageAndIdenticalContentsUnderDifferentPathsCountSeparately() {
        val row = reply(first, second)
        assertEquals(setOf(turn), progress.entries(listOf(row)))
        assertTrue(progress.entries(listOf(row)).isEmpty())
        progress.desktop(turn, R.string.desktop_document_received)
        assertEquals("reply_files_pending", status())
        val body = progress.drain().single()
        assertEquals("answered", body.notice)
        assertEquals(2, body.attachments.size)
        val before = progress.delivery(turn)!!
        val some = before.check { it.uri == second.uri }
        progress.filesChecked(turn, before, some)
        assertEquals("reply_files_some", status())
        val update = progress.drain().single()
        assertEquals(body.speechKey, update.speechKey)
        assertEquals("Prepared", update.text)
        assertNull(update.notice)
        assertSame(some, some.check { false })
        progress.filesChecked(turn, before, before.check { true })
        assertFalse(progress.hasPending)
        progress.filesChecked(turn, some, some.check { assertEquals(first.uri, it.uri); true })
        assertEquals("reply_files_all", status())
        assertEquals("reply", progress.desktopStatus(proposal.token))
        assertTrue(progress.delivery(turn)!!.complete)
        assertNull(progress.drain().single().notice)
    }

    @Test fun fileBeforeBodyCoalescesWithPendingAnswerAndDoesNotReopenOnReplay() {
        progress.entries(listOf(reply(first)))
        val files = progress.delivery(turn)!!
        val checked = files.check { true }
        progress.filesChecked(turn, files, checked)
        assertEquals("answered", progress.drain().single().notice)
        progress.entries(listOf(reply(first)))
        progress.filesChecked(turn, files, checked)
        assertFalse(progress.hasPending)
        assertNull(progress.desktopTurn(proposal.token))
        progress.clear()
        progress.filesChecked(turn, files, checked)
        assertEquals("unknown", status())
    }

    @Test fun staleFileCheckCannotConfirmExpandedReplyOrAnUnrelatedTask() {
        progress.entries(listOf(reply(first)))
        val files = progress.delivery(turn)!!
        progress.entries(listOf(reply(second)))
        progress.filesChecked(turn, files, files.check { true })
        assertEquals("reply_files_pending", status())
        progress.filesChecked("rtvoice-direct-two", files, files.check { true })
        assertEquals("reply_files_pending", status())
        assertNull(VoiceFileDelivery.from("phone", listOf(first)))
        assertNull(VoiceFileDelivery.from(turn, listOf(first.copy(uri = "content://not-a-receipt"))))
    }

    @Test fun priorStatusIsScopedAndBackwardCompatible() {
        val files = VoiceFileDelivery.from(turn, listOf(first))!!
        val prior = VoicePriorTask(turn, "goal", 1L, VoicePriorTask.State.REPLY, false, true, files)
        assertEquals("prior_reply", prior.statusWire(false))
        assertEquals("prior_reply_files_pending", prior.statusWire(true))
        assertEquals("prior_reply_files_all", prior.copy(delivery = files.check { true }).statusWire(true))
        assertEquals("prior_cancelled", prior.copy(state = VoicePriorTask.State.CANCELLED).statusWire(true))
    }

    @Test fun localReceiptRequiresTaskSourceSizeAndDigestIncludingCompressedImages() {
        fun matches(value: JSONObject, card: AgentRichBlock = first) =
            AgentDesktopArtifactStore.matchesDelivery(value, task, card)
        assertTrue(matches(record()))
        assertFalse(matches(record().put("task_id", "other")))
        assertFalse(matches(record().put("stored_at", 0)))
        assertFalse(matches(record(), second))
        assertFalse(matches(record().put("sha256", "c".repeat(64))))
        assertFalse(matches(record().put("size_bytes", 17)))
        assertFalse(matches(record(), first.copy(metadata = mapOf("storage" to "app_private"))))
        val compressed = record().put("original_sha256", digest).put("original_size_bytes", 18)
            .put("size_bytes", 11).put("sha256", "d".repeat(64))
        assertTrue(matches(compressed))
        assertFalse(matches(compressed.put("original_size_bytes", 19)))
    }

    @Test fun blobUriAndTransferAreDifferentIdentitiesAndPeerFilesAreNeverReceipts() {
        val uri = "galaxyssi-artifact://blob/" + "c".repeat(64)
        val transfer = "d".repeat(64)
        val local = first.copy(uri = "content://private/resolved", metadata = first.metadata +
            mapOf("artifact_source_uri" to uri, "transfer_id" to transfer))
        val value = record().put("artifact_uri", uri).put("transfer_id", transfer)
            .put("turn_id", turn).put("conversation_id", "chat").put("source_message_id", "42").put("peer_chat", false)
        fun matches() = AgentDesktopArtifactStore.matchesDelivery(value, task, local)
        assertTrue(matches())
        value.put("peer_chat", true)
        assertFalse(matches())
        value.put("peer_chat", false).put("turn_id", "other")
        assertFalse(matches())
        value.put("turn_id", turn).put("source_message_id", "45")
        assertFalse(matches())
        value.put("source_message_id", "42").put("transfer_id", "e".repeat(64))
        assertFalse(matches())
    }
}

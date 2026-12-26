package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class AgentAttachmentPublishOrderTest {
    @Test
    fun manifestAndChunksPrecedeBlockedTaskEncryption() {
        val chunkDirectory = kotlin.io.path.createTempDirectory("galaxyssi-attachment-order").toFile()
            .apply { deleteOnExit() }
        val attachment = AgentPreparedOutboundAttachment(
            transferId = "a".repeat(64),
            attachmentId = "attachment",
            ordinal = 0,
            name = "image.jpg",
            originalName = "image.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 1,
            originalSizeBytes = 1,
            sha256 = "c".repeat(64),
            chunkCount = 1,
            chunkSizeBytes = AgentOutboundAttachmentTransferStore.CHUNK_BYTES,
            transportProfile = "standard",
            requiresValidatedNetwork = false,
            scope = AgentAttachmentTransferScope(
                contactId = "codex",
                desktopId = "desktop-test",
                clientRouteId = "b".repeat(22),
                conversationId = "conversation",
                taskId = "task",
                turnId = "turn",
                clientMessageId = 7L
            ),
            chunkDirectory = chunkDirectory
        )

        val types = AgentAttachmentPublishOrder.steps(listOf(attachment)).map { it.type }

        assertEquals(
            listOf("input_attachment_manifest", "input_attachment_chunk"),
            types
        )
        assertEquals(
            listOf("input_attachment_manifest", "input_attachment_chunk"),
            AgentAttachmentPublishOrder.initialSteps(listOf(attachment)).map { it.type }
        )

        val large = attachment.copy(
            transferId = "e".repeat(64),
            sizeBytes = 2L * 1024L * 1024L,
            originalSizeBytes = 2L * 1024L * 1024L,
            chunkCount = 8
        )
        assertEquals(
            listOf("input_attachment_manifest"),
            AgentAttachmentPublishOrder.initialSteps(listOf(large)).map { it.type }
        )
        assertEquals(
            listOf("input_attachment_manifest"),
            AgentAttachmentPublishOrder.initialSteps(
                listOf(attachment),
                allowEagerChunks = false
            ).map { it.type }
        )

        val file = attachment.copy(
            transferId = "d".repeat(64),
            attachmentId = "file",
            name = "archive.zip",
            originalName = "archive.zip",
            mimeType = "application/zip"
        )
        val peerPlan = AgentAttachmentPublishOrder.messagePlan(
            listOf(attachment, file),
            eagerAttachment = { candidate ->
                PeerAttachmentTransferProgress.shouldAutoReceive(candidate.mimeType)
            }
        )
        assertEquals(
            listOf(
                "input_attachment_manifest",
                "input_attachment_chunk",
                "input_attachment_manifest"
            ),
            peerPlan.transferSteps.map { it.type }
        )
        assertEquals(true, peerPlan.transferSteps[0].eagerChunks)
        assertEquals(false, peerPlan.transferSteps[2].eagerChunks)
        assertEquals(
            listOf(attachment.transferId, file.transferId),
            peerPlan.blockedTransferIds
        )

        val largePeerPlan = AgentAttachmentPublishOrder.messagePlan(
            listOf(large),
            eagerAttachment = { true }
        )
        assertEquals(
            listOf("input_attachment_manifest"),
            largePeerPlan.transferSteps.map { it.type }
        )
        assertEquals(listOf(large.transferId), largePeerPlan.blockedTransferIds)

        val document = file.copy(sizeBytes = 1_344_274, chunkCount = 6)
        val fast = AgentAttachmentPublishOrder.messagePlan(
            listOf(document, large), fastDesktop = true, eagerAttachment = { false })
        assertEquals(listOf(6, 2), fast.transferSteps.filter { it.chunkIndex == null }.map { it.prefetched })
        assertEquals(listOf(null, 0, 1, 2, 3, 4, 5, null, 0, 1), fast.transferSteps.map { it.chunkIndex })
        assertEquals(listOf(file.transferId, large.transferId), fast.blockedTransferIds)
        assertEquals(6, fast.transferSteps.first().payload().getInt("prefetched_chunks"))
        assertEquals("desktop-v1", fast.transferSteps.first().payload().getString("prefetch_mode"))
        val agent = AgentAttachmentPublishOrder.messagePlan(listOf(document, large), fastDesktop = true) { true }
        assertEquals(fast, agent)
        val mixed = AgentAttachmentPublishOrder.messagePlan(
            listOf(attachment, document.copy(requiresValidatedNetwork = true), large),
            fastDesktop = true, blobIds = setOf(attachment.transferId)) { true }
        assertEquals(listOf(0, minOf(8, large.chunkCount)),
            mixed.transferSteps.filter { it.chunkIndex == null }.map { it.prefetched })
        assertEquals(listOf(attachment.transferId, file.transferId, large.transferId).distinct(), mixed.blockedTransferIds)
        assertEquals(false, largePeerPlan.transferSteps.first().payload().has("prefetched_chunks"))

        val recoveryScope = attachment.scope.copy(attachmentRequestId = "f".repeat(32))
        val largeRecoveries = List(10) { index ->
            large.copy(attachmentId = "restored-$index", scope = recoveryScope,
                sizeBytes = 16L * 1024 * 1024, chunkCount = 64)
        }
        val recoverySteps = AgentAttachmentPublishOrder.initialSteps(largeRecoveries)
        assertEquals(10, recoverySteps.size)
        assertEquals(true, recoverySteps.all { it.chunkIndex == null && !it.eagerChunks })
        assertEquals(true, recoverySteps.all { it.attachment.scope.attachmentRequestId == recoveryScope.attachmentRequestId })

        val smallRecovery = AgentAttachmentPublishOrder.initialSteps(listOf(attachment.copy(scope = recoveryScope)))
        assertEquals(listOf("input_attachment_manifest", "input_attachment_chunk"), smallRecovery.map { it.type })
        assertEquals(true, smallRecovery.first().eagerChunks)
    }
}

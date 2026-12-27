package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerAttachmentTransferProgressTest {
    @Test fun duplicateChunksDoNotRefreshAStalledSpeed() {
        val payload = org.json.JSONObject().put("peer_chat", true).put("contact_id", "pc").put("size_bytes", 4000)
        val id = "download-stall"
        fun receive(bytes: Long, t: Long) {
            PeerFileMeter.receive("pc", payload, AgentDesktopArtifactIngestResult(
                bytes == 4000L, id, "uri", "sha", "task", bytes), "tail", t)
        }
        receive(1000, 0)
        receive(2000, 1000)
        assertEquals(1000L, PeerFileMeter.downloadSample(id, 1500)!!.bytesPerSecond)
        receive(2000, 5600)
        assertTrue(PeerFileMeter.downloadSample(id, 6000)!!.waiting)
        assertEquals(0L, PeerFileMeter.downloadSample(id, 6000)!!.bytesPerSecond)
        receive(3000, 7000)
        assertFalse(PeerFileMeter.downloadSample(id, 7100)!!.waiting)
        receive(4000, 8000)
        assertFalse(PeerFileMeter.downloadSample(id, 16000)!!.waiting)
    }

    @Test fun outboundMediaRemainsUploadingUntilTheReceiverConfirmsIt() {
        for (mime in listOf("image/jpeg", "image/heif", "audio/ogg")) {
            val state = PeerAttachmentTransferProgress.outboundState(mime)
            assertEquals("uploading", state)
            assertTrue(PeerAttachmentTransferProgress.isActive(0, state))
        }
        assertEquals("available", PeerAttachmentTransferProgress.outboundState("application/pdf"))
    }

    @Test
    fun progressUsesVerifiedBytesAndNeverCompletesEarly() {
        assertEquals(0, PeerAttachmentTransferProgress.percent(0, 100))
        assertEquals(49, PeerAttachmentTransferProgress.percent(49, 100))
        assertEquals(99, PeerAttachmentTransferProgress.percent(99, 100))
        assertEquals(100, PeerAttachmentTransferProgress.percent(100, 100))
    }

    @Test
    fun smallTransferRequestsAStableBoundedWindow() {
        val missing = (0 until 100).toList()

        assertEquals(
            (0 until PeerAttachmentTransferProgress.DEFAULT_REQUEST_WINDOW_CHUNKS).toList(),
            PeerAttachmentTransferProgress.requestWindow(
                missing,
                PeerAttachmentTransferProgress.LARGE_ATTACHMENT_THRESHOLD_BYTES,
                AgentOutboundAttachmentTransferStore.CHUNK_BYTES
            )
        )
    }

    @Test
    fun largeTransferRequestsOneMegabyteWindow() {
        val missing = (0 until 100).toList()

        assertEquals(
            (0 until 4).toList(),
            PeerAttachmentTransferProgress.requestWindow(
                missing,
                PeerAttachmentTransferProgress.LARGE_ATTACHMENT_THRESHOLD_BYTES + 1,
                AgentOutboundAttachmentTransferStore.CHUNK_BYTES
            )
        )
    }

    @Test
    fun imagesAndVoiceAutoReceiveButOrdinaryFilesWaitForUser() {
        assertTrue(PeerAttachmentTransferProgress.shouldAutoReceive("image/jpeg"))
        assertTrue(PeerAttachmentTransferProgress.shouldAutoReceive("audio/ogg"))
        assertFalse(PeerAttachmentTransferProgress.shouldAutoReceive("application/zip"))
        assertFalse(PeerAttachmentTransferProgress.shouldAutoReceive("video/mp4"))
    }

    @Test
    fun progressOverlayOnlyAppearsWhileTransferIsActive() {
        assertTrue(PeerAttachmentTransferProgress.isActive(0, "downloading"))
        assertTrue(PeerAttachmentTransferProgress.isActive(63, "uploading"))
        assertFalse(PeerAttachmentTransferProgress.isActive(100, "complete"))
        assertFalse(PeerAttachmentTransferProgress.isActive(42, "failed"))
        assertFalse(PeerAttachmentTransferProgress.isActive(-1, "downloading"))
    }
}

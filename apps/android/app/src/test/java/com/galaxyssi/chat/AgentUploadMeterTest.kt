package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AgentUploadMeterTest {
    @Test fun partialProgressIsBoundedAndOnlyStorageCompletesTheFile() {
        val scope = AgentAttachmentTransferScope("user", "pc", "a".repeat(22), "chat", "turn", "task", null)
        val key = AgentFileKey(scope.conversationId, scope.turnId, "img")
        val transfer = "1".repeat(64)
        AgentUploadMeter.start(AgentPreparedOutboundAttachment(transfer, key.item, 0, "image", "image",
            "image/jpeg", 10000, 10000, "7".repeat(64), 1, 262144, "standard", false, scope, File(".")))
        val wire = "x".repeat(2 * MqttWireSizingPolicy.CHUNK_BYTES)
        val hash = MqttChunkManifest.hash(wire.toByteArray())
        val query = MqttChunkReceipts.Query(hash, "a".repeat(64), 2, "b".repeat(32))
        AgentUploadMeter.bind(transfer, 0, "message", wire)
        AgentUploadMeter.path(hash, query.request, "tail")
        fun report(bits: Byte) = AgentUploadMeter.receipt(MqttChunkReceipts.State(query, "epoch", 1L, byteArrayOf(bits)))
        fun snapshot() = AgentUploadMeter.snapshot(key)!!
        report(1)
        report(1)
        assertEquals(50, snapshot().percent)
        assertEquals("Tailscale", snapshot().route)
        AgentUploadMeter.path(hash, "new", "emqx")
        AgentUploadMeter.path(hash, "new", "emqx")
        assertTrue(snapshot().retrying)
        assertTrue(snapshot().refreshInMs > 0)
        val stale = AgentUploadMeter.byTransfer(transfer, System.nanoTime() / 1_000_000 + 5100)!!
        assertFalse(stale.retrying)
        assertTrue(stale.waiting)
        assertEquals(0L, stale.bytesPerSecond)
        report(3)
        assertFalse(snapshot().retrying)
        assertEquals("MQTT", snapshot().route)
        assertEquals(1, snapshot().retries)
        assertEquals(99, snapshot().percent)
        AgentUploadMeter.stored(transfer)
        AgentUploadMeter.failed(transfer)
        assertFalse(snapshot().failed)
        assertEquals(100, snapshot().percent)
        assertEquals("Tailscale + MQTT", snapshot().route)
    }
}

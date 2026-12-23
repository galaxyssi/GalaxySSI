package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PeerFileMeterTest {
    private val block = JSONObject().put("contact_id", "pc").put("peer_chat", true)
        .put("name", "sample").put("size_bytes", 1024L)
    private val part = AgentDesktopArtifactIngestResult(false, "file-one", "galaxyssi-artifact://one", "digest", "task", 256)

    @Test fun receivedProgressSharesIdentityWithCardAndCountsStoredBytesOnly() {
        val file = PeerChatAttachment.fromJson(JSONObject().put("artifact_id", part.artifactId)
            .put("artifact_uri", part.artifactUri))
        val event = PeerFileMeter.receive("pc", block, part, "tail", 1000)!!
        assertEquals(file.transferId, event.getString("transfer_id"))
        assertEquals(25, event.getInt("progress"))
        assertEquals("downloading", event.getString("state"))
        PeerFileMeter.receive("pc", block, part, "tail", 1200)
        assertEquals(0L, PeerFileMeter.sample(file)!!.bytesPerSecond)
        PeerFileMeter.receive("pc", block, part.copy(receivedBytes = 768), "mqtt-a", 2000)
        val stats = PeerFileMeter.sample(file)!!
        assertEquals(512L, stats.bytesPerSecond)
        assertEquals("Tailscale + MQTT", stats.route)
        assertEquals(75, stats.percent)
        val done = PeerFileMeter.receive("pc", block, part.copy(completed = true), "tail", 2500)!!
        assertEquals("complete", done.getString("state"))
        assertEquals(100, done.getInt("progress"))
        assertNull(PeerFileMeter.receive("pc", block, part, "tail", 2600))
    }

    @Test fun excludesUnrelatedArtifactsAndWrongEndpoints() {
        assertNull(PeerFileMeter.receive("other", block, part, "tail"))
        assertNull(PeerFileMeter.receive("pc", block.put("peer_chat", false), part, "tail"))
    }
}

package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class MqttSendQueueTest {
    @Test fun queuedWritesLetCommandsAndTextPassChunksWithoutStarvingTheTransfer() {
        val queue = MqttSendQueue<String>()
        queue.add("manifest", chunk = false)
        queue.add("part-1", chunk = true)
        queue.add("part-2", chunk = true)
        assertEquals("manifest", queue.removeFirst())
        repeat(7) { queue.add("text-$it", chunk = false) }
        assertEquals(listOf("text-0", "text-1", "text-2", "part-1", "text-3", "text-4", "text-5", "part-2", "text-6"),
            List(queue.size) { queue.removeFirst() })
        assertEquals(0, queue.size)
    }

    @Test fun retrySelectionHonorsDependenciesAndKeepsRouteAndChunkOrder() {
        val rows = JSONArray()
            .put(row("a1", "input_attachment_chunk"))
            .put(row("a2", "input_attachment_chunk"))
            .put(row("b1", "artifact_chunk", "b"))
            .put(row("blocked", "text").put("blocked_by_attachment_transfers", JSONArray().put("a".repeat(64))))
            .put(row("later", "text").put("next_attempt_at", 2L))
            .put(row("held", "text").put("status", "held_unclassified"))
            .put(row("cancel", "agent_task_cancel").put("transport_traffic", "control"))
            .put(row("text", "text"))
            .put(row("command", "desktop_tool_call_request"))
        val pending = GalaxySSILinkDeliveryStore.pendingFromArray(rows, 1L)
        assertEquals(listOf("cancel", "text", "command", "a1", "b1", "a2"), pending.map { it.messageId })
    }

    @Test fun legacyTrafficAndManifestsKeepTheirPlaceWithoutInspectingCiphertext() {
        val rows = JSONArray()
        repeat(4) { rows.put(row("m$it", "input_attachment_manifest")) }
        rows.put(row("part", "").put("transport_traffic", "chunk"))
        rows.put(row("peer", "peer_message"))
        val pending = GalaxySSILinkDeliveryStore.pendingFromArray(rows, 1L)
        assertEquals(listOf("m0", "m1", "m2", "m3", "peer", "part"), pending.map { it.messageId })
    }

    @Test fun aFullChunkWindowLeavesReceiptCreditForMessages() {
        val credit = MqttOutboxRetryWindow({ 0L }, capacity = 3)
        repeat(2) { assertEquals(0L, credit.acquire("a", "part-$it", chunk = true)) }
        assertEquals(1_000L, credit.acquire("a", "waiting", chunk = true))
        assertEquals(0L, credit.acquire("a", "text"))
        assertEquals(30_000L, credit.acquire("a", "part-0", chunk = true))
        assertEquals(0L, credit.acquire("b", "independent", chunk = true))
        assertEquals(0L, MqttOutboxRetryWindow({ 0L }, capacity = 1).acquire("a", "only", chunk = true))
    }

    private fun row(id: String, type: String, topic: String = "a") = JSONObject()
        .put("message_id", id).put("topic", topic).put("payload_type", type)
        .put("wire_payload", "opaque").put("next_attempt_at", 1L)
}

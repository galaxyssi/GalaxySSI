package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class MqttOutboxRetryWindowTest {
    @Test fun streamingKeepsCommandCreditAndRefillsWithoutAPacingTimer() {
        val gate = MqttOutboxRetryWindow(clock = { 100L })
        repeat(15) { assertEquals(0L, gate.acquire("pc", "part$it", chunk = true, streaming = true)) }
        assertTrue(gate.acquire("pc", "waiting", chunk = true, streaming = true) > 0)
        assertEquals(0L, gate.acquire("pc", "control", streaming = true))
        gate.release("part0")
        gate.release("part1")
        assertEquals(0L, gate.acquire("pc", "waiting", chunk = true, streaming = true))
    }

    @Test fun backlogCannotFloodOneRouteAndOtherRoutesRemainIndependent() {
        val gate = MqttOutboxRetryWindow({ 0L }, capacity = 2)
        assertEquals(0L, gate.acquire("a", "one"))
        assertEquals(0L, gate.acquire("a", "two"))
        repeat(4_000) { assertEquals(1_000L, gate.acquire("a", "old-$it")) }
        assertEquals(0L, gate.acquire("b", "other"))
        gate.release("one")
        assertEquals(0L, gate.acquire("a", "three"))
    }

    @Test fun freshWorkRechecksCreditButSentWorkKeepsItsReceiptDeadline() {
        var now = 0L
        val gate = MqttOutboxRetryWindow({ now }, capacity = 1)
        assertEquals(0L, gate.acquire("route", "sent"))
        assertEquals(30_000L, gate.acquire("route", "sent"))
        assertEquals(1_000L, gate.acquire("route", "waiting"))
        now = 500L
        gate.release("sent")
        assertEquals(0L, gate.acquire("route", "waiting"))
    }

    @Test fun missingReceiptEventuallyReleasesCreditWithoutMarkingDelivered() {
        var now = 0L
        val gate = MqttOutboxRetryWindow({ now }, capacity = 1)
        assertEquals(0L, gate.acquire("a", "one"))
        now = 29_000L
        assertEquals(1_000L, gate.acquire("a", "one"))
        assertEquals(1_000L, gate.acquire("a", "two"))
        now = 30_000L
        assertEquals(0L, gate.acquire("a", "two"))
    }

    @Test fun partialRepairAdvancesOnlyItsOwnCreditAndOnlyForTwoRounds() {
        var now = 0L
        val gate = MqttOutboxRetryWindow({ now })
        gate.acquire("pc", "image", true)
        gate.acquire("pc", "another", true)
        now = 1000L
        gate.shorten("image", GalaxySSILinkRetryPolicy.delayMillis(1, true))
        assertEquals(5_000L, gate.acquire("pc", "image", true))
        assertEquals(29_000L, gate.acquire("pc", "another", true))
        now = 6000L
        assertEquals(0L, gate.acquire("pc", "image", true))
        assertEquals(10_000L, GalaxySSILinkRetryPolicy.delayMillis(2, true))
        assertEquals(30_000L, GalaxySSILinkRetryPolicy.delayMillis(3, true))
        assertEquals(30_000L, GalaxySSILinkRetryPolicy.delayMillis(1))
    }

    @Test fun onlyRecomputableQueriesAreTransient() {
        assertTrue(MqttQueryDeliveryPolicy.hasRetryOwner("agent_task_result_received"))
        assertFalse(MqttQueryDeliveryPolicy.isTransient("agent_task_result_received"))
        listOf("connector_status_request", "agent_task_recovery_request", "agent_task_result_page_request")
            .forEach { assertTrue(MqttQueryDeliveryPolicy.isTransient(it)) }
        listOf("peer_message", "agent_task", "desktop_tool_call", "agent_task_cancel", "client_revoked",
            "artifact_receipt", "input_attachment_chunk", "evolution_task_create", "unknown")
            .forEach { assertFalse(MqttQueryDeliveryPolicy.isTransient(it)) }
    }
}

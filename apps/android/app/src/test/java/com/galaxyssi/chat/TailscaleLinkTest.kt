package com.galaxyssi.chat

import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TailscaleLinkTest {
    @Test fun addressIsNumericAndRestrictedToTailscaleRange() {
        listOf("100.64.0.0", "100.100.20.3", "100.127.255.255").forEach { assertTrue(TailscaleLink.valid(it)) }
        listOf("100.63.255.255", "100.128.0.0", "127.0.0.1", "10.0.0.1", "100.100.0.256",
            "100.064.0.1", "100.64.x.1", "localhost", "::1", "100.64.0.1:80").forEach { assertFalse(TailscaleLink.valid(it)) }
    }

    @Test fun directIsExclusivePerPeerAndNeverDependsOnMqttAvailabilityOrPacketSize() {
        val policy = MqttMultipathPolicy()
        var generation: Long? = 1L
        policy.directGeneration = { if (it == "pc") generation else null }
        fun route(peer: String, traffic: MqttMultipathPolicy.Traffic, size: Int) =
            policy.plan(peer, "msg", traffic, size, setOf("in"), 1)
        val message = MqttMultipathPolicy.Traffic.MESSAGE
        assertTrue(route("other", message, 32).isEmpty())
        assertEquals("tail", route("pc", message, 32).single().brokerId)
        policy.connected("emqx", 1)
        policy.subscribed("emqx", 1, setOf("in"))
        policy.acceptVerifiedResume("pc", MqttMultipathPolicy.PeerRoute(1, setOf("emqx"), 1048576, true, 30000), 1)
        for (traffic in MqttMultipathPolicy.Traffic.values()) {
            for (size in listOf(1, 65536, 500 * 1024, 1048576)) {
                assertEquals("tail", route("pc", traffic, size).single().brokerId)
            }
        }
        generation = null
        assertEquals("emqx", route("pc", message, 100).single().brokerId)
        generation = 2L
        assertEquals(2L, route("pc", message, 100).single().generation)
        assertFalse(policy.reserve("stale", MqttMultipathPolicy.Attempt("pc", "m", "a".repeat(64),
            "tail", 1, 50, message, 1)))
    }

    @Test fun androidAndDesktopExchangeBinaryFilesAndRecoverAfterMissingAck() {
        val python = System.getenv("GALAXYSSI_LINK_TEST_PYTHON")
        val root = System.getenv("GALAXYSSI_LINK_TEST_BACKEND")
        assumeTrue(!python.isNullOrEmpty() && !root.isNullOrEmpty())
        val proc = ProcessBuilder(python, "-E", "-s", "-B", "-m", "tests.tail_loopback")
            .directory(java.io.File(root!!)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val port = proc.inputStream.bufferedReader().readLine().toInt()
            val received = LinkedBlockingQueue<ByteArray>()
            val receipts = LinkedBlockingQueue<MqttBrokerPool.PublishReceipt>()
            val states = LinkedBlockingQueue<Boolean>()
            lateinit var link: TailscaleLink
            link = TailscaleLink({ "100.64.0.1" }, { _, topic, bytes ->
                check(topic == "down")
                received.add(bytes)
            }, { receipts.add(it) }, { states.add(link.generation("pc") != null) }, { Socket("127.0.0.1", port) })
            link.use {
                val binding = MqttPeerRoutes.Binding("pc", "a".repeat(64), "b".repeat(64), "k".repeat(43),
                    "up", setOf("up"), setOf("down"))
                link.replace(listOf(binding))
                assertEquals(true, states.poll(6, TimeUnit.SECONDS))
                val first = link.generation("pc")!!
                assertNull(link.publish(first, "other", byteArrayOf(1), "denied"))
                fun roundTrip(index: Int, bytes: ByteArray) {
                    assertNotNull(link.publish(link.generation("pc")!!, "up", bytes, index.toString()))
                    assertArrayEquals(bytes, received.poll(5, TimeUnit.SECONDS))
                    val receipt = receipts.poll(5, TimeUnit.SECONDS)!!
                    assertTrue(receipt.brokerAcked)
                    assertEquals(index.toString(), receipt.attemptId)
                }
                roundTrip(-1, ByteArray(500 * 1024) { it.toByte() })
                repeat(40) { index ->
                    if (index == 17) {
                        link.publish(first, "up", "drop-before-receipt".toByteArray(), "interrupt")
                        assertEquals(false, states.poll(5, TimeUnit.SECONDS))
                        assertFalse(receipts.poll(5, TimeUnit.SECONDS)!!.brokerAcked)
                        assertEquals(true, states.poll(12, TimeUnit.SECONDS))
                        assertNotEquals(first, link.generation("pc"))
                        assertNull(link.publish(first, "up", byteArrayOf(1), "stale"))
                    }
                    roundTrip(index, ByteArray(256 * 1024) { (index + it).toByte() })
                }
                link.replace(emptyList())
                assertNull(link.generation("pc"))
            }
            assertTrue(proc.waitFor(6, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue())
        } finally { proc.destroy() }
    }

    @Test fun directDoesNotWaitForASecondBrokerToSendNextFragment() {
        val chunks = MqttChunkThroughput()
        val chunk = MqttChunkThroughput.Chunk("file", "request", 0, true)
        chunks.track("pc", chunk, "tail", 1, 600000, 10)
        assertTrue(chunks.canSend("pc", "tail", 600000))
    }
}

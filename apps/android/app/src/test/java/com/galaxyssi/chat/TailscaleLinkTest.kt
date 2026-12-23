package com.galaxyssi.chat

import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TailscaleLinkTest {
    @Test fun packetSizeBoundMatchesRealPaddingAtEachBoundary() {
        val secret = GalaxySSILinkProtocol.newLinkSecret()
        for (bucket in listOf(1024, 16384, 65536, 131072, 262144, 524288)) {
            for (size in listOf(bucket - 6, bucket - 5, bucket - 4).filter { it <= 524283 }) {
                val sealed = GalaxySSILinkProtocol.sealWirePacket("x".repeat(size), secret)
                assertEquals(sealed.length, GalaxySSILinkProtocol.wirePacketSize(size))
            }
        }
    }

    private fun awaitConnection(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (!condition() && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(condition())
    }

    @Test fun pairedPhonesKeepControlInteractiveDuringABlockedFileAndRevokeBothLanes() {
        val sent = LinkedBlockingQueue<String>()
        val received = LinkedBlockingQueue<String>()
        val busy = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        fun binding(from: String, to: String) = MqttPeerRoutes.Binding(to, from, to, "k".repeat(43),
            to, setOf(to), setOf(from), phone = true)
        val receiver = TailscaleLink({ null }, { _, _, bytes ->
            if (bytes.size > 1024) {
                busy.countDown()
                check(resume.await(8, TimeUnit.SECONDS))
            }
            received.add(if (bytes.size > 1024) "file" else bytes.decodeToString())
        }, {}, {})
        java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            receiver.use {
                receiver.replace(listOf(binding(b, a)))
                val sender = TailscaleLink({ "100.64.1.2" }, { _, _, data -> sent.add(data.decodeToString()) },
                    {}, {}, {
                        val socket = Socket("127.0.0.1", server.localPort)
                        val connection = server.accept()
                        kotlin.concurrent.thread(isDaemon = true) {
                            connection.use { runCatching { receiver.acceptPhone(connection) { !server.isClosed } } }
                        }
                        socket
                    })
                sender.use {
                    sender.replace(listOf(binding(a, b)))
                    awaitConnection { sender.bulkReady(b) && receiver.bulkReady(a) }
                    val generation = sender.generation(b)!!
                    assertFalse(sender.supportsStream(b))
                    assertNotNull(sender.publish(generation, b, ByteArray(262144), "file", chunk = true))
                    assertTrue(busy.await(4, TimeUnit.SECONDS))
                    for (op in listOf("agent", "text", "voice-start", "desktop-click")) {
                        assertNotNull(sender.publish(generation, b, op.toByteArray(), op))
                        assertEquals(op, received.poll(1, TimeUnit.SECONDS))
                    }
                    assertNotNull(receiver.publish(receiver.generation(a)!!, a, "reply".toByteArray(), "reply"))
                    assertEquals("reply", sent.poll(1, TimeUnit.SECONDS))
                    resume.countDown()
                    assertEquals("file", received.poll(3, TimeUnit.SECONDS))
                    receiver.replace(emptyList())
                    awaitConnection { sender.generation(b) == null && !receiver.bulkReady(a) }
                    assertNull(sender.publish(generation, b, "stale".toByteArray(), "stale"))
                }
            }
        }
    }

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
                awaitConnection { link.bulkReady("pc") }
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
                assertTrue(link.supportsStream("pc"))
                val wire = org.json.JSONObject().put("scheme", "signal").put("from", "phone").put("to", "pc")
                    .put("payload", "x".repeat(481000)).toString()
                val manifest = TailUpload.manifest(wire.toByteArray())
                val query = MqttChunkReceipts.Query(manifest.transfer, manifest.manifestHash, manifest.count, "b".repeat(32))
                val expected = MqttWireSizingPolicy.encode(wire)
                fun upload(missing: List<Int>, blockCount: Int, width: Int = 5) {
                    val blocks = TailUpload.blocks(wire.toByteArray(), manifest,
                        MqttOutgoingChunks.Selection(query, missing, ByteArray(manifest.count)), binding.secret, width)
                    assertEquals(blockCount, blocks.size)
                    val done = LinkedBlockingQueue<Boolean>()
                    assertTrue(link.stream("pc", "up", blocks) { done.add(it) })
                    missing.forEach { i ->
                        val plain = GalaxySSILinkProtocol.openWirePacket(received.poll(6, TimeUnit.SECONDS)!!, binding.secret)
                        val returned = org.json.JSONObject(plain)
                        assertEquals(query, MqttChunkReceipts.fromChunk(returned))
                        assertEquals(i, returned.getInt("chunk_index"))
                        assertEquals(org.json.JSONObject(expected[i]).getString("data"), returned.getString("data"))
                    }
                    assertEquals(true, done.poll(6, TimeUnit.SECONDS))
                    assertTrue(done.isEmpty())
                }
                upload(expected.indices.toList(), 3)
                assertEquals(11, link.blockLimit("pc"))
                upload(expected.indices.toList(), 1, link.blockLimit("pc"))
                upload(listOf(0, 1, 6, 9, 10), 3)
                repeat(40) { index ->
                    if (index == 17) {
                        link.publish(first, "up", "drop-before-receipt".toByteArray(), "interrupt")
                        assertEquals(false, states.poll(5, TimeUnit.SECONDS))
                        assertFalse(receipts.poll(5, TimeUnit.SECONDS)!!.brokerAcked)
                        assertEquals(true, states.poll(12, TimeUnit.SECONDS))
                        awaitConnection { link.bulkReady("pc") }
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

package com.galaxyssi.chat

import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TailscaleLinkTest {
    @Test fun packedTransferReducesSealedBytesOnRandomSignalEnvelopes() {
        val random = java.util.Random(118L)
        var original = 0
        var compact = 0
        // Six opaque Signal envelopes, the last one only partially filled.
        for (n in listOf(483000, 480000, 484000, 484000, 485000, 63600)) {
            val body = java.util.Base64.getEncoder().encodeToString(ByteArray(n).also(random::nextBytes))
            val head = "{\"scheme\":\"signal\",\"from\":\"phone\",\"to\":\"pc\",\"body\":\""
            val bytes = (head + body.take(n - head.length - 2) + "\"}").toByteArray()
            val m = TailUpload.manifest(bytes)
            val q = MqttChunkReceipts.Query(m.transfer, m.manifestHash, m.count, "b".repeat(32))
            val selection = MqttOutgoingChunks.Selection(q, (0 until m.count).toList(), ByteArray(m.count))
            original += TailUpload.blocks(bytes, m, selection, "k".repeat(43), 5).sumOf { it.size }
            compact += TailUpload.blocks(bytes, m, selection, "k".repeat(43), 3, true).sumOf { it.size }
        }
        println("Synthetic sealed file blocks: old=$original new=$compact")
        assertTrue("old=$original new=$compact", compact * 100L < original * 80L)
    }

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
        val chunks = MqttMultipathPolicy.Traffic.CHUNK
        policy.directFilesStalled = { it == "pc" }
        assertEquals("emqx", route("pc", chunks, 65536).single().brokerId)
        assertEquals("tail", route("pc", message, 100).single().brokerId)
        assertEquals("tail", policy.plan("pc", "test", chunks, 65536, setOf("in"), 1,
            authorizedPaths = mapOf("tail" to 1L)).single().brokerId)
        policy.directFilesStalled = { false }
        assertEquals("tail", route("pc", chunks, 65536).single().brokerId)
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
            val samples = LinkedBlockingQueue<String>()
            link.onFileSample = { samples.add(it) }
            link.use {
                val binding = MqttPeerRoutes.Binding("pc", "a".repeat(64), "b".repeat(64), "k".repeat(43),
                    "up", setOf("up"), setOf("down"))
                link.replace(listOf(binding))
                assertEquals(true, states.poll(6, TimeUnit.SECONDS))
                awaitConnection { link.bulkCount("pc") == 4 }
                assertTrue(link.warmUpload("pc", agent = true))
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
                assertNotNull(link.publish(first, "up", "binary-download".toByteArray(), "download"))
                assertTrue(receipts.poll(6, TimeUnit.SECONDS)!!.brokerAcked)
                val downloads = List(4) {
                    val incoming = received.poll(6, TimeUnit.SECONDS)!!
                    val text = GalaxySSILinkProtocol.openWirePacket(incoming, binding.secret)
                    assertEquals(text.first().toString().repeat(360750), text)
                    text.first()
                }
                assertEquals("0123", downloads.sorted().joinToString(""))
                assertTrue(link.supportsStream("pc"))
                val opaque = ByteArray(360750).also(java.util.Random(118L)::nextBytes)
                val wire = org.json.JSONObject().put("scheme", "signal").put("from", "phone").put("to", "pc")
                    .put("body", java.util.Base64.getEncoder().encodeToString(opaque)).toString()
                val manifest = TailUpload.manifest(wire.toByteArray())
                val query = MqttChunkReceipts.Query(manifest.transfer, manifest.manifestHash, manifest.count, "b".repeat(32))
                val expected = MqttWireSizingPolicy.encode(wire)
                val negotiated = link.uploadProfile("pc")!!
                assertTrue(negotiated.compact)
                assertTrue(link.warmUpload("pc"))
                fun upload(missing: List<Int>, blockCount: Int, width: Int = 5, compact: Boolean = false,
                           holdOneLane: Boolean = false) {
                    val request = if (holdOneLane) query.copy(request = "d".repeat(32)) else query
                    val blocks = TailUpload.blocks(wire.toByteArray(), manifest,
                        MqttOutgoingChunks.Selection(request, missing, ByteArray(manifest.count)), binding.secret, width, compact)
                    assertEquals(blockCount, blocks.size)
                    val done = LinkedBlockingQueue<Boolean>()
                    assertTrue(link.stream("pc", "up", blocks, negotiated) { done.add(it) })
                    // Parallel file sockets may deliver ranges in a different order.
                    val indices = mutableListOf<Int>()
                    repeat(missing.size) {
                        val plain = GalaxySSILinkProtocol.openWirePacket(received.poll(6, TimeUnit.SECONDS)!!, binding.secret)
                        val returned = org.json.JSONObject(plain)
                        assertEquals(request, MqttChunkReceipts.fromChunk(returned))
                        val i = returned.getInt("chunk_index")
                        indices.add(i)
                        if (holdOneLane && indices.size == 4) {
                            assertTrue(done.isEmpty())
                            assertNotNull(link.publish(first, "up", "release-file".toByteArray(), "release"))
                            assertTrue(receipts.poll(5, TimeUnit.SECONDS)!!.brokerAcked)
                        }
                        assertEquals(org.json.JSONObject(expected[i]).getString("data"), returned.getString("data"))
                    }
                    assertEquals(missing, indices.sorted())
                    assertEquals(true, done.poll(6, TimeUnit.SECONDS))
                    assertTrue(done.isEmpty())
                }
                upload(expected.indices.toList(), 3)
                upload(expected.indices.toList(), 4, negotiated.width, true)
                upload(listOf(0, 1, 6, 9, 10), 3, 3, true)
                awaitConnection { link.bulkCount("pc") == 4 }
                upload(expected.indices.toList(), 11, 1, compact = true, holdOneLane = true)
                awaitConnection { (0..3).all { i -> samples.any { it.contains("lane=$i ") } } }
                assertTrue(samples.all { it.contains("ack_ms=") && it.contains("pending_bytes=") &&
                    it.contains("rate_Bps=") && it.contains("oldest_ms=") })
                assertEquals(11, link.blockLimit("pc"))
                upload(expected.indices.toList(), 1, link.blockLimit("pc"))
                upload(listOf(0, 1, 6, 9, 10), 3)
                upload(listOf(0, 1, 6, 9, 10), 5, 1)
                repeat(40) { index ->
                    if (index == 17) {
                        link.publish(first, "up", "drop-before-receipt".toByteArray(), "interrupt")
                        assertEquals(false, states.poll(5, TimeUnit.SECONDS))
                        assertFalse(receipts.poll(5, TimeUnit.SECONDS)!!.brokerAcked)
                        assertEquals(true, states.poll(12, TimeUnit.SECONDS))
                        awaitConnection { link.bulkCount("pc") == 4 }
                        assertNotEquals(first, link.generation("pc"))
                        assertFalse(link.stream("pc", "up", listOf(ByteArray(36)), negotiated) { fail() })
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

    @Test fun slowLaneDoesNotThrottleSiblingsOrAccumulateMoreWrites() {
        val fast = TailLaneStats()
        val slow = TailLaneStats()
        fast.record(0, 500, 65536)
        slow.record(0, 4000, 65536)
        assertEquals(131072L, fast.rate)
        assertEquals(16384L, slow.rate)
        assertTrue(slow.slow)
        assertFalse(fast.slow)
        assertNull(slow.cost(100, 20))
        assertNull(fast.cost(100, 1500))
        assertTrue(fast.cost(0, 0)!! < slow.cost(0, 0)!!)
        slow.record(4010, 4510, 65536)
        assertFalse(slow.slow)
        assertTrue(fast.cost(65536, 0)!! < slow.cost(65536, 0)!!)
    }

    @Test fun onlyRecentConfirmedFasterFilePathsOverrideTail() {
        val policy = MqttMultipathPolicy()
        policy.directGeneration = { 7 }
        policy.connected("emqx", 1)
        policy.subscribed("emqx", 1, setOf("in"))
        policy.acceptVerifiedResume("pc", MqttMultipathPolicy.PeerRoute(1, setOf("emqx"), 1048576, true, 90000), 1)
        policy.directUploadRate = { 20000.0 }
        fun route(at: Long) = policy.plan("pc", "file", MqttMultipathPolicy.Traffic.CHUNK,
            65536, setOf("in"), at).single().brokerId
        repeat(3) { index ->
            assertEquals("tail", route(1000L * index + 1))
            val part = MqttChunkThroughput.Chunk("f", "r", index, true)
            policy.trackChunk("pc", part, "emqx", 1, 65536, 1000L * index + 1)
            policy.confirmChunkState("pc", "f", "r", listOf(index), 1000L * index + 501)
        }
        assertEquals("emqx", route(2600))
        policy.directUploadRate = { 120000.0 }
        assertEquals("tail", route(2800))
        policy.directUploadRate = { 20000.0 }
        assertEquals("tail", route(34000))
    }

    @Test fun directDoesNotWaitForASecondBrokerToSendNextFragment() {
        val chunks = MqttChunkThroughput()
        val chunk = MqttChunkThroughput.Chunk("file", "request", 0, true)
        chunks.track("pc", chunk, "tail", 1, 600000, 10)
        assertTrue(chunks.canSend("pc", "tail", 600000))
    }
}

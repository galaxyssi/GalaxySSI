package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class MqttMultipathPolicyTest {
    private val brokers = MqttBrokerCatalog.brokers.keys
    private val hash = "a".repeat(64)
    @Test fun interactiveAgentRequestHedgesOnlyOnVerifiedPathsWithinBudget() {
        val policy = ready()
        fun choose(size: Int, traffic: MqttMultipathPolicy.Traffic = MqttMultipathPolicy.Traffic.FINAL) =
            policy.plan("peer", "request", traffic, size, setOf("inbox"), 1000,
                authorizedPaths = mapOf("emqx" to 1L, "mosquitto" to 1L, "hivemq" to 2L), interactiveFinal = true)
        assertEquals(listOf(0L, 250L), choose(87_500).map { it.delayMs })
        assertFalse(choose(87_500).any { it.brokerId == "hivemq" })
        assertEquals(1, choose(256 * 1024 + 1).size)
        assertEquals(1, choose(87_500, MqttMultipathPolicy.Traffic.CHUNK).size)
    }
    @Test fun peerChunkReceiptsBoundEachPathWithoutBlockingTextOrControls() {
        val policy = ready()
        val chunk = MqttChunkThroughput.Chunk("transfer", "request", 0, true)
        brokers.forEach { broker -> repeat(2) { index ->
            policy.trackChunk("peer", chunk.copy(transfer = broker, index = index), broker, 1, 87419, 1000)
        } }
        assertTrue(plan(policy, MqttMultipathPolicy.Traffic.CHUNK, size = 87419).isEmpty())
        assertFalse(plan(policy, MqttMultipathPolicy.Traffic.MESSAGE).isEmpty())
        assertEquals(3, plan(policy, MqttMultipathPolicy.Traffic.CONTROL).size)
        assertFalse(plan(policy, MqttMultipathPolicy.Traffic.RECEIPT).isEmpty())
        policy.confirmChunkState("other-peer", "emqx", "request", listOf(0), 1100)
        assertTrue(plan(policy, MqttMultipathPolicy.Traffic.CHUNK, size = 87419, now = 1100).isEmpty())
        policy.confirmChunkState("peer", "emqx", "request", listOf(0), 1200)
        assertEquals("emqx", plan(policy, MqttMultipathPolicy.Traffic.CHUNK, size = 87419, now = 1200).single().brokerId)
        assertFalse(plan(policy, MqttMultipathPolicy.Traffic.CHUNK, size = 87419, now = 32000).isEmpty())
    }

    @Test fun lostFeedbackAllowsOnlyPacedProbesOnAnIdleBrokerWithoutCreditingDelivery() {
        val policy = ready()
        val traffic = MqttMultipathPolicy.Traffic.CHUNK
        val chunk = MqttChunkThroughput.Chunk("image", "q", 0, true)
        fun choose(now: Long) = policy.plan("peer", "next", traffic, 87419, setOf("inbox"), now,
            authorizedPaths = mapOf("emqx" to 1L))
        fun submit(i: Int, now: Long) {
            assertTrue(policy.reserve("part-$i", attempt(size = 87419, traffic = traffic).copy(startedAt = now)))
            policy.trackChunk("peer", chunk.copy(index = i), "emqx", 1, 87419, now)
        }
        submit(0, 1000)
        submit(1, 1000)
        assertTrue(choose(3000).isEmpty())
        repeat(2) { assertTrue(policy.brokerAck("part-$it", "emqx", 1)) }
        assertTrue(choose(2999).isEmpty())
        assertEquals("emqx", choose(3000).single().brokerId)
        submit(2, 3000)
        assertTrue(policy.brokerAck("part-2", "emqx", 1))
        assertTrue(choose(3001).isEmpty())
        assertTrue(policy.diagnostics(3001).verifiedDelivery.values.all { it.samples == 0 })
        policy.confirmChunkState("peer", "image", "q", listOf(0, 1, 2), 3100)
        assertFalse(choose(3101).isEmpty())
    }

    @Test fun retiredGenerationCannotStallReplacementBroker() {
        val policy = ready()
        policy.trackChunk("peer", MqttChunkThroughput.Chunk("image", "q", 0, true), "emqx", 1, 500000, 1000)
        assertTrue(policy.disconnected("emqx", 1))
        assertTrue(policy.connected("emqx", 2))
        assertTrue(policy.subscribed("emqx", 2, setOf("inbox")))
        val next = policy.plan("peer", "next", MqttMultipathPolicy.Traffic.CHUNK, 87419, setOf("inbox"),
            1200, authorizedPaths = mapOf("emqx" to 2L))
        assertEquals(2L, next.single().generation)
    }

    @Test fun brokerAckDoesNotReleaseThePeerChunkWindow() {
        val policy = ready()
        val chunk = MqttChunkThroughput.Chunk("transfer", "request", 0, true)
        val first = attempt(size = 87419, traffic = MqttMultipathPolicy.Traffic.CHUNK)
        repeat(2) { index ->
            assertTrue(policy.reserve("first-$index", first.copy(messageId = "first-$index")))
            policy.trackChunk("peer", chunk.copy(index = index), "emqx", 1, 87419, 1000)
            assertTrue(policy.brokerAck("first-$index", "emqx", 1))
        }
        assertFalse(policy.reserve("next", first.copy(messageId = "next")))
        policy.confirmChunkState("peer", "transfer", "request", listOf(0), 1200)
        assertTrue(policy.reserve("next", first.copy(messageId = "next")))
    }

    @Test fun textFinalAndReceiptsAvoidUnconfirmedImageBacklog() {
        listOf(MqttMultipathPolicy.Traffic.MESSAGE, MqttMultipathPolicy.Traffic.FINAL,
            MqttMultipathPolicy.Traffic.RECEIPT).forEach { traffic ->
            val policy = ready()
            val preferred = plan(policy, traffic).first().brokerId
            policy.trackChunk("peer", MqttChunkThroughput.Chunk("image", "request", 0, true),
                preferred, 1, 87419, 1000)
            val result = plan(policy, traffic, now = 2000, ingress = preferred)
            assertNotEquals(preferred, result.first().brokerId)
            assertEquals(brokers, result.map { it.brokerId }.toSet())
            assertEquals(preferred, result.last().brokerId)
            assertEquals(0, policy.diagnostics(2000).inflightPackets)
            policy.confirmChunkState("peer", "image", "request", listOf(0), 3000)
            assertEquals(preferred, plan(policy, traffic, now = 4000, ingress = preferred).first().brokerId)
        }
    }

    @Test fun backlogPreferenceNeverBypassesSingleAuthorizedPath() {
        val policy = ready()
        policy.trackChunk("peer", MqttChunkThroughput.Chunk("image", "request", 0, true), "emqx", 1, 87419, 1000)
        val result = policy.plan("peer", "chat", MqttMultipathPolicy.Traffic.MESSAGE, 1403,
            setOf("inbox"), 2000, authorizedPaths = mapOf("emqx" to 1L))
        assertEquals(listOf("emqx"), result.map { it.brokerId })
    }

    private fun ready(): MqttMultipathPolicy = MqttMultipathPolicy("deterministic-test".toByteArray()).apply {
        brokers.forEach { connected(it, 1); subscribed(it, 1, setOf("inbox")) }
        acceptVerifiedResume("peer", route(), 0)
    }
    private fun route(epoch: Long = 1, paths: Set<String> = brokers, expiry: Long = 300_000,
                      size: Int = MqttBrokerCatalog.PACKET_BYTES, chunkAcks: Boolean = true) =
        MqttMultipathPolicy.PeerRoute(epoch, paths, size, chunkAcks, expiry)
    private fun plan(policy: MqttMultipathPolicy, traffic: MqttMultipathPolicy.Traffic = MqttMultipathPolicy.Traffic.MESSAGE,
                     message: String = "m", peer: String = "peer", size: Int = 100, now: Long = 1000,
                     ingress: String? = null, attempted: Set<String> = emptySet()) =
        policy.plan(peer, message, traffic, size, setOf("inbox"), now, ingress, attempted)
    private fun attempt(path: String = "emqx", peer: String = "peer", message: String = "m",
                        size: Int = 100, traffic: MqttMultipathPolicy.Traffic = MqttMultipathPolicy.Traffic.MESSAGE,
                        contentHash: String = hash) =
        MqttMultipathPolicy.Attempt(peer, message, contentHash, path, 1, size, traffic, 0)

    @Test fun firstSubscribedCommonPathWorksForAllSixStartupOrders() {
        for (first in brokers) for (second in brokers - first) {
            val order = listOf(first, second, (brokers - first - second).single())
            val policy = MqttMultipathPolicy()
            policy.acceptVerifiedResume("peer", route(), 0)
            order.forEachIndexed { index, broker ->
                policy.connected(broker, 1)
                assertEquals(index, plan(policy, MqttMultipathPolicy.Traffic.CONTROL).size)
                policy.subscribed(broker, 1, setOf("inbox"))
                assertEquals(order.take(index + 1).toSet(), plan(policy, MqttMultipathPolicy.Traffic.CONTROL)
                    .map { it.brokerId }.toSet())
            }
        }
    }

    @Test fun noDefaultProviderOrUnverifiedBusinessPath() {
        val policy = ready()
        assertTrue(plan(policy, peer = "unknown").isEmpty())
        assertEquals(brokers, (0 until 100).map { plan(policy, message = it.toString()).first().brokerId }.toSet())
    }

    @Test fun deliveryDiagnosticsRequireVerifiedAttributableReceipt() {
        val policy = ready()
        policy.reserve("attempt", attempt())
        policy.brokerAck("attempt", "emqx", 1)
        assertEquals(0, policy.diagnostics(1000).verifiedDelivery.getValue("emqx").samples)
        policy.acceptVerifiedReceipt("other", "m", hash, "attempt", 1000)
        policy.acceptVerifiedReceipt("peer", "m", "b".repeat(64), "attempt", 1000)
        assertEquals(0, policy.diagnostics(1000).verifiedDelivery.getValue("emqx").samples)
        policy.acceptVerifiedReceipt("peer", "m", hash, "attempt", 1000)
        policy.acceptVerifiedReceipt("peer", "m", hash, "attempt", 1000)
        val expected = MqttMultipathPolicy.DeliveryStats(1, 1000, null, 1000)
        assertEquals(expected, policy.diagnostics(1000).verifiedDelivery.getValue("emqx"))
        policy.reserve("unattributed", attempt(message = "other"))
        policy.acceptVerifiedMessage("peer", "other", hash)
        assertEquals(expected, policy.diagnostics(1000).verifiedDelivery.getValue("emqx"))
    }

    @Test fun deliveryDiagnosticsAreBoundedExpireAndHideSmallSampleP95() {
        val policy = ready()
        repeat(40) { index ->
            val id = index.toString()
            policy.reserve(id, attempt(message = id))
            policy.brokerAck(id, "emqx", 1)
            policy.acceptVerifiedReceipt("peer", id, hash, id, (index + 1) * 1000L)
            if (index == 28) assertNull(policy.diagnostics(29000).verifiedDelivery.getValue("emqx").p95Ms)
            if (index == 29) assertEquals(29000L, policy.diagnostics(30000).verifiedDelivery.getValue("emqx").p95Ms)
        }
        assertEquals(MqttMultipathPolicy.DeliveryStats(32, 24000, 39000, 40000),
            policy.diagnostics(40000).verifiedDelivery.getValue("emqx"))
        assertEquals(MqttMultipathPolicy.DeliveryStats(0, null, null, null),
            policy.diagnostics(341000).verifiedDelivery.getValue("emqx"))
    }

    @Test fun deliveryDiagnosticsForgetPeerAndResetNetwork() {
        val policy = ready()
        listOf("private-a", "private-b").forEach { peer ->
            policy.reserve(peer, attempt(peer = peer, message = peer))
            policy.brokerAck(peer, "emqx", 1)
            policy.acceptVerifiedReceipt(peer, peer, hash, peer, 1000)
        }
        val snapshot = policy.diagnostics(1000)
        assertFalse(snapshot.toString().contains("private-"))
        policy.forgetPeer("private-a")
        assertEquals(1, policy.diagnostics(1000).verifiedDelivery.getValue("emqx").samples)
        assertEquals(2, snapshot.verifiedDelivery.getValue("emqx").samples)
        policy.setNetwork("changed")
        assertEquals(0, policy.diagnostics(1000).verifiedDelivery.getValue("emqx").samples)
    }

    @Test fun negativeDeliveryTimeDoesNotCreateSample() {
        val policy = ready()
        policy.reserve("attempt", attempt())
        policy.acceptVerifiedReceipt("peer", "m", hash, "attempt", -1)
        assertEquals(0, policy.diagnostics(1000).verifiedDelivery.getValue("emqx").samples)
    }

    @Test fun textHedgesButCriticalControlRacesImmediately() {
        val policy = ready()
        assertEquals(listOf(0L, 2000L, 4000L), plan(policy).map { it.delayMs })
        assertEquals(listOf(0L, 0L, 0L), plan(policy, MqttMultipathPolicy.Traffic.CONTROL).map { it.delayMs })
    }

    @Test fun progressAndLargePacketsAreNotTripled() {
        val policy = ready()
        assertEquals(1, plan(policy, size = 65_537).size)
        assertEquals(1, plan(policy, MqttMultipathPolicy.Traffic.FINAL, size = 65_537).size)
        assertEquals(1, plan(policy, MqttMultipathPolicy.Traffic.PROGRESS).size)
        assertEquals(1, plan(policy, MqttMultipathPolicy.Traffic.CHUNK).size)
    }

    @Test fun receiptsPreferIngressWithOrderedFallbacks() {
        val policy = ready()
        brokers.forEach { broker ->
            val result = plan(policy, MqttMultipathPolicy.Traffic.RECEIPT, ingress = broker)
            assertEquals(broker, result.first().brokerId)
            assertEquals(brokers, result.map { it.brokerId }.toSet())
            assertTrue(result.all { it.delayMs == 0L })
        }
    }

    @Test fun oneDisconnectDoesNotInvalidateOtherPaths() {
        val policy = ready()
        policy.disconnected("emqx", 1)
        assertEquals(brokers - "emqx", plan(policy).map { it.brokerId }.toSet())
    }

    @Test fun staleCallbacksCannotChangeNewGeneration() {
        val policy = ready()
        policy.connected("emqx", 2)
        assertFalse(policy.disconnected("emqx", 1))
        assertFalse(policy.subscribed("emqx", 1, setOf("inbox")))
        assertFalse(plan(policy).any { it.brokerId == "emqx" })
        assertTrue(policy.subscribed("emqx", 2, setOf("inbox")))
        assertTrue(plan(policy).any { it.brokerId == "emqx" })
        assertNotEquals(MqttMultipathPolicy.PhysicalKey("emqx", 1, 7),
            MqttMultipathPolicy.PhysicalKey("hivemq", 1, 7))
    }

    @Test fun allOfflineThenAnyOnePathCanRecover() {
        val policy = ready()
        brokers.forEach { policy.disconnected(it, 1) }
        assertTrue(plan(policy).isEmpty())
        policy.connected("mosquitto", 2)
        policy.subscribed("mosquitto", 2, setOf("inbox"))
        assertEquals(listOf("mosquitto"), plan(policy).map { it.brokerId })
    }

    @Test fun peerReceiveSetRestrictsSendingAndNoIntersectionQueues() {
        val policy = ready()
        policy.acceptVerifiedResume("peer", route(2, setOf("hivemq")), 0)
        assertEquals(listOf("hivemq"), plan(policy).map { it.brokerId })
        policy.disconnected("hivemq", 1)
        assertTrue(plan(policy).isEmpty())
    }

    @Test fun resumeReplaysCannotRevertOrExtendRoutes() {
        val policy = ready()
        assertTrue(policy.acceptVerifiedResume("peer", route(2, expiry = 200_000), 0))
        assertFalse(policy.acceptVerifiedResume("peer", route(1), 0))
        assertFalse(policy.acceptVerifiedResume("peer", route(2, expiry = 250_000), 0))
        assertTrue(plan(policy, now = 201_000).isEmpty())
    }

    @Test fun invalidCapabilitiesAndMissingChunkReceiptsAreRejected() {
        val policy = ready()
        for (route in listOf(route(0), route(2, setOf("unknown")), route(2, size = 0),
                             route(2, expiry = 300_001), route(2, size = 1_048_577))) {
            assertFalse(policy.acceptVerifiedResume("peer", route, 0))
        }
        policy.acceptVerifiedResume("peer", route(2, chunkAcks = false), 0)
        assertTrue(plan(policy, MqttMultipathPolicy.Traffic.CHUNK).isEmpty())
    }

    @Test fun pathAndPeerPacketLimitsUseEncodedSize() {
        val policy = ready()
        policy.acceptVerifiedResume("peer", route(2, size = 1024), 0)
        assertTrue(plan(policy, size = 1025).isEmpty())
        policy.connected("emqx", 2, 512)
        policy.subscribed("emqx", 2, setOf("inbox"))
        assertFalse(plan(policy, size = 1024).any { it.brokerId == "emqx" })
    }

    @Test fun brokerAckDoesNotEndMessageRace() {
        val policy = ready()
        assertTrue(policy.reserve("attempt", attempt()))
        assertFalse(policy.brokerAck("attempt", "hivemq", 1))
        assertTrue(policy.brokerAck("attempt", "emqx", 1))
        assertTrue(policy.pending("peer", "m"))
        assertEquals(0, policy.diagnostics().inflightPackets)
    }

    @Test fun verifiedReceiptIsBoundAndRetiresMatchingCopiesOnly() {
        val policy = ready()
        brokers.forEach { policy.reserve(it, attempt(path = it)) }
        policy.reserve("another", attempt(message = "another"))
        assertTrue(policy.acceptVerifiedReceipt("other", "m", hash, "emqx", 200).isEmpty())
        assertTrue(policy.acceptVerifiedReceipt("peer", "m", "b".repeat(64), "emqx", 200).isEmpty())
        assertEquals(brokers, policy.acceptVerifiedReceipt("peer", "m", hash, "emqx", 200))
        assertTrue(policy.pending("peer", "another"))
    }

    @Test fun changedHashCannotReuseMessageId() {
        val policy = ready()
        assertTrue(policy.reserve("one", attempt()))
        assertFalse(policy.reserve("two", attempt(contentHash = "b".repeat(64))))
    }

    @Test fun measuredRttChangesRankingButNewNetworkClearsIt() {
        val policy = ready()
        policy.setNetwork("wifi")
        policy.reserve("fast", attempt(path = "mosquitto"))
        policy.acceptVerifiedReceipt("peer", "m", hash, "fast", 20)
        assertEquals("mosquitto", plan(policy).first().brokerId)
        assertEquals(2000L, plan(policy)[1].delayMs)
        policy.setNetwork("cellular")
        assertEquals(2000L, plan(policy)[1].delayMs)
    }

    @Test fun percentileHedgeNeedsTwentyDistinctStoredReceipts() {
        val policy = ready()
        repeat(20) { index ->
            val key = "sample-$index"
            assertTrue(policy.reserve(key, attempt(path = "mosquitto", message = key)))
            policy.brokerAck(key, "mosquitto", 1)
            policy.acceptVerifiedReceipt("peer", key, hash, key, 20)
            assertEquals(if (index < 19) 2000L else 100L, plan(policy)[1].delayMs)
        }
    }

    @Test fun chunkRetriesAvoidPreviousPath() {
        val policy = ready()
        val first = plan(policy, MqttMultipathPolicy.Traffic.CHUNK).first().brokerId
        assertNotEquals(first, plan(policy, MqttMultipathPolicy.Traffic.CHUNK, attempted = setOf(first)).first().brokerId)
    }

    @Test fun coldPathHedgeUsesTwentyPeerSamplesAcrossHealthyPaths() {
        val policy = ready()
        repeat(20) { index ->
            val key = "spread-$index"
            val path = brokers.sorted()[index % 3]
            assertTrue(policy.reserve(key, attempt(path = path, message = key)))
            policy.brokerAck(key, path, 1)
            policy.acceptVerifiedReceipt("peer", key, hash, key, 800)
            assertEquals(if (index < 19) 2000L else 1200L, plan(policy)[1].delayMs)
        }
        assertTrue(plan(policy, MqttMultipathPolicy.Traffic.CONTROL).all { it.delayMs == 0L })
        policy.disconnected("emqx", 1)
        assertEquals(2000L, plan(policy)[1].delayMs)
    }

    @Test fun peerAggregateDoesNotUseAnotherPeerOrNetwork() {
        val policy = ready()
        policy.acceptVerifiedResume("other", route(), 0)
        repeat(20) { index ->
            val key = "other-$index"
            val path = brokers.sorted()[index % 3]
            assertTrue(policy.reserve(key, attempt(path = path, peer = "other", message = key)))
            policy.brokerAck(key, path, 1)
            policy.acceptVerifiedReceipt("other", key, hash, key, 800)
        }
        assertEquals(2000L, plan(policy)[1].delayMs)
        assertEquals(1200L, plan(policy, peer = "other")[1].delayMs)
        policy.setNetwork("new-network")
        assertEquals(2000L, plan(policy, peer = "other")[1].delayMs)
    }

    @Test fun coldHedgeBudgetDoesNotRedefineUnknownPathRanking() {
        val policy = ready()
        policy.reserve("slow", attempt(path = "hivemq"))
        policy.acceptVerifiedReceipt("peer", "m", hash, "slow", 800)
        assertNotEquals("hivemq", plan(policy)[0].brokerId)
        assertEquals(2000L, plan(policy)[1].delayMs)
    }

    @Test fun maturePrimarySamplesTakePrecedenceOverSlowerPeerAggregate() {
        val policy = ready()
        listOf("mosquitto" to 200L, "hivemq" to 800L).forEach { (path, elapsed) ->
            repeat(20) { index ->
                val key = "mature-$path-$index"
                assertTrue(policy.reserve(key, attempt(path = path, message = key)))
                policy.brokerAck(key, path, 1)
                policy.acceptVerifiedReceipt("peer", key, hash, key, elapsed)
            }
        }
        val result = plan(policy)
        assertEquals("mosquitto", result[0].brokerId)
        assertEquals(300L, result[1].delayMs)
    }

    @Test fun capacityIsGlobalAndChunksLeaveMessageAndControlSlots() {
        val policy = ready()
        repeat(9) { assertTrue(policy.reserve("$it", attempt(peer = "$it", path = brokers.sorted()[it % 3],
            traffic = MqttMultipathPolicy.Traffic.CHUNK))) }
        assertFalse(policy.reserve("chunk", attempt(traffic = MqttMultipathPolicy.Traffic.CHUNK)))
        assertTrue(policy.reserve("text", attempt()))
        assertFalse(policy.reserve("ordinary", attempt()))
        assertTrue(policy.reserve("stop", attempt(traffic = MqttMultipathPolicy.Traffic.CONTROL)))
        assertTrue(policy.reserve("final", attempt(traffic = MqttMultipathPolicy.Traffic.FINAL)))
        assertFalse(policy.reserve("extra", attempt(traffic = MqttMultipathPolicy.Traffic.CONTROL)))
        assertEquals(12, policy.diagnostics().inflightPackets)
    }

    @Test fun concurrentReservationsCannotExceedLimits() {
        val policy = ready()
        val executor = Executors.newFixedThreadPool(20)
        try {
            val results = executor.invokeAll((0 until 200).map { index -> Callable {
                policy.reserve("$index", attempt(peer = "$index", path = brokers.sorted()[index % 3],
                    traffic = MqttMultipathPolicy.Traffic.CHUNK))
            } })
            assertEquals(9, results.count { it.get() })
            assertTrue(policy.reserve("text", attempt()))
        } finally { executor.shutdownNow() }
    }

    @Test fun perPeerBytesAndExpiredAttemptsAreBounded() {
        val policy = ready()
        assertTrue(policy.reserve("one", attempt(size = 1_048_576)))
        assertTrue(policy.reserve("two", attempt(size = 917_504)))
        assertFalse(policy.reserve("three", attempt()))
        assertEquals(setOf("one", "two"), policy.expireAttempts(1))
        assertEquals(0L, policy.diagnostics().inflightBytes)
    }

    @Test fun slowIngressLeavesSlotsForOtherReadyPaths() {
        val policy = ready()
        repeat(8) { assertTrue(policy.reserve("$it", attempt(message = "$it", traffic = MqttMultipathPolicy.Traffic.RECEIPT))) }
        assertFalse(policy.reserve("blocked", attempt(traffic = MqttMultipathPolicy.Traffic.RECEIPT)))
        val result = plan(policy, MqttMultipathPolicy.Traffic.RECEIPT, ingress = "emqx")
        assertEquals(setOf("hivemq", "mosquitto"), result.map { it.brokerId }.toSet())
        result.forEach { assertTrue(policy.reserve("chat-${it.brokerId}", attempt(path = it.brokerId))) }
        result.forEach { assertTrue(policy.reserve(it.brokerId, attempt(path = it.brokerId, traffic = MqttMultipathPolicy.Traffic.RECEIPT))) }
        assertFalse(policy.reserve("full", attempt(path = "hivemq", traffic = MqttMultipathPolicy.Traffic.RECEIPT)))
    }

    @Test fun loneReadyPathCanStillUseFullExistingBudget() {
        val policy = ready()
        listOf("hivemq", "mosquitto").forEach { policy.disconnected(it, 1) }
        repeat(12) { assertTrue(policy.reserve("$it", attempt(message = "$it", traffic = MqttMultipathPolicy.Traffic.RECEIPT))) }
        assertFalse(policy.reserve("full", attempt(traffic = MqttMultipathPolicy.Traffic.RECEIPT)))
    }

    @Test fun fastestPeerReceiptDoesNotReleaseInFlightCopies() {
        val policy = ready()
        brokers.forEach { policy.reserve(it, attempt(path = it)) }
        policy.acceptVerifiedReceipt("peer", "m", hash, "hivemq", 200)
        assertFalse(policy.pending("peer", "m"))
        assertEquals(3, policy.diagnostics().inflightPackets)
        policy.brokerAck("hivemq", "hivemq", 1)
        assertEquals(2, policy.diagnostics().inflightPackets)
        policy.disconnected("emqx", 1)
        policy.brokerAck("mosquitto", "mosquitto", 1)
        assertEquals(0, policy.diagnostics().pendingAttempts)
    }

    @Test fun inflightLoadDistributesChunksAcrossEqualPaths() {
        val policy = ready()
        val selected = mutableSetOf<String>()
        repeat(3) { index ->
            val path = plan(policy, MqttMultipathPolicy.Traffic.CHUNK, size = 1_048_576).first().brokerId
            selected.add(path)
            assertTrue(policy.reserve("$index", attempt(path = path, peer = "$index", size = 1_048_576)))
        }
        assertEquals(brokers, selected)
    }

    @Test fun revocationRemovesPeerRouteAndPendingCopies() {
        val policy = ready()
        policy.reserve("attempt", attempt())
        policy.forgetPeer("peer")
        assertTrue(plan(policy).isEmpty())
        assertFalse(policy.pending("peer", "m"))
    }

    @Test fun unsubscribeInvalidatesAllPaths() {
        val policy = ready()
        policy.unsubscribe(setOf("inbox"))
        assertTrue(plan(policy).isEmpty())
    }
}

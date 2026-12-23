package com.galaxyssi.chat

import org.json.JSONObject
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MqttPeerRoutesTest {
    private val rig = MqttPoolTestRig()
    private val binding = MqttPeerRoutes.Binding("pair", "a".repeat(64), "b".repeat(64), "c".repeat(43),
        "outbox", setOf("outbox"), setOf("inbox"))
    private class Store : MqttPeerRoutes.Persistence {
        val issued = mutableMapOf<String, MqttRouteAdvertisement>()
        val recorded = mutableMapOf<String, MqttRouteAdvertisement>()
        val forgotten = mutableListOf<String>()
        private val counters = mutableMapOf<String, Long>()
        override fun issue(peer: String, sender: String, receiver: String, brokers: Set<String>, at: Long): MqttRouteAdvertisement {
            val epoch = (counters[peer] ?: 0L) + 1
            counters[peer] = epoch
            return MqttRouteAdvertisement(sender, receiver, epoch, UUID.randomUUID().toString().replace("-", ""),
                at, at + MqttBrokerCatalog.RESUME_TTL_MS, brokers, MqttBrokerCatalog.PACKET_BYTES).also { issued[peer] = it }
        }
        override fun record(peer: String, advertisement: MqttRouteAdvertisement, at: Long): Boolean {
            val old = recorded[peer]
            if (old != null && advertisement.epoch <= old.epoch) return advertisement == old
            recorded[peer] = advertisement
            return true
        }
        override fun forget(peer: String) { recorded.remove(peer); forgotten.add(peer) }
    }
    private val store = Store()
    private val notifications = mutableListOf<String>()
    private val routes = MqttPeerRoutes(rig.transport, store, { raw, _ -> raw }, notifications::add,
        now = rig.clock::get, wall = rig.wall::get)
    @After fun close() { rig.close() }
    private fun start(bindings: List<MqttPeerRoutes.Binding> = listOf(binding)) {
        routes.replace(bindings)
        rig.classifier = routes::classify
        rig.start(bindings.flatMapTo(linkedSetOf()) { it.receiveTopics })
        routes.maintenance()
    }
    private fun remote(ours: MqttPeerRoutes.Binding = binding, epoch: Long = 1, brokers: Set<String> = setOf("hivemq")) =
        MqttRouteAdvertisement(ours.receiver, ours.sender, epoch, epoch.toString(16).padStart(32, '0'), rig.wall.get(),
            rig.wall.get() + MqttBrokerCatalog.RESUME_TTL_MS, brokers, MqttBrokerCatalog.PACKET_BYTES)
    private fun ack(ours: MqttPeerRoutes.Binding = binding, advertisement: MqttRouteAdvertisement = remote(ours)): JSONObject {
        val local = store.issued.getValue(ours.scope)
        return JSONObject().put("type", "link_resume_ack").put("advertisement", advertisement.toWire())
            .put("acknowledged_resume_id", local.resumeId).put("acknowledged_route_epoch", local.epoch)
            .put("acknowledged_digest", local.digest())
    }
    private fun receive(payload: JSONObject, ours: MqttPeerRoutes.Binding = binding, broker: String = "hivemq") =
        routes.handleVerified(ours.scope, payload, rig.ingress(broker), ours.identity)
    private fun sentCount() = rig.clients.values.flatten().sumOf { it.sent.size }

    @Test fun queuedImageRefreshesAuthenticatedPathsButNeverCrossesPairings() {
        start()
        receive(ack())
        val wire = JSONObject().put("scheme", "signal").put("from", "phone").put("to", "pc")
            .put("body", "x".repeat(70000)).toString()
        val raw = JSONObject(MqttWireSizingPolicy.encode(wire).first())
        val seen = mutableListOf<String>()
        fun prepare() = routes.chunkPublication("outbox", raw, binding.identity, emptySet()) { path, _ ->
            seen.add(path)
        }!!
        val queued = prepare()
        assertNull(queued.authorizedPaths?.get("tail"))
        rig.transport.policy.directGeneration = { 42L }
        val direct = prepare()
        assertEquals(42L, queued.currentPaths!!()["tail"])
        rig.transport.policy.directGeneration = { 43L }
        assertEquals(43L, direct.currentPaths!!()["tail"])
        assertThrows(IllegalStateException::class.java) { direct.onPath!!("tail", 42L) }
        rig.transport.policy.directGeneration = { null }
        val message = MqttMessage("sealed-image".toByteArray()).apply { qos = 1 }
        rig.transport.publish("outbox", message, publication = direct.copy(authorizedPaths = mapOf("tail" to 42L)))
        assertEquals(listOf("hivemq"), seen)
        routes.replace(listOf(binding.copy(secret = "f".repeat(43))))
        assertTrue(queued.currentPaths.invoke().isEmpty())
        assertThrows(org.eclipse.paho.client.mqttv3.MqttException::class.java) {
            rig.transport.publish("outbox", message, publication = queued)
        }
        assertEquals(1, seen.size)
    }

    @Test fun unansweredHeartbeatCanUseAuthenticatedMqttWhileDirectStillLooksConnected() {
        start()
        receive(ack())
        rig.transport.policy.directGeneration = { 42L }
        routes.refreshControlLease("outbox")
        val bytes = "heartbeat-test".toByteArray()
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        assertEquals(42L, descriptor.authorizedPaths?.get("tail"))
        val before = sentCount()
        rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 },
            publication = descriptor.copy(preferMqtt = true))
        assertEquals(before + 1, sentCount())
        assertArrayEquals(bytes, rig.clients.getValue("hivemq").last().sent.last().message.payload)
        assertEquals("tail", rig.transport.policy.plan(binding.scope, "normal",
            MqttMultipathPolicy.Traffic.CONTROL, bytes.size, binding.receiveTopics, 1).single().brokerId)
    }

    @Test fun transientQueryRacesIdenticalCiphertextButRegistersOnlyOnePhysicalToken() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val bytes = "already-encrypted-wire".toByteArray()
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        val before = sentCount()
        rig.completed.clear()
        val token = rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 },
            publication = descriptor)
        assertEquals(before + 3, sentCount())
        assertEquals(listOf(token.messageId to true), rig.completed.toList())
        rig.clients.values.forEach { assertArrayEquals(bytes, it.last().sent.last().message.payload) }
        assertEquals(0, rig.transport.policy.diagnostics().inflightPackets)
    }

    @Test fun transientQueryRequiresTheCurrentAuthenticatedRelationship() {
        start()
        assertNull(routes.transientPublication("outbox", byteArrayOf(1), binding.secret))
        receive(ack())
        assertNull(routes.transientPublication("outbox", byteArrayOf(1), "wrong-secret"))
        val descriptor = routes.transientPublication("outbox", byteArrayOf(1), binding.secret)!!
        val before = sentCount()
        routes.replace(emptyList())
        assertThrows(IllegalArgumentException::class.java) { descriptor.onPath!!("hivemq", 1L) }
        assertEquals(before, sentCount())
    }

    @Test fun transientQueryDoesNotTriplicateTheCapacityBudget() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        rig.earlyAck = false
        val message = MqttMessage("sealed-query".toByteArray()).apply { qos = 1 }
        val descriptor = routes.transientPublication("outbox", message.payload, binding.secret)!!
        repeat(MqttBrokerCatalog.INFLIGHT_PACKETS - MqttBrokerCatalog.CONTROL_RESERVE) {
            rig.transport.publish("outbox", message,
                publication = descriptor.copy(traffic = MqttMultipathPolicy.Traffic.MESSAGE))
        }
        val before = sentCount()
        assertNotNull(rig.transport.publishTransientControl("outbox", message, publication = descriptor))
        assertEquals(before + MqttBrokerCatalog.CONTROL_RESERVE, sentCount())
        assertEquals(MqttBrokerCatalog.INFLIGHT_PACKETS, rig.transport.policy.diagnostics().inflightPackets)
        assertThrows(MqttPoolTransport.BackpressureException::class.java) {
            rig.transport.publishTransientControl("outbox", message, publication = descriptor)
        }
    }

    @Test fun largeTransientResultRetainsOrdinarySinglePathAdmission() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val bytes = ByteArray(MqttBrokerCatalog.SMALL_PACKET_BYTES)
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        assertEquals(MqttMultipathPolicy.Traffic.MESSAGE, descriptor.traffic)
        val before = sentCount()
        rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 }, publication = descriptor)
        assertEquals(before + 1, sentCount())
    }

    @Test fun oneChangedPathDoesNotAuthorizeItOrBlockOtherAuthorizedPaths() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val bytes = "sealed-query".toByteArray()
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        val checked = mutableListOf<String>()
        val before = sentCount()
        val selected = descriptor.copy(onPath = { broker, generation ->
            checked.add(broker)
            require(broker != "emqx") { "Changed route" }
            descriptor.onPath!!(broker, generation)
        })
        rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 }, publication = selected)
        assertEquals(MqttBrokerCatalog.brokers.keys, checked.toSet())
        assertEquals(before + 2, sentCount())
        assertEquals(0, rig.transport.policy.diagnostics().inflightPackets)
    }

    @Test fun revocationBetweenCopiesStopsTheRemainingPublications() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val bytes = "sealed-query".toByteArray()
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        var checked = 0
        val selected = descriptor.copy(onPath = { broker, generation ->
            if (++checked == 2) routes.replace(emptyList())
            descriptor.onPath!!(broker, generation)
        })
        val before = sentCount()
        rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 }, publication = selected)
        assertEquals(before + 1, sentCount())
        assertEquals(0, rig.transport.policy.diagnostics().inflightPackets)
    }

    @Test fun expiredTransientPublicationCannotSendOrRetainCapacity() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val bytes = "sealed-query".toByteArray()
        val descriptor = routes.transientPublication("outbox", bytes, binding.secret)!!
        rig.wall.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS + 1)
        val before = sentCount()
        assertThrows(IllegalArgumentException::class.java) {
            rig.transport.publishTransientControl("outbox", MqttMessage(bytes).apply { qos = 1 }, publication = descriptor)
        }
        assertEquals(before, sentCount())
        assertEquals(0, rig.transport.policy.diagnostics().inflightPackets)
    }

    @Test fun queryReadinessRequiresTheRequestedPeerEvenWhenAnotherPeerIsReady() {
        val other = binding.copy(scope = "other", receiver = "d".repeat(64), secret = "e".repeat(43),
            sendTopic = "other-out", sendTopics = setOf("other-out"), receiveTopics = setOf("other-in"))
        start(listOf(binding, other))
        receive(ack(other), other)
        assertTrue(routes.anyReady())
        assertEquals("route_unconfirmed_local_epoch", MqttQueryDeliveryPolicy.readiness(true, binding.sendTopic, true, routes))
        assertEquals("ready", MqttQueryDeliveryPolicy.readiness(true, other.sendTopic, true, routes))
        assertEquals("route_missing_binding", MqttQueryDeliveryPolicy.readiness(true, "unbound", true, routes))
        receive(ack())
        assertEquals("ready", MqttQueryDeliveryPolicy.readiness(true, binding.sendTopic, true, routes))
        assertEquals("transport_disconnected", MqttQueryDeliveryPolicy.readiness(true, binding.sendTopic, false, routes))
        assertEquals("context_unavailable", MqttQueryDeliveryPolicy.readiness(false, binding.sendTopic, true, routes))
        assertEquals("topic_unavailable", MqttQueryDeliveryPolicy.readiness(true, "", true, routes))
        assertEquals("route_manager_unavailable", MqttQueryDeliveryPolicy.readiness(true, binding.sendTopic, true, null))
    }

    @Test fun localApprovalEnablesExistingHandshakeAndWakesPendingDeliveryOnce() {
        val pending = binding.copy(enabled = false)
        val second = binding.copy(scope = "second", receiver = "d".repeat(64), secret = "e".repeat(43),
            sendTopic = "second-out", sendTopics = setOf("second-out"), receiveTopics = setOf("second-in"))
        start(listOf(pending, second))
        receive(ack(), pending)
        receive(ack(second), second)
        assertFalse(routes.ready(binding.scope))
        assertEquals("inactive_binding", routes.blockedReasonForTopic(binding.sendTopic))
        assertNull(routes.prepareDelivery(binding.sendTopic, wire(), "pending", MqttMultipathPolicy.Traffic.MESSAGE))
        val local = store.issued.getValue(binding.scope)
        val otherLocal = store.issued.getValue(second.scope)
        notifications.clear()

        routes.replace(listOf(binding, second))

        assertTrue(routes.ready(binding.scope))
        assertNotNull(routes.prepareDelivery(binding.sendTopic, wire(), "pending", MqttMultipathPolicy.Traffic.MESSAGE))
        assertEquals(listOf(binding.scope), notifications)
        assertEquals(local, store.issued.getValue(binding.scope))
        assertEquals(otherLocal, store.issued.getValue(second.scope))
        assertTrue(routes.ready(second.scope))
        assertTrue(store.forgotten.isEmpty())
        routes.replace(listOf(binding, second))
        assertEquals(listOf(binding.scope), notifications)
    }

    @Test fun approvalWithoutVerifiedHandshakeDoesNotAuthorizeDelivery() {
        start(listOf(binding.copy(enabled = false)))
        notifications.clear()
        routes.replace(listOf(binding))
        assertFalse(routes.ready(binding.scope))
        assertNull(routes.prepareDelivery(binding.sendTopic, wire(), "pending", MqttMultipathPolicy.Traffic.MESSAGE))
        assertTrue(notifications.isEmpty())
        receive(ack())
        assertTrue(routes.ready(binding.scope))
        assertEquals(listOf(binding.scope), notifications)
        routes.replace(listOf(binding.copy(enabled = false)))
        assertFalse(routes.ready(binding.scope))
        assertNull(routes.prepareDelivery(binding.sendTopic, wire(), "pending", MqttMultipathPolicy.Traffic.MESSAGE))
    }

    @Test fun routineLeaseRenewalsDoNotRestartApplicationRecovery() {
        start()
        receive(ack())
        assertEquals(listOf("pair"), notifications)
        repeat(100) { index ->
            val step = MqttBrokerCatalog.RESUME_TTL_MS / 2 + 1
            rig.clock.addAndGet(step)
            rig.wall.addAndGet(step)
            routes.maintenance()
            assertTrue(routes.ready("pair"))
            receive(ack(advertisement = remote(epoch = index + 2L)))
            assertTrue(routes.ready("pair"))
        }
        assertEquals(listOf("pair"), notifications)
    }

    @Test fun expiredVerifiedLeaseWakesRecoveryAgain() {
        start()
        receive(ack())
        rig.wall.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS + 1)
        rig.clock.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS + 1)
        routes.maintenance()
        receive(ack(advertisement = remote(epoch = 2)))
        assertEquals(listOf("pair", "pair"), notifications)
    }

    @Test fun blockedSendRenewsOnlyItsOwnAuthenticatedRoute() {
        val second = binding.copy(scope = "second", receiver = "d".repeat(64), secret = "e".repeat(43),
            sendTopic = "second-out", sendTopics = setOf("second-out"), receiveTopics = setOf("second-in"))
        start(listOf(binding, second))
        receive(ack())
        receive(ack(second), second)
        val secondEpoch = store.issued.getValue(second.scope).epoch
        val oldAck = ack()
        val oldEpoch = store.issued.getValue(binding.scope).epoch
        rig.transport.policy.forgetPeer(binding.scope)
        assertFalse(routes.ready(binding.scope))
        assertFalse(routes.recoverBlockedSend(binding.sendTopic))
        rig.clock.addAndGet(30_001)
        rig.wall.addAndGet(30_001)
        assertTrue(routes.recoverBlockedSend(binding.sendTopic))
        routes.maintenance()
        assertTrue(store.issued.getValue(binding.scope).epoch > oldEpoch)
        assertFalse(routes.ready(binding.scope))
        assertEquals(secondEpoch, store.issued.getValue(second.scope).epoch)
        assertTrue(routes.ready(second.scope))
        assertTrue(receive(oldAck))
        assertFalse(routes.ready(binding.scope))
        receive(ack(advertisement = remote(epoch = 2)))
        assertTrue(routes.ready(binding.scope))
    }

    @Test fun unverifiedPeerCannotTriggerRepeatedRouteRecovery() {
        start()
        val epoch = store.issued.getValue(binding.scope).epoch
        assertFalse(routes.recoverBlockedSend(binding.sendTopic))
        rig.clock.addAndGet(30_001)
        rig.wall.addAndGet(30_001)
        assertFalse(routes.recoverBlockedSend(binding.sendTopic))
        routes.maintenance()
        assertEquals(epoch, store.issued.getValue(binding.scope).epoch)
    }

    @Test fun healthyOrOfflineRouteNeverForcesRecovery() {
        start()
        receive(ack())
        val issued = store.issued.getValue(binding.scope)
        rig.clock.addAndGet(30_001)
        rig.wall.addAndGet(30_001)
        assertFalse(routes.recoverBlockedSend(binding.sendTopic))
        routes.maintenance()
        assertEquals(issued, store.issued.getValue(binding.scope))
        rig.transport.networkUnavailable()
        assertFalse(routes.recoverBlockedSend(binding.sendTopic))
    }

    private fun wire() = JSONObject().put("scheme", "signal").put("from", "alice").put("to", "bob")
        .put("signal_type", "prekey").put("message_type", 3).put("body", "AQIDBA==")
    private fun deliveryFrames() = rig.clients.values.flatten().flatMap { it.sent }.mapNotNull {
        val value = JSONObject(String(it.message.payload, Charsets.UTF_8))
        if (!value.has(MqttDeliveryEnvelope.FIELD)) null else MqttDeliveryEnvelope.parseVerifiedFrame(value,
            binding.sender, binding.receiver, value.getJSONObject(MqttDeliveryEnvelope.FIELD).getString("broker_id"))
    }
    private fun publishDelivery(traffic: MqttMultipathPolicy.Traffic = MqttMultipathPolicy.Traffic.MESSAGE) {
        val delivery = requireNotNull(routes.prepareDelivery("outbox", wire(), "message", traffic))
        rig.transport.publishDelivery("outbox", delivery)
    }

    @Test fun preparedDeliveryUsesAuthenticatedRouteAndOwnsImmutableSignalCopy() {
        start()
        assertNull(routes.prepareDelivery("outbox", wire(), "message", MqttMultipathPolicy.Traffic.MESSAGE))
        receive(ack())
        val original = wire()
        val delivery = requireNotNull(routes.prepareDelivery("outbox", original, "message", MqttMultipathPolicy.Traffic.MESSAGE))
        original.put("body", "changed")
        rig.transport.publishDelivery("outbox", delivery)
        val frame = deliveryFrames().single()
        assertEquals("hivemq", frame.attempt.brokerId)
        assertEquals(MqttDeliveryEnvelope.contentHash(wire()), frame.message.contentHash)
        assertEquals(binding.scope, delivery.peer)
        assertEquals(1, rig.completed.size)
        assertEquals(1, rig.transport.delivery.diagnostics().messages)
    }

    @Test fun storedAckOnAnotherBrokerCommitsOnceAndCancelsOnlyUnsentCopies() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        publishDelivery()
        val frame = deliveryFrames().single()
        val receipt = frame.receiptAfterStore("message", frame.message.contentHash)
        val alternate = MqttBrokerCatalog.brokers.keys.first { it != frame.attempt.brokerId }
        var committed = 0
        assertEquals(true to true, routes.acceptDeliveryReceipt(binding.scope, receipt, rig.ingress(alternate), binding.identity) { committed++ })
        assertEquals(true to false, routes.acceptDeliveryReceipt(binding.scope, receipt, rig.ingress(alternate), binding.identity) { committed++ })
        rig.clock.addAndGet(MqttBrokerCatalog.UNMEASURED_HEDGE_MS * 2 + 100)
        rig.transport.delivery.tick()
        assertEquals(1, committed)
        assertEquals(1, deliveryFrames().size)
        assertEquals(0, rig.transport.delivery.diagnostics().messages)
    }

    @Test fun failedReceiptCommitLeavesBackupEligible() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        publishDelivery()
        val frame = deliveryFrames().single()
        assertThrows(IllegalStateException::class.java) {
            routes.acceptDeliveryReceipt(binding.scope, frame.receiptAfterStore("message", frame.message.contentHash),
                rig.ingress(frame.attempt.brokerId), binding.identity) { error("storage unavailable") }
        }
        rig.clock.addAndGet(MqttBrokerCatalog.UNMEASURED_HEDGE_MS * 2 + 100)
        rig.transport.delivery.tick()
        assertEquals(3, deliveryFrames().size)
    }

    @Test fun receiptWrongIdentityOrChangedPairCannotCommit() {
        start()
        receive(ack())
        publishDelivery()
        val frame = deliveryFrames().single()
        val receipt = frame.receiptAfterStore("message", frame.message.contentHash)
        var committed = 0
        assertThrows(IllegalArgumentException::class.java) {
            routes.acceptDeliveryReceipt(binding.scope, receipt, rig.ingress("hivemq"), binding.identity.dropLast(1) + "d".repeat(43)) { committed++ }
        }
        routes.replace(listOf(binding.copy(secret = "d".repeat(43))))
        assertThrows(IllegalArgumentException::class.java) {
            routes.acceptDeliveryReceipt(binding.scope, receipt, rig.ingress("hivemq"), binding.identity) { committed++ }
        }
        assertEquals(0, committed)
    }

    @Test fun lateReceiptFromDisconnectedGenerationCannotCommit() {
        start()
        receive(ack())
        publishDelivery()
        val frame = deliveryFrames().single()
        val ingress = rig.ingress("hivemq")
        rig.client("hivemq").lose()
        rig.await { rig.transport.readyPathGenerations(binding.receiveTopics)["hivemq"] == 2L }
        var committed = 0
        assertEquals(true to false, routes.acceptDeliveryReceipt(binding.scope,
            frame.receiptAfterStore("message", frame.message.contentHash), ingress, binding.identity) { committed++ })
        assertEquals(0, committed)
    }

    @Test fun preparedDeliveryCannotOutlivePairRevocation() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        publishDelivery()
        routes.replace(emptyList())
        rig.clock.addAndGet(1_000)
        rig.transport.delivery.tick()
        assertEquals(1, deliveryFrames().size)
    }

    @Test fun storedReceiptRequiresExactProofAndUsesOriginalPathWithoutRequestingAck() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        val message = MqttDeliveryEnvelope.Message("inbound", MqttDeliveryEnvelope.contentHash(wire()),
            binding.receiver, binding.sender, "message")
        val frame = MqttDeliveryEnvelope.Frame(message, MqttDeliveryEnvelope.Attempt("d".repeat(32), "mosquitto", 1))
        val before = sentCount()
        assertThrows(IllegalArgumentException::class.java) {
            routes.publishStoredReceipt(binding.scope, frame, "wrong", message.contentHash, binding.identity)
        }
        assertThrows(IllegalArgumentException::class.java) {
            routes.publishStoredReceipt(binding.scope, frame, "inbound", "e".repeat(64), binding.identity)
        }
        assertEquals(before, sentCount())
        routes.publishStoredReceipt(binding.scope, frame, "inbound", message.contentHash, binding.identity)
        assertEquals(before + 1, sentCount())
        val sent = rig.client("mosquitto").sent.last()
        val receipt = JSONObject(String(sent.message.payload, Charsets.UTF_8))
        assertFalse(receipt.has(MqttDeliveryEnvelope.FIELD))
        assertEquals(frame, MqttDeliveryEnvelope.parseVerifiedReceipt(receipt, binding.receiver, binding.sender))
    }

    @Test fun congestedAuthenticatedRouteRemainsReady() {
        start()
        receive(ack(advertisement = remote(brokers = setOf("emqx"))))
        rig.earlyAck = false
        repeat(8) { rig.publish("emqx") }
        assertTrue(routes.ready(binding.scope))
        assertNotNull(routes.classify("outbox", byteArrayOf(1)))
        assertFalse(routes.recoverBlockedSend("outbox"))
    }

    @Test fun storedReceiptPendingPubackUsesAnotherAuthenticatedPath() {
        start()
        receive(ack(advertisement = remote(brokers = MqttBrokerCatalog.brokers.keys)))
        rig.earlyAck = false
        val message = MqttDeliveryEnvelope.Message("inbound", MqttDeliveryEnvelope.contentHash(wire()),
            binding.receiver, binding.sender, "message")
        val frame = MqttDeliveryEnvelope.Frame(message, MqttDeliveryEnvelope.Attempt("d".repeat(32), "mosquitto", 1))
        val before = sentCount()
        routes.publishStoredReceipt(binding.scope, frame, "inbound", message.contentHash, binding.identity)
        rig.clock.addAndGet(500)
        routes.maintenance()
        assertEquals(before + 1, sentCount())
        rig.clock.addAndGet(500)
        routes.maintenance()
        assertEquals(before + 2, sentCount())
        assertEquals(2, rig.client("mosquitto").sent.size)
        val first = rig.client("mosquitto").sent.last()
        first.listener.onSuccess(first.token)
        rig.clock.addAndGet(1000)
        routes.maintenance()
        assertEquals(before + 2, sentCount())
    }

    @Test fun resumeUsesEveryReadyBootstrapPathButBusinessWaitsForAck() {
        start()
        assertTrue(rig.clients.values.all { it.first().sent.size == 1 })
        assertFalse(routes.ready(binding.scope))
        assertNull(routes.classify("outbox", byteArrayOf(1)))
        receive(ack())
        assertTrue(routes.ready(binding.scope))
        assertNotNull(routes.classify("outbox", byteArrayOf(1)))
    }

    @Test fun storedReceiptSurvivesResumeGapWithoutEnablingBusinessEarly() {
        start()
        val message = MqttDeliveryEnvelope.Message("inbound", MqttDeliveryEnvelope.contentHash(wire()),
            binding.receiver, binding.sender, "message")
        val frame = MqttDeliveryEnvelope.Frame(message, MqttDeliveryEnvelope.Attempt("d".repeat(32), "hivemq", 1))
        val before = sentCount()
        routes.publishStoredReceipt(binding.scope, frame, message.messageId, message.contentHash, binding.identity)
        assertFalse(routes.ready(binding.scope))
        assertNull(routes.prepareDelivery("outbox", wire(), "outgoing", MqttMultipathPolicy.Traffic.MESSAGE))
        assertEquals(before, sentCount())
        receive(ack())
        rig.clock.addAndGet(MqttBrokerCatalog.RECEIPT_RETRY_MS)
        routes.maintenance()
        assertEquals(before + 1, sentCount())
        val receipt = JSONObject(String(rig.client("hivemq").sent.last().message.payload, Charsets.UTF_8))
        assertEquals(frame, MqttDeliveryEnvelope.parseVerifiedReceipt(receipt, binding.receiver, binding.sender))
        rig.clock.addAndGet(MqttBrokerCatalog.RECEIPT_RETRY_MS)
        routes.maintenance()
        assertEquals(before + 1, sentCount())
    }

    @Test fun badProofDuringResumeCannotCreateDeferredReceipt() {
        start()
        val message = MqttDeliveryEnvelope.Message("inbound", MqttDeliveryEnvelope.contentHash(wire()),
            binding.receiver, binding.sender, "message")
        val frame = MqttDeliveryEnvelope.Frame(message, MqttDeliveryEnvelope.Attempt("d".repeat(32), "hivemq", 1))
        val before = sentCount()
        assertThrows(IllegalArgumentException::class.java) {
            routes.publishStoredReceipt(binding.scope, frame, message.messageId, "0".repeat(64), binding.identity)
        }
        routes.publishStoredReceipt(binding.scope, frame, message.messageId, message.contentHash,
            binding.identity.dropLast(1) + "wrong")
        receive(ack())
        rig.clock.addAndGet(MqttBrokerCatalog.RECEIPT_RETRY_MS)
        routes.maintenance()
        assertEquals(before, sentCount())
    }

    @Test fun pairRevocationDropsDeferredStoredReceipt() {
        start()
        val message = MqttDeliveryEnvelope.Message("inbound", MqttDeliveryEnvelope.contentHash(wire()),
            binding.receiver, binding.sender, "message")
        val frame = MqttDeliveryEnvelope.Frame(message, MqttDeliveryEnvelope.Attempt("d".repeat(32), "hivemq", 1))
        routes.publishStoredReceipt(binding.scope, frame, message.messageId, message.contentHash, binding.identity)
        val before = sentCount()
        routes.replace(emptyList())
        rig.clock.addAndGet(MqttBrokerCatalog.RECEIPT_RETRY_MS)
        routes.maintenance()
        assertEquals(before, sentCount())
    }

    @Test fun businessUsesOnlyRemoteAuthenticatedReceiveSet() {
        start()
        receive(ack())
        rig.transport.publish("outbox", org.eclipse.paho.client.mqttv3.MqttMessage(byteArrayOf(1)).apply { qos = 1 })
        assertEquals(2, rig.client("hivemq").sent.size)
        assertEquals(1, rig.client("emqx").sent.size)
        assertEquals(1, rig.completed.size)
    }

    @Test fun forgedAckCannotPersistOrGrantBusinessReadiness() {
        start()
        assertThrows(IllegalArgumentException::class.java) { receive(ack().put("acknowledged_digest", "0".repeat(64))) }
        assertTrue(store.recorded.isEmpty())
        assertFalse(routes.ready(binding.scope))
        assertThrows(IllegalArgumentException::class.java) { receive(ack().put("acknowledged_route_epoch", "1")) }
        assertTrue(store.recorded.isEmpty())
    }

    @Test fun authenticatedResumeCannotCrossPairIdentity() {
        start()
        assertThrows(IllegalArgumentException::class.java) {
            routes.handleVerified(binding.scope, ack(), rig.ingress("hivemq"), binding.identity.dropLast(1) + "d".repeat(43))
        }
        assertTrue(store.recorded.isEmpty())
    }

    private fun delayedAck(): JSONObject {
        start()
        val response = ack()
        receive(response)
        rig.client("emqx").lose()
        rig.await { rig.transport.readyPathGenerations(binding.receiveTopics)["emqx"] == 2L }
        routes.maintenance()
        return response
    }

    @Test fun delayedOldAckCannotPersistNewAdvertisementOrConfirmNewEpoch() {
        val response = delayedAck()
        val previous = store.recorded[binding.scope]
        response.put("advertisement", remote(epoch = 100).toWire())
        val before = sentCount()
        assertTrue(receive(response))
        assertEquals(previous, store.recorded[binding.scope])
        assertTrue(routes.ready(binding.scope))
        assertFalse(routes.classify("outbox", byteArrayOf(1))!!.authorizedPaths!!.containsKey("emqx"))
        assertEquals(listOf(binding.scope), notifications)
        assertEquals(before, sentCount())
        receive(ack(advertisement = remote(epoch = 2)))
        assertTrue(routes.ready(binding.scope))
        assertEquals(2L, store.recorded.getValue(binding.scope).epoch)
        assertTrue(receive(response))
        assertEquals(2L, store.recorded.getValue(binding.scope).epoch)
    }

    @Test fun malformedOrCurrentMismatchedAckIsNotClassifiedAsLate() {
        val response = delayedAck()
        val current = store.issued.getValue(binding.scope).epoch
        val previous = store.recorded[binding.scope]
        for ((field, value) in listOf("acknowledged_route_epoch" to true, "acknowledged_route_epoch" to "1",
                "acknowledged_route_epoch" to 0, "acknowledged_route_epoch" to current,
                "acknowledged_route_epoch" to current + 1, "acknowledged_resume_id" to "invalid",
                "acknowledged_digest" to JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { receive(JSONObject(response.toString()).put(field, value)) }
            assertEquals(previous, store.recorded[binding.scope])
        }
        assertTrue(routes.ready(binding.scope))
        assertFalse(routes.classify("outbox", byteArrayOf(1))!!.authorizedPaths!!.containsKey("emqx"))
    }

    @Test fun survivingLeaseExpiresAndTopicReplacementRevokesIt() {
        delayedAck()
        assertTrue(routes.ready(binding.scope))
        rig.wall.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS + 1)
        rig.clock.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS + 1)
        routes.maintenance()
        assertFalse(routes.ready(binding.scope))
        receive(ack(advertisement = remote(epoch = 2)))
        assertTrue(routes.ready(binding.scope))
        routes.replace(listOf(binding.copy(receiveTopics = setOf("changed-inbox"))))
        assertFalse(routes.ready(binding.scope))
    }

    @Test fun ackDoesNotProduceAckOfAckAndDuplicateDoesNotExtendExpiry() {
        start()
        val response = ack()
        val before = sentCount()
        receive(response)
        receive(response)
        assertEquals(before, sentCount())
        rig.wall.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS)
        rig.clock.addAndGet(MqttBrokerCatalog.RESUME_TTL_MS)
        assertFalse(routes.ready(binding.scope))
        assertThrows(IllegalArgumentException::class.java) { receive(response) }
    }

    @Test fun duplicateRequestAckIsRateLimitedPerIngress() {
        start()
        val request = remote().toWire()
        val before = sentCount()
        receive(request)
        receive(request)
        assertEquals(before + 1, sentCount())
        rig.clock.addAndGet(1_000)
        receive(request)
        assertEquals(before + 2, sentCount())
    }

    @Test fun aSecondPairCannotBorrowFirstPairsReadiness() {
        val second = binding.copy(scope = "second", receiver = "d".repeat(64), secret = "e".repeat(43),
            sendTopic = "second-out", sendTopics = setOf("second-out"), receiveTopics = setOf("second-in"))
        start(listOf(binding, second))
        receive(ack())
        assertTrue(routes.readyForTopic("outbox"))
        assertFalse(routes.readyForTopic("second-out"))
        receive(ack(second), second)
        assertTrue(routes.readyForTopic("second-out"))
    }

    @Test fun pendingPairMayAuthenticateButCannotPublishBusinessUntilApproved() {
        val pending = binding.copy(enabled = false)
        start(listOf(pending))
        receive(ack(pending), pending)
        assertFalse(routes.readyForTopic("outbox"))
        routes.replace(listOf(binding))
        assertTrue(routes.readyForTopic("outbox"))
        routes.replace(listOf(pending))
        assertNull(routes.classify("outbox", byteArrayOf(1)))
    }

    @Test fun reconnectOfSameBrokerRequiresFreshLocalEpochAck() {
        start()
        receive(ack())
        val oldAck = ack()
        val oldEpoch = store.issued.getValue(binding.scope).epoch
        val old = rig.client("hivemq")
        old.lose()
        rig.await { rig.transport.readyPathGenerations(binding.receiveTopics)["hivemq"] == 2L }
        assertFalse(routes.ready(binding.scope))
        routes.maintenance()
        assertTrue(store.issued.getValue(binding.scope).epoch > oldEpoch)
        val recorded = store.recorded[binding.scope]
        assertTrue(receive(oldAck))
        assertEquals(recorded, store.recorded[binding.scope])
        assertFalse(routes.ready(binding.scope))
        receive(ack())
        assertTrue(routes.ready(binding.scope))
    }

    @Test fun lateOldConnectionAckCannotMakeNewGenerationReady() {
        start()
        val response = ack()
        val oldIngress = rig.ingress("hivemq")
        rig.client("hivemq").lose()
        rig.await { rig.transport.readyPathGenerations(binding.receiveTopics)["hivemq"] == 2L }
        routes.handleVerified(binding.scope, response, oldIngress, binding.identity)
        assertTrue(store.recorded.isEmpty())
        assertFalse(routes.ready(binding.scope))
    }

    @Test fun revokedPairRejectsFrozenClassificationAndReplacementNeedsNewResume() {
        start()
        receive(ack())
        routes.replace(emptyList())
        assertFalse(routes.anyReady())
        assertNull(routes.classify("outbox", byteArrayOf(1)))
        assertEquals(listOf(binding.scope), store.forgotten)
        routes.replace(listOf(binding.copy(secret = "z".repeat(43))))
        assertFalse(routes.ready(binding.scope))
    }

    @Test fun invalidRegistryBatchDoesNotRemoveExistingAuthorizedPeer() {
        start()
        receive(ack())
        assertThrows(IllegalArgumentException::class.java) {
            routes.replace(listOf(binding, binding.copy(scope = "duplicate-outbound")))
        }
        assertTrue(routes.ready(binding.scope))
        assertTrue(store.forgotten.isEmpty())
    }

    @Test fun tenThousandPeersUseBoundedFairMaintenanceWithoutPerPeerThreads() {
        val many = (0 until 10_000).map { binding.copy(scope = "p$it", sendTopic = "out$it", sendTopics = setOf("out$it")) }
        start(many)
        assertEquals(16, store.issued.size)
        repeat(624) { routes.maintenance() }
        assertEquals(10_000, store.issued.size)
        assertEquals(3, rig.clients.values.sumOf { it.size })
    }
}

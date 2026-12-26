package com.galaxyssi.chat

import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Authenticated per-relationship resume. Call handleVerified only after opening that relationship's AEAD. */
internal class MqttPeerRoutes(
    private val transport: MqttPoolTransport,
    private val store: Persistence,
    private val seal: (String, String) -> String,
    private val onReady: (String) -> Unit = {},
    private val onFailure: (Throwable) -> Unit = {},
    private val onChanged: () -> Unit = {},
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wall: () -> Long = System::currentTimeMillis
) {
    interface Persistence {
        fun issue(peer: String, sender: String, receiver: String, brokers: Set<String>, at: Long): MqttRouteAdvertisement
        /** True only when newly committed or identical to the existing durable revision. */
        fun record(peer: String, advertisement: MqttRouteAdvertisement, at: Long): Boolean
        fun forget(peer: String)
    }
    data class Binding(val scope: String, val sender: String, val receiver: String, val secret: String,
        val sendTopic: String, val sendTopics: Set<String>, val receiveTopics: Set<String>, val enabled: Boolean = true,
        val phone: Boolean = false) {
        val identity get() = listOf(scope, sender, receiver, secret)
    }
    private class Peer(var binding: Binding) {
        val lock = ReentrantLock()
        var active = true
        var linkChunks = false
        var local: MqttRouteAdvertisement? = null
        var generations: Map<String, Long> = emptyMap()
        var confirmedEpoch = 0L
        var remoteEpoch = 0L
        var readyLeaseUntil = 0L
        var readyGenerations: Map<String, Long> = emptyMap()
        var nextSend = 0L
        var advertisedAddress: String? = null
        var failureUntil = 0L
        var lastVerifiedAt = Long.MIN_VALUE
        var blockedSince = Long.MIN_VALUE
        var lastRecoveryAt = Long.MIN_VALUE
        val responses = mutableMapOf<String, Pair<String, Long>>()
    }
    private val lock = Any()
    private var peers = mapOf<String, Peer>()
    private var outgoing = mapOf<String, Peer>()
    private val rotation = ArrayDeque<String>()
    private val urgent = linkedSetOf<String>()
    private val chunkFeedback = MqttChunkFeedback()
    private val receiptRetry = MqttReceiptRetry()

    fun replace(bindings: List<Binding>) {
        require(bindings.size <= MqttBrokerCatalog.MAX_PEER_ROUTES && bindings.map { it.scope }.toSet().size == bindings.size)
        val topics = bindings.flatMap { it.sendTopics }
        require(topics.toSet().size == topics.size)
        bindings.forEach { binding ->
            require(binding.scope.isNotBlank() && binding.scope.length <= 512 &&
                binding.sender.matches(Regex("[a-f0-9]{64}")) && binding.receiver.matches(Regex("[a-f0-9]{64}")) &&
                binding.sender != binding.receiver && binding.secret.matches(Regex("[A-Za-z0-9_-]{43}")) &&
                binding.receiveTopics.isNotEmpty() && binding.receiveTopics.size <= 16 &&
                binding.sendTopic in binding.sendTopics && binding.sendTopics.size <= 16 &&
                (binding.sendTopics + binding.receiveTopics).all { it.isNotEmpty() && it.length <= 512 && it.none { c -> c in "#+\u0000" } })
        }
        val newlyEnabled = mutableListOf<String>()
        synchronized(lock) {
            val retained = bindings.associate { binding ->
                var peer = peers[binding.scope]
                if (peer != null && peer.binding.identity != binding.identity) {
                    retire(peer)
                    peer = null
                }
                if (peer == null) peer = Peer(binding)
                else peer.lock.withLock {
                    if (!peer.binding.enabled && binding.enabled) newlyEnabled.add(binding.scope)
                    if (peer.binding.receiveTopics != binding.receiveTopics) {
                        peer.local = null
                        peer.confirmedEpoch = 0
                        peer.readyLeaseUntil = 0
                        peer.readyGenerations = emptyMap()
                    }
                    peer.binding = binding
                }
                binding.scope to peer
            }
            (peers.keys - retained.keys).forEach { retire(peers.getValue(it)) }
            val order = rotation.filter { it in retained }
            rotation.clear()
            rotation.addAll(order)
            rotation.addAll(retained.keys - order.toSet())
            peers = retained
            outgoing = retained.values.flatMap { p -> p.binding.sendTopics.map { it to p } }.toMap()
            urgent.retainAll(retained.keys)
        }
        // Approval can enable a route whose authenticated handshake already completed.
        newlyEnabled.filter(::ready).forEach(onReady)
    }

    private fun retire(peer: Peer) = peer.lock.withLock {
        store.forget(peer.binding.scope)
        peer.active = false
        transport.policy.forgetPeer(peer.binding.scope)
        chunkFeedback.forget(peer.binding.scope)
        receiptRetry.forget(peer.binding.scope)
    }

    fun request(scope: String) = synchronized(lock) {
        if (scope in peers && urgent.size < 64) urgent.add(scope)
    }

    private fun local(peer: Peer, at: Long): MqttRouteAdvertisement? {
        val binding = peer.binding
        val generations = transport.readyPathGenerations(binding.receiveTopics)
        if (generations.isEmpty()) return null
        val old = peer.local
        if (old == null || old.receiveBrokers != generations.keys || peer.generations != generations ||
            old.expiresAtMs - at < MqttBrokerCatalog.RESUME_TTL_MS / 2) {
            peer.local = store.issue(binding.scope, binding.sender, binding.receiver, generations.keys, at)
            peer.confirmedEpoch = 0
            peer.generations = generations
        }
        return peer.local
    }

    fun maintenance(limit: Int = 16) {
        require(limit in 1..64)
        receiptRetry.drain(now(), limit).forEach { send -> runCatching(send).onFailure(onFailure) }
        chunkFeedback.drain(now(), limit).forEach { send -> runCatching(send).onFailure(onFailure) }
        val selected = synchronized(lock) {
            val scopes = urgent.take(limit).toMutableList()
            urgent.removeAll(scopes.toSet())
            repeat(minOf(limit - scopes.size, rotation.size)) {
                val scope = rotation.removeFirst()
                rotation.addLast(scope)
                if (scope !in scopes) scopes.add(scope)
            }
            scopes.mapNotNull(peers::get)
        }
        for (peer in selected) {
            if (!peer.lock.tryLock()) continue
            val publication: Pair<Binding, MqttRouteAdvertisement>
            var changed = false
            try {
                if (!peer.active || now() < peer.failureUntil) continue
                val previous = peer.local
                val advertisement = local(peer, wall()) ?: continue
                changed = previous !== advertisement
                val address = phoneAddress(peer.binding)
                if (peer.advertisedAddress != address) {
                    peer.advertisedAddress = address
                    peer.confirmedEpoch = 0
                    peer.nextSend = 0
                }
                if (previous === advertisement && (peer.confirmedEpoch == advertisement.epoch || now() < peer.nextSend)) continue
                peer.nextSend = now() + 5_000
                publication = peer.binding to advertisement
            } catch (error: Exception) {
                peer.failureUntil = now() + 5_000
                onFailure(error)
                continue
            } finally { peer.lock.unlock() }
            for (broker in publication.second.receiveBrokers) {
                runCatching { control(publication.first, publication.second.toWire(), broker) }.onFailure(onFailure)
            }
            if (changed) onChanged()
        }
    }

    private fun phoneAddress(binding: Binding) =
        if (binding.enabled && binding.phone) transport.tail?.listeningAddress else null

    private fun control(binding: Binding, payload: JSONObject, broker: String) {
        if (broker !in transport.readyPathGenerations(binding.receiveTopics)) return
        phoneAddress(binding)?.let { payload.put("tailscale_ipv4", it) }
        val raw = payload.put("link_chunks_v1", true).toString()
        val hash = MqttRouteAdvertisement.sha256(raw)
        val descriptor = MqttPoolTransport.Publication(binding.scope, hash, hash, MqttMultipathPolicy.Traffic.CONTROL,
            binding.receiveTopics, bootstrap = true, preferredBroker = broker)
        transport.publish(binding.sendTopic, org.eclipse.paho.client.mqttv3.MqttMessage(seal(raw, binding.secret).toByteArray())
            .apply { qos = 1; isRetained = false }, publication = descriptor)
    }

    fun handleVerified(scope: String, payload: JSONObject, ingress: MqttBrokerPool.Ingress, identity: List<String>): Boolean {
        val type = payload.optString("type")
        if (type !in setOf("link_resume", "link_resume_ack")) return false
        val peer = synchronized(lock) { peers[scope] } ?: error("Unconfigured resume peer")
        val path = transport.snapshot()[ingress.brokerId]
        if (path?.connected != true || path.generation != ingress.generation) return true
        var response: JSONObject? = null
        var notify = false
        var expedite = false
        val binding: Binding
        peer.lock.withLock {
            binding = peer.binding
            require(peer.active && binding.identity == identity) { "Resume pair authentication changed" }
            if (transport.readyPathGenerations(binding.receiveTopics)[ingress.brokerId] != ingress.generation) return true
            val at = wall()
            val advertisement = MqttRouteAdvertisement.parseVerified(
                if (type == "link_resume") payload else payload.getJSONObject("advertisement"), binding.receiver, binding.sender, at)
            if (type == "link_resume_ack") {
                val ours = peer.local ?: error("Unrequested resume acknowledgement")
                val epoch = payload.opt("acknowledged_route_epoch")
                val resumeId = payload.opt("acknowledged_resume_id")
                val digest = payload.opt("acknowledged_digest")
                require((epoch is Int || epoch is Long) && resumeId is String && resumeId.matches(Regex("[a-f0-9]{32}")) &&
                    digest is String && digest.matches(Regex("[a-f0-9]{64}"))) { "Malformed resume acknowledgement" }
                val acknowledgedEpoch = (epoch as Number).toLong()
                // Another path may have rotated the epoch while this ACK was in
                // flight. Ignore it without persisting or confirming any route.
                if (acknowledgedEpoch > 0 && acknowledgedEpoch < ours.epoch) return true
                require(ours.expiresAtMs > at && resumeId == ours.resumeId && acknowledgedEpoch == ours.epoch &&
                    digest == ours.digest()) { "Unsolicited or mismatched resume acknowledgement" }
            }
            if (!store.record(scope, advertisement, at)) return true
            peer.lastVerifiedAt = now()
            if (advertisement.epoch > peer.remoteEpoch) {
                if (!transport.policy.acceptVerifiedResume(scope, MqttMultipathPolicy.PeerRoute(advertisement.epoch,
                        advertisement.receiveBrokers, advertisement.packetBytes, true,
                        now() + minOf(MqttBrokerCatalog.RESUME_TTL_MS, advertisement.expiresAtMs - at)), now())) return true
                peer.remoteEpoch = advertisement.epoch
                if (peer.local == null || peer.confirmedEpoch != peer.local?.epoch) {
                    peer.nextSend = 0
                    expedite = true
                }
            }
            peer.linkChunks = payload.optBoolean("link_chunks_v1")
            transport.learnAddress(scope, payload.optString("tailscale_ipv4"))
            if (type == "link_resume_ack") {
                // A lease renewal or one flapping broker is not a new application
                // connection while a previously verified path still survives.
                notify = peer.confirmedEpoch != peer.local!!.epoch &&
                    (peer.readyLeaseUntil <= at || peer.generations.none { (broker, generation) ->
                        peer.readyGenerations[broker] == generation
                    })
                peer.confirmedEpoch = peer.local!!.epoch
                peer.readyGenerations = peer.generations.toMap()
                peer.readyLeaseUntil = minOf(peer.local!!.expiresAtMs, advertisement.expiresAtMs)
            } else {
                val ours = local(peer, at)
                val key = "${advertisement.epoch}:${advertisement.resumeId}"
                val previous = peer.responses[ingress.brokerId]
                if (ours != null && (previous == null || previous.first != key || now() - previous.second >= 1000)) {
                    peer.responses[ingress.brokerId] = key to now()
                    response = JSONObject().put("type", "link_resume_ack").put("advertisement", ours.toWire())
                        .put("acknowledged_resume_id", advertisement.resumeId).put("acknowledged_route_epoch", advertisement.epoch)
                        .put("acknowledged_digest", advertisement.digest())
                }
            }
        }
        response?.let { control(binding, it, ingress.brokerId) }
        if (expedite) request(scope)
        if (notify) onReady(scope)
        else if (type == "link_resume_ack") onChanged()
        return true
    }

    // Renewals must not revoke a still-live, authenticated physical generation.
    // New generations are admitted only after their own resume acknowledgement.
    private fun authorizedPaths(peer: Peer): Map<String, Long> {
        if (!peer.active || !peer.binding.enabled) return emptyMap()
        val direct = transport.policy.directGeneration(peer.binding.scope)?.let { mapOf("tail" to it) }.orEmpty()
        if (peer.readyLeaseUntil <= wall()) return direct
        val current = transport.readyPathGenerations(peer.binding.receiveTopics)
        return direct + peer.readyGenerations.filter { (broker, generation) -> current[broker] == generation }
    }

    fun supportsLinkChunks(scope: String): Boolean {
        val peer = synchronized(lock) { peers[scope] } ?: return false
        return peer.lock.withLock { peer.active && peer.binding.enabled &&
            (peer.linkChunks || transport.policy.directGeneration(scope) != null) }
    }

    fun ready(scope: String): Boolean {
        val peer = synchronized(lock) { peers[scope] } ?: return false
        return peer.lock.withLock {
            val binding = peer.binding
            val authorized = authorizedPaths(peer)
            if (authorized.isEmpty()) return false
            transport.policy.plan(scope, "route-readiness", MqttMultipathPolicy.Traffic.MESSAGE, 1, binding.receiveTopics, now(),
                includeCongested = true)
                .any { authorized[it.brokerId] == it.generation }.also { if (it) peer.blockedSince = Long.MIN_VALUE }
        }
    }

    fun classify(topic: String, payload: ByteArray): MqttPoolTransport.Publication? {
        val peer = synchronized(lock) { outgoing[topic] } ?: return null
        if (!ready(peer.binding.scope)) { request(peer.binding.scope); return null }
        return peer.lock.withLock {
            if (!peer.active || !peer.binding.enabled || topic !in peer.binding.sendTopics ||
                authorizedPaths(peer).isEmpty()) return null
            val digest = MqttRouteAdvertisement.sha256(payload.toString(Charsets.UTF_8))
            MqttPoolTransport.Publication(peer.binding.scope, digest, digest, MqttMultipathPolicy.Traffic.MESSAGE,
                peer.binding.receiveTopics, authorizedPaths = authorizedPaths(peer))
        }
    }

    fun readyForTopic(topic: String): Boolean = synchronized(lock) { outgoing[topic]?.binding?.scope }?.let(::ready) == true

    // Probe the standby paths without revoking a still-valid generation.
    fun refreshControlLease(topic: String) {
        val peer = synchronized(lock) { outgoing[topic] } ?: return
        peer.lock.withLock {
            if (!peer.active || !peer.binding.enabled) return
            peer.confirmedEpoch = 0
            peer.nextSend = 0
        }
        request(peer.binding.scope)
    }

    fun transientPublication(topic: String, payload: ByteArray, secret: String): MqttPoolTransport.Publication? {
        val peer = synchronized(lock) { outgoing[topic] } ?: return null
        if (!ready(peer.binding.scope)) { request(peer.binding.scope); return null }
        return peer.lock.withLock {
            val binding = peer.binding
            if (!peer.active || !binding.enabled || binding.secret != secret || topic !in binding.sendTopics) return null
            val digest = MqttRouteAdvertisement.sha256(payload.toString(Charsets.UTF_8))
            val traffic = if (mqttPublishPacketBytes(topic, payload.size) <= MqttBrokerCatalog.SMALL_PACKET_BYTES)
                MqttMultipathPolicy.Traffic.CONTROL else MqttMultipathPolicy.Traffic.MESSAGE
            MqttPoolTransport.Publication(binding.scope, digest, digest, traffic, binding.receiveTopics,
                authorizedPaths = authorizedPaths(peer), onPath = { broker, generation ->
                    peer.lock.withLock {
                        require(peer.binding == binding && authorizedPaths(peer)[broker] == generation) {
                            "Transient publication route changed"
                        }
                    }
                })
        }
    }

    fun recoverBlockedSend(topic: String): Boolean {
        val peer = synchronized(lock) { outgoing[topic] } ?: return false
        if (ready(peer.binding.scope)) return false
        val recovered = peer.lock.withLock {
            if (!peer.active || !peer.binding.enabled) return@withLock false
            val at = now()
            if (transport.readyPathGenerations(peer.binding.receiveTopics).isEmpty()) {
                peer.blockedSince = Long.MIN_VALUE
                return@withLock false
            }
            if (peer.lastVerifiedAt == Long.MIN_VALUE ||
                at - peer.lastVerifiedAt > MqttBrokerCatalog.RESUME_TTL_MS) {
                peer.blockedSince = Long.MIN_VALUE
                return@withLock false
            }
            if (peer.blockedSince == Long.MIN_VALUE) {
                peer.blockedSince = at
                return@withLock false
            }
            if (at - peer.blockedSince < 30_000 ||
                (peer.lastRecoveryAt != Long.MIN_VALUE && at - peer.lastRecoveryAt < 120_000)) return@withLock false
            peer.local = null
            peer.generations = emptyMap()
            peer.confirmedEpoch = 0
            peer.remoteEpoch = 0
            peer.readyLeaseUntil = 0
            peer.readyGenerations = emptyMap()
            peer.nextSend = 0
            peer.responses.clear()
            peer.lastRecoveryAt = at
            peer.blockedSince = at
            true
        }
        request(peer.binding.scope)
        return recovered
    }
    fun blockedReasonForTopic(topic: String): String {
        val peer = synchronized(lock) { outgoing[topic] } ?: return "missing_binding"
        return peer.lock.withLock {
            val binding = peer.binding
            val local = peer.local
            val current = transport.readyPathGenerations(binding.receiveTopics)
            when {
                !peer.active || !binding.enabled -> "inactive_binding"
                current.isEmpty() -> "no_local_subscription"
                local == null -> "no_local_advertisement"
                local.expiresAtMs <= wall() -> "expired_local_advertisement"
                peer.confirmedEpoch != local.epoch -> "unconfirmed_local_epoch"
                current.any { peer.generations[it.key] != it.value } -> "changed_broker_generation"
                else -> "no_verified_common_route"
            }
        }
    }
    fun anyReady(): Boolean = synchronized(lock) { peers.keys.toList() }.any(::ready)

    fun prepareDelivery(topic: String, wire: JSONObject, messageId: String,
                        traffic: MqttMultipathPolicy.Traffic): MqttDeliveryDispatch.Delivery? {
        val peer = synchronized(lock) { outgoing[topic] } ?: return null
        if (!ready(peer.binding.scope)) { request(peer.binding.scope); return null }
        val binding = peer.lock.withLock {
            if (!peer.active || !peer.binding.enabled) return null
            peer.binding
        }
        val immutable = JSONObject(wire.toString())
        val message = MqttDeliveryEnvelope.Message(messageId, MqttDeliveryEnvelope.contentHash(immutable),
            binding.sender, binding.receiver, traffic.name.lowercase(Locale.ROOT))
        val encode: (MqttDeliveryEnvelope.Frame) -> ByteArray = { frame ->
            seal(frame.attach(immutable).toString(), binding.secret).toByteArray(Charsets.UTF_8)
        }
        val authorized: (String, Long) -> Boolean = { broker, generation ->
            peer.lock.withLock {
                peer.binding == binding && authorizedPaths(peer)[broker] == generation
            }
        }
        val longest = MqttBrokerCatalog.brokers.keys.maxBy { it.length }
        val preview = MqttDeliveryEnvelope.Frame(message,
            MqttDeliveryEnvelope.Attempt("0".repeat(32), longest, MqttDeliveryEnvelope.MAX_SAFE_INTEGER))
            .attach(immutable).toString().toByteArray()
        val size = mqttPublishPacketBytes(topic, GalaxySSILinkProtocol.wirePacketSize(preview.size))
        require(size <= Int.MAX_VALUE)
        return MqttDeliveryDispatch.Delivery(binding.scope, message, binding.receiveTopics, encode, authorized, size.toInt())
    }

    fun acceptDeliveryReceipt(scope: String, payload: JSONObject, ingress: MqttBrokerPool.Ingress, identity: List<String>,
                              commit: (MqttDeliveryEnvelope.Frame) -> Unit): Pair<Boolean, Boolean> {
        if (payload.optString("type") != MqttDeliveryEnvelope.RECEIPT_TYPE) return false to false
        val peer = synchronized(lock) { peers[scope] } ?: error("Unconfigured receipt peer")
        return peer.lock.withLock {
            val binding = peer.binding
            require(peer.active && binding.enabled && binding.identity == identity) { "Receipt pair authentication changed" }
            if (!transport.currentIngress(binding, ingress)) return true to false
            val frame = MqttDeliveryEnvelope.parseVerifiedReceipt(payload, binding.sender, binding.receiver)
            true to transport.delivery.acceptVerifiedReceipt(scope, frame) { commit(frame) }
        }
    }

    fun publishStoredReceipt(scope: String, frame: MqttDeliveryEnvelope.Frame, messageId: String, wireHash: String,
                             identity: List<String>) {
        val peer = synchronized(lock) { peers[scope] } ?: return
        peer.lock.withLock {
            val binding = peer.binding
            if (!peer.active || !binding.enabled || binding.identity != identity ||
                frame.message.sender != binding.receiver || frame.message.receiver != binding.sender) return
            frame.receiptAfterStore(messageId, wireHash)
        }
        val authenticatedIdentity = identity.toList()
        val publication = MqttReceiptPublication(now) { attempted ->
            sendStoredReceipt(scope, frame, messageId, wireHash, authenticatedIdentity, attempted)
        }
        receiptRetry.offer(scope, messageId, frame.attempt.attemptId,
            publication::send, now())
    }

    private fun sendStoredReceipt(scope: String, frame: MqttDeliveryEnvelope.Frame, messageId: String, wireHash: String,
                                   identity: List<String>, attempted: Set<String>): MqttReceiptPublication.Attempt? {
        val peer = synchronized(lock) { peers[scope] } ?: return null
        if (!ready(scope)) return null
        var selected = ""
        val binding: Binding
        val payload: ByteArray
        val publication: MqttPoolTransport.Publication
        peer.lock.withLock {
            binding = peer.binding
            if (!peer.active || !binding.enabled || binding.identity != identity || authorizedPaths(peer).isEmpty() ||
                frame.message.sender != binding.receiver || frame.message.receiver != binding.sender) return null
            val paths = authorizedPaths(peer).filterKeys { it !in attempted }
            if (paths.isEmpty()) return null
            val receipt = frame.receiptAfterStore(messageId, wireHash)
            payload = seal(receipt.toString(), binding.secret).toByteArray(Charsets.UTF_8)
            val digest = MqttRouteAdvertisement.sha256(payload.toString(Charsets.UTF_8))
            publication = MqttPoolTransport.Publication(scope, digest, digest, MqttMultipathPolicy.Traffic.RECEIPT,
                binding.receiveTopics, preferredBroker = frame.attempt.brokerId, authorizedPaths = paths,
                onPath = { broker, generation ->
                    peer.lock.withLock {
                        check(peer.binding == binding && authorizedPaths(peer)[broker] == generation) {
                            "Stored receipt route changed before publication"
                        }
                    }
                    selected = broker
                })
        }
        val token = transport.publish(binding.sendTopic, org.eclipse.paho.client.mqttv3.MqttMessage(payload).apply { qos = 1 }, publication = publication)
        return MqttReceiptPublication.Attempt(selected, { token.isComplete || token.exception != null },
            { token.isComplete && token.exception == null })
    }

    fun preferFragmentRouting(binding: Binding): Boolean {
        val peer = synchronized(lock) { peers[binding.scope] } ?: return true
        return peer.lock.withLock {
            peer.binding != binding || transport.policy.preferFragmentRouting(binding.scope, authorizedPaths(peer), now())
        }
    }

    fun chunkBinding(topic: String): Binding? {
        val peer = synchronized(lock) { outgoing[topic] } ?: return null
        if (!ready(peer.binding.scope)) return null
        return peer.lock.withLock { if (peer.active && peer.binding.enabled) peer.binding else null }
    }

    fun chunkPublication(topic: String, payload: JSONObject, identity: List<String>, attempted: Set<String>,
                         onPath: (String, Long) -> Unit): MqttPoolTransport.Publication? {
        val binding = chunkBinding(topic) ?: return null
        if (binding.identity != identity) return null
        val peer = synchronized(lock) { peers[binding.scope] } ?: return null
        return peer.lock.withLock {
            if (!peer.active || peer.binding.identity != identity) return null
            var observation: MqttChunkThroughput.Chunk? = null
            val (id, digest, traffic) = if (payload.optString("type") == MqttChunkReceipts.PROBE) {
                val query = MqttChunkReceipts.parse(payload)
                Triple("${query.transfer}:probe", query.manifest, MqttMultipathPolicy.Traffic.RECEIPT)
            } else {
                val chunk = MqttChunkManifest.parse(payload)
                MqttChunkReceipts.fromChunk(payload)?.let { observation = MqttChunkThroughput.Chunk(chunk.transfer, it.request, chunk.index, attempted.isEmpty()) }
                Triple("${chunk.transfer}:${chunk.index}", chunk.digest, MqttMultipathPolicy.Traffic.CHUNK)
            }
            // Queued fragments can outlive a direct connection or a broker generation.
            val current = { peer.lock.withLock {
                if (peer.binding == binding && topic in binding.sendTopics) authorizedPaths(peer) else emptyMap()
            } }
            MqttPoolTransport.Publication(binding.scope, id, digest, traffic, binding.receiveTopics,
                authorizedPaths = authorizedPaths(peer), attemptedBrokers = attempted, chunk = observation,
                currentPaths = current, onPath = { broker, generation ->
                    check(current()[broker] == generation) { "Chunk route changed before dispatch" }
                    onPath(broker, generation)
                })
        }
    }

    fun chunkIngress(scope: String, ingress: MqttBrokerPool.Ingress, identity: List<String>): Boolean {
        val peer = synchronized(lock) { peers[scope] } ?: return false
        return peer.lock.withLock { peer.active && peer.binding.enabled && peer.binding.identity == identity &&
            transport.currentIngress(peer.binding, ingress) }
    }

    fun committedChunkState(scope: String, payload: JSONObject) {
        val state = MqttChunkReceipts.parseState(payload)
        val indices = (0 until state.query.count).filter { state.bitmap[it / 8].toInt() and (1 shl (it % 8)) != 0 }
        transport.policy.confirmChunkState(scope, state.query.transfer, state.query.request, indices, now())
    }

    fun publishChunkState(scope: String, payload: JSONObject, identity: List<String>, broker: String, urgent: Boolean = false) {
        val state = MqttChunkReceipts.parseState(payload)
        val complete = (0 until state.query.count).all { state.bitmap[it / 8].toInt() and (1 shl (it % 8)) != 0 }
        val frozen = payload.toString()
        val publication = MqttReceiptPublication(now) { attempted -> sendChunkState(scope, frozen, identity, broker, attempted) }
        val peer = synchronized(lock) { peers[scope] } ?: return
        val send = peer.lock.withLock {
            if (!peer.active || !peer.binding.enabled || peer.binding.identity != identity) return
            chunkFeedback.offer(scope, state.query.transfer, state.query.request, state.revision,
                publication::send, now(), urgent || complete)
        }
        send?.invoke()
    }

    private fun sendChunkState(scope: String, frozen: String, identity: List<String>, broker: String,
                               attempted: Set<String>): MqttReceiptPublication.Attempt? {
        val peer = synchronized(lock) { peers[scope] } ?: return null
        if (!ready(scope)) return null
        var selected = ""
        val binding: Binding
        val encoded: ByteArray
        val descriptor: MqttPoolTransport.Publication
        peer.lock.withLock {
            binding = peer.binding
            if (!peer.active || !binding.enabled || binding.identity != identity) return null
            val paths = authorizedPaths(peer).filterKeys { it !in attempted }
            if (paths.isEmpty()) return null
            encoded = seal(frozen, binding.secret).toByteArray(Charsets.UTF_8)
            val digest = MqttRouteAdvertisement.sha256(encoded.toString(Charsets.UTF_8))
            descriptor = MqttPoolTransport.Publication(scope, digest, digest, MqttMultipathPolicy.Traffic.RECEIPT,
                binding.receiveTopics, preferredBroker = broker, authorizedPaths = paths,
                onPath = { path, generation -> peer.lock.withLock {
                    check(peer.binding == binding && authorizedPaths(peer)[path] == generation)
                    selected = path
                } })
        }
        val token = transport.publish(binding.sendTopic, org.eclipse.paho.client.mqttv3.MqttMessage(encoded).apply { qos = 1 }, publication = descriptor)
        return MqttReceiptPublication.Attempt(selected, { token.isComplete || token.exception != null },
            { token.isComplete && token.exception == null })
    }
}

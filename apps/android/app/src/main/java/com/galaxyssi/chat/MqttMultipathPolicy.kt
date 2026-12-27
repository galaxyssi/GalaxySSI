package com.galaxyssi.chat

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import kotlin.math.ceil

/** Transport scheduling only. Link authenticates and durably stores peer receipts. */
internal class MqttMultipathPolicy(
    private val tieSeed: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes)
) {
    enum class Traffic {
        CONTROL, MESSAGE, FINAL, PROGRESS, CHUNK, RECEIPT;

        // Chunks leave one small message slot in addition to the existing control reserve.
        val reservedSlots: Int get() = when (this) {
            CONTROL, RECEIPT, FINAL -> 0
            CHUNK -> MqttBrokerCatalog.CONTROL_RESERVE + 1
            else -> MqttBrokerCatalog.CONTROL_RESERVE
        }
    }
    data class PhysicalKey(val brokerId: String, val generation: Long, val packetId: Int)
    data class PeerRoute(
        val epoch: Long,
        val receiveBrokers: Set<String>,
        val packetBytes: Int,
        val chunkAcks: Boolean,
        val expiresAt: Long
    )
    data class Dispatch(val brokerId: String, val generation: Long, val delayMs: Long)
    data class Attempt(
        val peer: String,
        val messageId: String,
        val contentHash: String,
        val brokerId: String,
        val generation: Long,
        val wireBytes: Int,
        val traffic: Traffic,
        val startedAt: Long,
        var brokerAcked: Boolean = false,
        var slotHeld: Boolean = true,
        var peerAccepted: Boolean = false
    )
    data class PathSnapshot(val connected: Boolean, val generation: Long, val subscriptionCount: Int)
    data class DeliveryStats(val samples: Int, val p50Ms: Long?, val p95Ms: Long?, val latestMs: Long?)
    data class Diagnostics(val paths: Map<String, PathSnapshot>, val inflightPackets: Int,
                           val inflightBytes: Long, val pendingAttempts: Int,
                           val verifiedDelivery: Map<String, DeliveryStats>,
                           val recentBytesPerSecond: Map<String, Long?> = emptyMap())
    private data class DeliverySample(val peer: String, val at: Long, val elapsed: Long)
    private data class Path(var generation: Long = 0, var connected: Boolean = false,
                            var packetBytes: Int = MqttBrokerCatalog.PACKET_BYTES,
                            val topics: MutableSet<String> = mutableSetOf())
    private val paths = MqttBrokerCatalog.brokers.keys.associateWith { Path() }
    // Direct sessions are per authenticated pair, never advertised as a shared broker.
    var directGeneration: (String) -> Long? = { null }
    var directFilesStalled: (String) -> Boolean = { false }
    var directUploadRate: (String) -> Double? = { null }
    private val routes = mutableMapOf<String, PeerRoute>()
    private val attempts = mutableMapOf<String, Attempt>()
    private val rtt = mutableMapOf<Pair<String, String>, ArrayDeque<Pair<Long, Long>>>()
    private val deliverySamples = (MqttBrokerCatalog.brokers.keys + "tail").associateWith { ArrayDeque<DeliverySample>() }
    private var network = ""
    private val chunks = MqttChunkThroughput()

    @Synchronized fun setNetwork(value: String) {
        if (value != network) {
            network = value
            rtt.clear()
            deliverySamples.values.forEach { it.clear() }
            chunks.reset()
        }
    }

    @Synchronized fun connected(broker: String, generation: Long,
                                packetBytes: Int = MqttBrokerCatalog.PACKET_BYTES): Boolean {
        require(packetBytes > 0)
        val path = paths.getValue(broker)
        if (generation <= path.generation) return false
        releasePath(broker, path.generation)
        path.generation = generation
        path.connected = true
        path.packetBytes = packetBytes.coerceAtMost(MqttBrokerCatalog.PACKET_BYTES)
        path.topics.clear()
        return true
    }

    @Synchronized fun disconnected(broker: String, generation: Long): Boolean {
        val path = paths.getValue(broker)
        if (path.generation != generation) return false
        path.connected = false
        path.topics.clear()
        releasePath(broker, generation)
        return true
    }

    private fun releasePath(broker: String, generation: Long) {
        chunks.retire(broker, generation)
        attempts.values.filter { it.brokerId == broker && it.generation == generation }
            .forEach { it.slotHeld = false }
        attempts.entries.removeAll { it.value.peerAccepted && !it.value.slotHeld }
    }

    @Synchronized fun subscribed(broker: String, generation: Long, topics: Set<String>): Boolean {
        val path = paths.getValue(broker)
        if (!path.connected || path.generation != generation) return false
        path.topics.addAll(topics)
        return true
    }

    @Synchronized fun unsubscribe(topics: Set<String>) {
        paths.values.forEach { it.topics.removeAll(topics) }
    }

    /** Call after authenticated Link processing and the durable route-epoch check. */
    @Synchronized fun acceptVerifiedResume(peer: String, route: PeerRoute, now: Long): Boolean {
        if (peer.isBlank() || route.epoch !in 1..9_007_199_254_740_991L ||
            !paths.keys.containsAll(route.receiveBrokers) ||
            route.packetBytes !in 1..MqttBrokerCatalog.PACKET_BYTES ||
            route.expiresAt <= now || route.expiresAt - now > MqttBrokerCatalog.RESUME_TTL_MS
        ) return false
        val previous = routes[peer]
        if (previous != null && route.epoch <= previous.epoch) return route == previous
        if (previous == null && routes.size >= MqttBrokerCatalog.MAX_PEER_ROUTES) return false
        routes[peer] = route.copy(receiveBrokers = route.receiveBrokers.toSet())
        return true
    }

    @Synchronized fun forgetPeer(peer: String) {
        chunks.forget(peer)
        routes.remove(peer)
        rtt.keys.removeAll { it.first == peer }
        deliverySamples.values.forEach { values -> values.removeAll { it.peer == peer } }
        attempts.entries.removeAll { it.value.peer == peer }
    }

    @Synchronized fun readyBrokers(receiveTopics: Set<String>): Set<String> = paths.filterValues {
        it.connected && receiveTopics.isNotEmpty() && it.topics.containsAll(receiveTopics)
    }.keys.toSet()

    private fun samples(peer: String, broker: String, now: Long): List<Long> {
        val values = rtt[peer to broker] ?: return emptyList()
        while (values.isNotEmpty() && now - values.first.first > MqttBrokerCatalog.METRIC_TTL_MS) {
            values.removeFirst()
        }
        return values.map { it.second }
    }

    private fun pathBacklog(broker: String): Long = maxOf(chunks.pendingBytes(broker),
        attempts.values.filter { it.brokerId == broker && it.slotHeld }.sumOf { it.wireBytes.toLong() })

    private fun score(peer: String, broker: String, now: Long, traffic: Traffic, wireBytes: Int): Double {
        val values = samples(peer, broker, now)
        val latency = if (values.isEmpty()) MqttBrokerCatalog.UNMEASURED_PATH_RTT_MS.toDouble() else values.average()
        // PUBACK frees a local slot, not the broker-to-peer byte stream.
        val queued = pathBacklog(broker) + if (traffic == Traffic.CHUNK) wireBytes else 0
        return latency + queued * 1000.0 / chunks.rate(peer, broker)
    }

    private fun tie(peer: String, messageId: String, broker: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(tieSeed + "$peer\u0000$messageId\u0000$broker".toByteArray())
        val digits = "0123456789abcdef"
        return buildString(64) {
            digest.forEach { byte ->
                append(digits[(byte.toInt() ushr 4) and 15])
                append(digits[byte.toInt() and 15])
            }
        }
    }

    private fun pathHeadroom(broker: String, traffic: Traffic): Boolean {
        val priority = traffic.reservedSlots == 0
        // A slow path must leave a physical slot for every other ready path.
        val others = paths.count { (id, path) -> id != broker && path.connected && path.topics.isNotEmpty() }
        val reserve = if (priority && others > 0) MqttBrokerCatalog.CONTROL_RESERVE else traffic.reservedSlots
        val limit = MqttBrokerCatalog.INFLIGHT_PACKETS - reserve
        // Even a small global budget must let control traffic use its reserved fair share.
        val fairShare = if (priority) (MqttBrokerCatalog.INFLIGHT_PACKETS + others) / (others + 1) else 1
        return attempts.values.count { it.slotHeld && it.brokerId == broker } < (limit - others).coerceAtLeast(fairShare)
    }

    private fun chunkAllowed(peer: String, broker: String, bytes: Int, now: Long): Boolean {
        val busy = attempts.values.any { it.slotHeld && it.brokerId == broker && it.traffic == Traffic.CHUNK }
        return chunks.canSend(peer, broker, bytes, if (busy) null else now)
    }

    // Only recent, confirmed samples count. A 25% lead avoids switching on jitter.
    private fun fasterBackups(peer: String, now: Long): Set<String> {
        val direct = directUploadRate(peer) ?: chunks.measured(peer, "tail", now) ?: return emptySet()
        return paths.keys.filterTo(mutableSetOf()) { (chunks.measured(peer, it, now) ?: 0.0) > direct * 1.25 }
    }

    @Synchronized fun preferFragmentRouting(peer: String, authorized: Map<String, Long>, now: Long): Boolean =
        directFilesStalled(peer) || fasterBackups(peer, now).any { it in authorized }

    @Synchronized fun plan(
        peer: String, messageId: String, traffic: Traffic, wireBytes: Int, receiveTopics: Set<String>,
        now: Long, ingress: String? = null, attempted: Set<String> = emptySet(),
        authorizedPaths: Map<String, Long>? = null, includeCongested: Boolean = false,
        interactiveFinal: Boolean = false, mqttOnly: Boolean = false
    ): List<Dispatch> {
        chunks.expire(now)
        if (messageId.isBlank() || wireBytes !in 1..MqttBrokerCatalog.PACKET_BYTES) return emptyList()
        if (!mqttOnly) directGeneration(peer)?.let { generation ->
            // Ask the normal policy for one authorized backup, never race a live write.
            if (traffic == Traffic.CHUNK) {
                val stalled = directFilesStalled(peer)
                val faster = if (stalled) emptySet() else fasterBackups(peer, now)
                if (stalled || faster.isNotEmpty()) {
                    val allowed = if (stalled) authorizedPaths else
                        (authorizedPaths ?: paths.mapValues { it.value.generation }).filterKeys { it in faster }
                    val backup = plan(peer, messageId, traffic, wireBytes, receiveTopics, now, ingress, attempted,
                        allowed, includeCongested, interactiveFinal, mqttOnly = true)
                    if (backup.isNotEmpty()) return backup
                }
            }
            if (authorizedPaths != null && authorizedPaths["tail"] != generation) return emptyList()
            if (!includeCongested && (!pathHeadroom("tail", traffic) ||
                    traffic == Traffic.CHUNK && !chunks.canSend(peer, "tail", wireBytes))) return emptyList()
            return listOf(Dispatch("tail", generation, 0))
        }
        val route = routes[peer] ?: return emptyList()
        if (route.expiresAt <= now || wireBytes > route.packetBytes ||
            (traffic == Traffic.CHUNK && !route.chunkAcks)) return emptyList()
        val eligible = (readyBrokers(receiveTopics) intersect route.receiveBrokers)
            .filter { wireBytes <= paths.getValue(it).packetBytes &&
                (authorizedPaths == null || authorizedPaths[it] == paths.getValue(it).generation) }
        val common = eligible.filter { includeCongested || (pathHeadroom(it, traffic) &&
            (traffic != Traffic.CHUNK || chunkAllowed(peer, it, wireBytes, now))) }
        val unused = common.filterNot(attempted::contains)
        val candidates = (unused.ifEmpty { common }).sortedWith(
            compareBy<String> { score(peer, it, now, traffic, wireBytes) }.thenBy { tie(peer, messageId, it) }
        ).toMutableList()
        if (candidates.isEmpty()) return emptyList()
        if (traffic == Traffic.RECEIPT && ingress in candidates &&
            pathBacklog(requireNotNull(ingress)) <= pathBacklog(candidates.first())) {
            candidates.remove(ingress)
            candidates.add(0, requireNotNull(ingress))
        }
        val small = wireBytes <= MqttBrokerCatalog.SMALL_PACKET_BYTES
        if (traffic == Traffic.CONTROL && small) {
            return candidates.map { Dispatch(it, paths.getValue(it).generation, 0) }
        }
        if (traffic == Traffic.RECEIPT) {
            // Ordered fallbacks; publish returns after the first admitted path.
            return candidates.map { Dispatch(it, paths.getValue(it).generation, 0) }
        }
        val first = candidates.first()
        val result = mutableListOf(Dispatch(first, paths.getValue(first).generation, 0))
        // An encrypted text request can exceed the small-packet bucket even without attachments.
        if (interactiveFinal && traffic == Traffic.FINAL && wireBytes <= 256 * 1024) {
            candidates.drop(1).forEachIndexed { index, broker ->
                result.add(Dispatch(broker, paths.getValue(broker).generation, 250L * (index + 1)))
            }
            return result
        }
        if (small && traffic in setOf(Traffic.MESSAGE, Traffic.FINAL) && candidates.size > 1) {
            val primarySamples = samples(peer, first, now)
            val values = (if (primarySamples.size >= MqttBrokerCatalog.HEDGE_MIN_SAMPLES) primarySamples
                else candidates.flatMap { samples(peer, it, now) }).sorted()
            val delay = (if (values.size < MqttBrokerCatalog.HEDGE_MIN_SAMPLES) MqttBrokerCatalog.UNMEASURED_HEDGE_MS
                else (values[ceil(values.size * 0.9).toInt() - 1] * 1.5).toLong())
                .coerceIn(MqttBrokerCatalog.HEDGE_MIN_MS, MqttBrokerCatalog.HEDGE_MAX_MS)
            candidates.drop(1).forEachIndexed { index, broker ->
                result.add(Dispatch(broker, paths.getValue(broker).generation, delay * (index + 1)))
            }
        }
        return result
    }

    @Synchronized fun reserve(attemptId: String, attempt: Attempt): Boolean {
        if (attemptId.isBlank() || attempt.peer.isBlank() || attempt.messageId.isBlank() ||
            !attempt.contentHash.matches(Regex("[0-9a-f]{64}")) ||
            attempt.wireBytes !in 1..MqttBrokerCatalog.PACKET_BYTES) return false
        val path = if (attempt.brokerId == "tail") Path(directGeneration(attempt.peer) ?: return false, true)
            else paths[attempt.brokerId] ?: return false
        if (attempt.traffic == Traffic.CHUNK &&
            !chunkAllowed(attempt.peer, attempt.brokerId, attempt.wireBytes, attempt.startedAt)) return false
        val reserve = attempt.traffic.reservedSlots
        val trackingLimit = MqttBrokerCatalog.MAX_ATTEMPTS - reserve
        if (!path.connected || path.generation != attempt.generation || attempt.wireBytes > path.packetBytes ||
            attemptId in attempts || attempts.size >= trackingLimit) return false
        if (attempts.values.any { it.peer == attempt.peer && it.messageId == attempt.messageId &&
                it.contentHash != attempt.contentHash }) return false
        val active = attempts.values.filter { it.slotHeld }
        val packetLimit = MqttBrokerCatalog.INFLIGHT_PACKETS - reserve
        val byteLimit = MqttBrokerCatalog.INFLIGHT_BYTES - reserve * MqttBrokerCatalog.SMALL_PACKET_BYTES
        val peerByteLimit = MqttBrokerCatalog.PEER_INFLIGHT_BYTES - reserve * MqttBrokerCatalog.SMALL_PACKET_BYTES
        if (active.size >= packetLimit || !pathHeadroom(attempt.brokerId, attempt.traffic) ||
            active.sumOf { it.wireBytes.toLong() } + attempt.wireBytes > byteLimit ||
            active.filter { it.peer == attempt.peer }.sumOf { it.wireBytes.toLong() } + attempt.wireBytes >
            peerByteLimit) return false
        attempts[attemptId] = attempt.copy(brokerAcked = false, slotHeld = true, peerAccepted = false)
        return true
    }

    @Synchronized fun brokerAck(attemptId: String, broker: String, generation: Long): Boolean {
        val attempt = attempts[attemptId] ?: return false
        if (attempt.brokerId != broker || attempt.generation != generation) return false
        attempt.brokerAcked = true
        attempt.slotHeld = false
        if (attempt.peerAccepted) attempts.remove(attemptId)
        return true
    }

    @Synchronized fun acceptVerifiedReceipt(
        peer: String, messageId: String, contentHash: String, acceptedAttemptId: String, now: Long
    ): Set<String> {
        val accepted = attempts[acceptedAttemptId] ?: return emptySet()
        if (accepted.peerAccepted || accepted.peer != peer || accepted.messageId != messageId || accepted.contentHash != contentHash) {
            return emptySet()
        }
        val elapsed = now - accepted.startedAt
        if (elapsed >= 0) {
            val values = rtt.getOrPut(peer to accepted.brokerId) { ArrayDeque() }
            if (values.size >= 32) values.removeFirst()
            values.addLast(now to elapsed)
            val recent = deliverySamples.getValue(accepted.brokerId)
            if (recent.size >= 32) recent.removeFirst()
            recent.addLast(DeliverySample(peer, now, elapsed))
        }
        val completed = attempts.filterValues {
            it.peer == peer && it.messageId == messageId && it.contentHash == contentHash
        }.keys.toSet()
        completed.forEach { key ->
            val attempt = attempts.getValue(key)
            attempt.peerAccepted = true
            if (!attempt.slotHeld) attempts.remove(key)
        }
        return completed
    }

    @Synchronized fun acceptVerifiedMessage(peer: String, messageId: String, contentHash: String): Set<String> {
        val completed = attempts.filterValues {
            it.peer == peer && it.messageId == messageId && it.contentHash == contentHash
        }.keys.toSet()
        completed.forEach { key ->
            val attempt = attempts.getValue(key)
            attempt.peerAccepted = true
            if (!attempt.slotHeld) attempts.remove(key)
        }
        return completed
    }

    @Synchronized fun discardAttempt(attemptId: String) { attempts.remove(attemptId) }
    @Synchronized fun trackChunk(peer: String, chunk: MqttChunkThroughput.Chunk, broker: String, generation: Long, bytes: Int, now: Long) {
        if (broker == "tail" && directGeneration(peer) == generation ||
            peer in routes && paths[broker]?.generation == generation) chunks.track(peer, chunk, broker, generation, bytes, now)
    }
    @Synchronized fun discardChunk(peer: String, chunk: MqttChunkThroughput.Chunk) { chunks.discard(peer, chunk) }
    /** Called only after the solicited pair-authenticated bitmap commit succeeds. */
    @Synchronized fun confirmChunkState(peer: String, transfer: String, request: String, indices: Collection<Int>, now: Long) {
        val live = paths.filterValues { it.connected }.mapValues { it.value.generation }.toMutableMap()
        directGeneration(peer)?.let { live["tail"] = it }
        chunks.confirmed(peer, transfer, request, indices, live, now)
    }
    @Synchronized fun pending(peer: String, messageId: String): Boolean =
        attempts.values.any { it.peer == peer && it.messageId == messageId && !it.peerAccepted }

    @Synchronized fun expireAttempts(before: Long): Set<String> {
        val expired = attempts.filterValues { it.startedAt < before }.keys.toSet()
        expired.forEach(attempts::remove)
        return expired
    }

    @Synchronized fun diagnostics(now: Long = System.nanoTime() / 1_000_000): Diagnostics = Diagnostics(
        paths.mapValues { (_, value) -> PathSnapshot(value.connected, value.generation, value.topics.size) },
        attempts.values.count { it.slotHeld },
        attempts.values.filter { it.slotHeld }.sumOf { it.wireBytes.toLong() },
        attempts.size,
        deliverySamples.mapValues { (_, values) ->
            val fresh = values.filter { now - it.at in 0..MqttBrokerCatalog.METRIC_TTL_MS }
            val sorted = fresh.map { it.elapsed }.sorted()
            DeliveryStats(sorted.size, sorted.getOrNull(ceil(sorted.size * .50).toInt() - 1),
                if (sorted.size >= 30) sorted[ceil(sorted.size * .95).toInt() - 1] else null,
                fresh.lastOrNull()?.elapsed)
        },
        paths.keys.associateWith { chunks.latestRate(it, now) }
    )
}

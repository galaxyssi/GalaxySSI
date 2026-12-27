package com.galaxyssi.chat

/** Process-local observations under the policy lock; not a durable message/retry ledger. */
internal class MqttChunkThroughput {
    data class Chunk(val transfer: String, val request: String, val index: Int, val sampleEligible: Boolean)
    private data class Key(val peer: String, val transfer: String, val request: String, val index: Int)
    private data class Flight(val broker: String, val generation: Long, val bytes: Int, val started: Long, var eligible: Boolean)
    private data class Rate(val updated: Long, val bytesPerSecond: Double, val samples: Int, val window: Long,
                            val confirmedAt: Long = updated)
    private val flights = mutableMapOf<Key, Flight>()
    private val rates = mutableMapOf<Pair<String, String>, Rate>()

    fun expire(now: Long) {
        flights.filter { now - it.value.started > MqttBrokerCatalog.ATTEMPT_OBSERVATION_MS }
            .map { it.key.peer to it.value.broker }.toSet().forEach { key ->
                val old = rates[key]
                rates[key] = Rate(now, old?.bytesPerSecond ?: MqttBrokerCatalog.UNMEASURED_CHUNK_BYTES_PER_SECOND.toDouble(),
                    old?.samples ?: 0, ((old?.window ?: INITIAL_WINDOW) / 2).coerceAtLeast(MIN_WINDOW),
                    old?.confirmedAt ?: now)
            }
        flights.entries.removeAll { now - it.value.started !in 0..MqttBrokerCatalog.ATTEMPT_OBSERVATION_MS }
        rates.entries.removeAll { now - it.value.updated !in 0..MqttBrokerCatalog.METRIC_TTL_MS }
    }
    fun track(peer: String, chunk: Chunk, broker: String, generation: Long, bytes: Int, now: Long) {
        expire(now)
        flights.keys.removeAll { it.peer == peer && it.transfer == chunk.transfer && it.request != chunk.request }
        val key = Key(peer, chunk.transfer, chunk.request, chunk.index)
        val previous = flights[key]
        if (previous != null) previous.eligible = false
        else if (flights.size < MqttBrokerCatalog.MAX_ATTEMPTS)
            flights[key] = Flight(broker, generation, bytes, now, chunk.sampleEligible)
    }
    fun discard(peer: String, chunk: Chunk) { flights.remove(Key(peer, chunk.transfer, chunk.request, chunk.index)) }
    fun confirmed(peer: String, transfer: String, request: String, indices: Collection<Int>, generations: Map<String, Long>, now: Long) {
        expire(now)
        val groups = indices.mapNotNull { flights.remove(Key(peer, transfer, request, it)) }
            .filter { it.eligible && generations[it.broker] == it.generation }.groupBy { it.broker }
        groups.forEach { (broker, values) ->
            val elapsed = now - values.minOf { it.started }
            if (elapsed <= 0) return@forEach
            val sample = values.sumOf { it.bytes.toLong() } * 1000.0 / elapsed.coerceAtLeast(20)
            val old = rates[peer to broker]
            rates[peer to broker] = Rate(now, if (old == null || old.samples == 0) sample else old.bytesPerSecond * 0.75 + sample * 0.25,
                ((old?.samples ?: 0) + 1).coerceAtMost(32),
                ((old?.window ?: INITIAL_WINDOW) + values.sumOf { it.bytes.toLong() }).coerceAtMost(MAX_WINDOW))
        }
    }
    fun pendingBytes(broker: String) = flights.values.filter { it.broker == broker }.sumOf { it.bytes.toLong() }
    fun canSend(peer: String, broker: String, bytes: Int, idleAt: Long? = null): Boolean {
        // Only MQTT brokers need the striping window. Direct still uses the
        // transport's per-peer and global in-flight limits.
        if (broker == "tail") return true
        val pending = pendingBytes(broker)
        // ACK-clocked growth avoids stop-and-wait when one privacy bucket exceeds 64 KiB.
        val window = rates[peer to broker]?.window ?: INITIAL_WINDOW
        // Admit one oversized legacy fragment, but do not queue more behind it.
        if (pending == 0L || pending + bytes <= window) return true
        // An idle relay may have lost the cumulative bitmap. One paced fragment can
        // elicit a fresh one without crediting any undelivered bytes or speed samples.
        if (idleAt == null || bytes > window || pending + bytes > MqttBrokerCatalog.PEER_INFLIGHT_BYTES) return false
        return flights.values.none { it.broker == broker && (it.bytes > window || idleAt - it.started < PROBE_AFTER_MS) }
    }
    fun retire(broker: String, generation: Long) {
        flights.values.removeAll { it.broker == broker && it.generation == generation }
    }
    fun latestRate(broker: String, now: Long): Long? = rates.entries.asSequence()
        .filter { it.key.second == broker && measured(it.key.first, broker, now) != null }
        .maxByOrNull { it.value.confirmedAt }?.value?.bytesPerSecond?.toLong()

    fun measured(peer: String, broker: String, now: Long): Double? = rates[peer to broker]?.takeIf {
        it.samples >= MqttBrokerCatalog.CHUNK_MIN_SAMPLES && now - it.confirmedAt in 0..30_000L
    }?.bytesPerSecond
    fun rate(peer: String, broker: String): Double = rates[peer to broker]?.takeIf { it.samples >= MqttBrokerCatalog.CHUNK_MIN_SAMPLES }
        ?.bytesPerSecond ?: MqttBrokerCatalog.UNMEASURED_CHUNK_BYTES_PER_SECOND.toDouble()
    fun forget(peer: String) {
        flights.keys.removeAll { it.peer == peer }
        rates.keys.removeAll { it.first == peer }
    }
    fun reset() { flights.clear(); rates.clear() }
    private companion object {
        const val PROBE_AFTER_MS = 2_000L
        const val INITIAL_WINDOW = 262144L
        const val MIN_WINDOW = 131072L
        const val MAX_WINDOW = 524288L
    }
}

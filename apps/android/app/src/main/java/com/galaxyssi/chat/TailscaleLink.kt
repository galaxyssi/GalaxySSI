package com.galaxyssi.chat

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Authenticated duplex Link. Only attachment frames may use parallel file sockets. */
internal class TailscaleLink(
    private val endpoint: (String) -> String?,
    private val packet: (MqttBrokerPool.Ingress, String, ByteArray) -> Unit,
    private val published: (MqttBrokerPool.PublishReceipt) -> Unit,
    private val changed: () -> Unit,
    private val connect: (String) -> Socket = { address ->
        LinkNetwork.open().apply {
            try {
                connect(InetSocketAddress(address, PORT), 3500)
                check(valid(localAddress.hostAddress.orEmpty()))
            }
            catch (error: Exception) { close(); throw error }
        }
    }
) : AutoCloseable {
    companion object {
        const val PORT = 42974
        private val lanePrefix = "GSSILANE".toByteArray()
        private val parallelPrefix = "GSSILANEML4:".toByteArray()
        private val duplexPrefix = "GSSILANEML6:".toByteArray()
        private const val MAX_LANES = 4
        private const val LANE_IDLE_MS = 60_000L
        private const val FILE_STALL_MS = 20_000L
        private val magic = "GalaxySSI/Tail/1\u0000".toByteArray()
        private fun now() = System.nanoTime() / 1_000_000
        fun valid(address: String): Boolean {
            val octets = address.split('.')
            return octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it } &&
                octets[0] == "100" && octets[1].toInt() in 64..127
        }

        private fun tag(key: ByteArray, role: String, bytes: ByteArray, seq: Long? = null): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                update(magic)
                update(role.toByteArray())
                if (seq != null) update(sequence(seq))
                doFinal(bytes)
            }

        private fun sequence(index: Long) = ByteBuffer.allocate(8).putLong(index).array()
        private fun DataInputStream.take(n: Int) = ByteArray(n).also { readFully(it) }
        private fun thread(name: String, work: () -> Unit) = Thread(work, name).apply { isDaemon = true; start() }
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val generations = AtomicLong()
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    private val nextTry = ConcurrentHashMap<String, Long>()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tail-check").apply { isDaemon = true } }
    @Volatile private var peers = emptyMap<String, MqttPeerRoutes.Binding>()
    @Volatile private var closed = false
    @Volatile var onFileSample: (String) -> Unit = {}
    private var started = false

    @Synchronized fun replace(bindings: List<MqttPeerRoutes.Binding>) {
        if (closed) return
        peers = bindings.filter { it.enabled }.associateBy { it.scope }
        nextTry.keys.retainAll(peers.keys)
        sessions.values.filterNot { it.current() }.forEach { it.socket.close() }
        if (!started) {
            started = true
            timer.scheduleWithFixedDelay({ runCatching { checkPeers() } }, 0, 1, TimeUnit.SECONDS)
        }
    }

    fun retry() {
        nextTry.clear()
        if (!closed) runCatching { timer.execute { checkPeers() } }
    }

    private val bulkConnecting = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()
    @Volatile private var listener: TailscalePeerListener? = null
    val listeningAddress get() = listener?.boundAddress

    @Synchronized fun enablePhonePeers(address: () -> String?) {
        check(listener == null && !closed)
        listener = TailscalePeerListener(address) { socket, local ->
            acceptPhone(socket) { listeningAddress == local }
        }
    }

    private fun checkPeers() {
        if (closed) return
        synchronized(this) {
            if (!closed) listener?.refresh(peers.values.any { it.phone && it.sender > it.receiver })
        }
        sessions.values.forEach { session ->
            if (!session.ready()) session.socket.close()
            else {
                session.lanes.values.forEach { lane ->
                    if (!lane.ready() || lane.slot > 0 && !session.unified && now() >= session.expandUntil && lane.idle())
                        lane.socket.close()
                }
                session.ensureLanes()
                session.pump()
            }
        }
        for ((scope, binding) in peers) {
            if (closed || connecting.size >= 16) return
            // Both phones make the same decision about which end dials.
            if (binding.phone && binding.sender >= binding.receiver) continue
            if (scope in connecting || now() < (nextTry[scope] ?: 0)) continue
            val address = endpoint(scope)?.takeIf(::valid) ?: continue
            if (!connecting.add(scope)) continue
            thread("tail-receive") {
                try { dial(binding, address, null) }
                catch (_: Exception) { /* Offline or failed authentication: keep MQTT available. */ }
                finally {
                    nextTry[scope] = now() + 1500
                    connecting.remove(scope)
                }
            }
        }
    }

    private fun startBulk(parent: Session, slot: Int) {
        val token = parent.generation to slot
        if (!parent.current() || !bulkConnecting.add(token)) return
        thread("tail-bulk") {
            try { dial(parent.binding, parent.address, parent, slot) }
            catch (_: Exception) { /* Main socket remains usable, including for files. */ }
            finally {
                parent.bulkRetry[slot] = now() + 3000
                bulkConnecting.remove(token)
            }
        }
    }

    private fun dial(binding: MqttPeerRoutes.Binding, address: String, parent: Session?, slot: Int = 0) {
        connect(address).use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            require(input.take(magic.size).contentEquals(magic))
            val challenge = input.take(32)
            val banner = String(challenge, Charsets.US_ASCII)
            val duplex = !binding.phone && banner.startsWith("GSSIBIN1WIDE+MZ6")
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (parent?.parallel == true) {
                val prefix = if (duplex) duplexPrefix else parallelPrefix
                prefix.copyInto(nonce)
                nonce[prefix.size] = slot.toByte()
            } else if (parent != null) lanePrefix.copyInto(nonce)
            val seed = challenge + nonce
            val secret = parent?.key ?: binding.secret.toByteArray()
            output.write(nonce + tag(secret, "phone", seed))
            val key = tag(secret, "session", seed)
            require(MessageDigest.isEqual(tag(key, "desktop", seed), input.take(32)))
            output.write(tag(key, "ready", seed))
            val limit = when {
                binding.phone -> 0
                banner.startsWith("GSSIBIN1WIDE") -> 11
                banner.startsWith("GSSIBIN1") -> 5
                else -> 0
            }
            val dual = parent == null && banner.startsWith(if (binding.phone) "GSSIPEER+" else "GSSIBIN1WIDE+")
            val unified = dual && !binding.phone && (duplex || banner.startsWith("GSSIBIN1WIDE+MZ5"))
            val compact = unified || (dual && !binding.phone && banner.startsWith("GSSIBIN1WIDE+MZ4"))
            val session = Session(socket, binding, address, parent?.generation ?: generations.incrementAndGet(),
                key, limit, parent, dual, slot = slot,
                parallel = compact || (dual && !binding.phone && banner.startsWith("GSSIBIN1WIDE+ML4")),
                compact = compact, unified = unified, binaryDown = duplex && parent?.parallel == true)
            runSession(session, input, output)
        }
    }

    internal fun acceptPhone(socket: Socket, stillListening: () -> Boolean) {
        socket.tcpNoDelay = true
        socket.soTimeout = 5000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it); "GSSIPEER+".toByteArray().copyInto(it) }
        output.write(magic + challenge)
        val nonce = input.take(32)
        val proof = input.take(32)
        val seed = challenge + nonce
        val lane = nonce.copyOfRange(0, lanePrefix.size).contentEquals(lanePrefix)
        for (binding in peers.values) {
            if (!binding.phone || !binding.enabled || binding.sender <= binding.receiver) continue
            val parent = if (lane) sessions[binding.scope]?.takeIf { it.ready() } ?: continue else null
            val secret = parent?.key ?: binding.secret.toByteArray()
            if (!MessageDigest.isEqual(proof, tag(secret, "phone", seed))) continue
            val key = tag(secret, "session", seed)
            output.write(tag(key, "desktop", seed))
            require(MessageDigest.isEqual(tag(key, "ready", seed), input.take(32)))
            val session = Session(socket, binding, socket.inetAddress.hostAddress.orEmpty(),
                parent?.generation ?: generations.incrementAndGet(), key, 0, parent, false, stillListening)
            runSession(session, input, output)
            return
        }
    }

    private fun runSession(session: Session, input: DataInputStream, output: DataOutputStream) {
        val parent = session.parent
        val scope = session.binding.scope
        session.socket.soTimeout = if (parent == null) 30000 else 90000
        synchronized(this) {
            if (!session.bound()) return
            if (parent == null) sessions.put(scope, session)?.socket?.close()
            else {
                if (!parent.ready()) return
                parent.lanes.put(session.slot, session)?.socket?.close()
            }
        }
        try {
            thread("tail-send") { session.writeLoop(output) }
            if (parent == null) {
                session.ensureLanes()
                changed()
            } else {
                parent.drain()
            }
            session.readLoop(input)
        } finally {
            synchronized(this) {
                if (parent == null) {
                    sessions.remove(scope, session)
                    session.lanes.values.forEach { it.socket.close() }
                } else parent.lanes.remove(session.slot, session)
            }
            try { if (parent == null) changed() } finally { session.abort() }
        }
    }

    fun bulkReady(scope: String) = bulkCount(scope) > 0
    fun bulkCount(scope: String) = sessions[scope]?.lanes?.values?.count { it.ready() } ?: 0
    fun filesStalled(scope: String) = sessions[scope]?.stalled() == true
    fun fileRate(scope: String) = sessions[scope]?.recentRate()
    data class FileStats(val adapter: String?, val rate: Long?, val ackMs: Long?)
    fun fileStats(scope: String) = sessions[scope]?.takeIf { it.ready() }?.statsSnapshot()
    fun warmUpload(scope: String, agent: Boolean = false): Boolean {
        val session = sessions[scope]?.takeIf { it.compact && it.ready() && !it.stalled() } ?: return false
        if (agent && !session.unified) return false
        session.expand()
        return true
    }

    data class UploadProfile(val generation: Long, val width: Int, val compact: Boolean)
    fun uploadProfile(scope: String) = sessions[scope]?.takeIf { it.blockLimit > 0 && it.ready() }?.let {
        val width = when {
            !it.parallel -> it.blockLimit
            it.allSlow() -> 1
            it.compact -> 3
            else -> 5
        }
        UploadProfile(it.generation, width, it.compact)
    }

    fun generation(scope: String): Long? = sessions[scope]?.takeIf { it.ready() }?.generation
    fun blockLimit(scope: String) = sessions[scope]?.takeIf { it.ready() }?.blockLimit ?: 0
    fun supportsStream(scope: String) = blockLimit(scope) > 0
    fun stream(scope: String, topic: String, blocks: List<ByteArray>, profile: UploadProfile? = null,
               complete: (Boolean) -> Unit) =
        sessions[scope]?.takeIf { profile == null || it.generation == profile.generation }
            ?.submit(topic, blocks, complete) == true
    fun activeTopics() = sessions.values.filter { it.ready() }.flatMap { it.binding.receiveTopics }.toSet()
    fun publish(generation: Long, topic: String, bytes: ByteArray, attempt: String, chunk: Boolean = false): Long? =
        sessions.values.firstOrNull { it.generation == generation }?.let {
            (if (chunk) it.fileLane() else it)?.send(topic, bytes, attempt, chunk)
        }

    private class Pending(val done: (Boolean) -> Unit, val streamBytes: Int = 0,
                          val bytes: Int = streamBytes, var writtenAt: Long? = null, val started: Long = now())
    private class Upload(val topic: String, val block: ByteArray, val queuedAt: Long = now(), val done: (Boolean) -> Unit)
    private inner class Session(val socket: Socket, val binding: MqttPeerRoutes.Binding,
                                val address: String, val generation: Long, val key: ByteArray, val blockLimit: Int,
                                val parent: Session?, val dual: Boolean, val listening: (() -> Boolean)? = null,
                                val slot: Int = 0, val parallel: Boolean = false, val compact: Boolean = false,
                                val binaryDown: Boolean = false,
                                val unified: Boolean = false) {
        val adapter = if (parent == null) LinkNetwork.interfaceName(socket) else null
        val lanes = ConcurrentHashMap<Int, Session>()
        val bulkRetry = ConcurrentHashMap<Int, Long>()
        @Volatile var expandUntil = 0L
        private val stats = TailLaneStats()
        private var reportedAt = 0L
        fun allSlow(): Boolean {
            val live = lanes.values.filter { it.ready() }
            return live.isNotEmpty() && live.all { it.stats.slow }
        }
        @Volatile private var fileAck = 0L
        private var batchStart = 0L
        private var batchBytes = 0L
        private var batchAcks = 0
        private var measuredAt = 0L
        private var measuredRate = 0.0
        private var fileAckMs: Long? = null
        @Synchronized fun statsSnapshot() = FileStats(adapter, recentRate()?.toLong(),
            fileAckMs?.takeIf { now() - fileAck < 30_000 })
        @Synchronized fun recentRate() = measuredRate.takeIf { it > 0 && now() - measuredAt < 30_000 }
        @Synchronized private fun progress(ack: Pending) {
            val at = now()
            if (at - fileAck > 30_000 || batchStart == 0L) {
                batchStart = ack.started
                batchBytes = 0L
                batchAcks = 0
            }
            fileAck = at
            fileAckMs = at - ack.started
            batchBytes += ack.bytes
            if (++batchAcks >= MqttBrokerCatalog.CHUNK_MIN_SAMPLES && at - batchStart >= 1000) {
                measuredRate = batchBytes * 1000.0 / (at - batchStart)
                measuredAt = at
                batchStart = at
                batchBytes = 0L
                batchAcks = 0
            }
        }
        private var lastAck = 0L
        private var window = 128 * 1024
        fun ensureLanes() {
            if (!dual) return
            val at = now()
            for (i in 0 until (if (unified || at < expandUntil) MAX_LANES else 1)) {
                if (!lanes.containsKey(i) && at >= (bulkRetry[i] ?: 0)) startBulk(this, i)
            }
        }
        fun expand() {
            if (!parallel) return
            expandUntil = now() + LANE_IDLE_MS
            ensureLanes()
        }
        @Synchronized fun idle() = pending.isEmpty() && queue.size == 0 && writingSince == null
        @Synchronized private fun cost(limitWindow: Boolean): Long? {
            if (!ready()) return null
            val bytes = pending.values.sumOf { it.bytes }
            if (!limitWindow) return bytes.toLong()
            if (bytes >= window) return null
            if (parent?.compact != true) return bytes.toLong()
            return stats.cost(bytes, oldest()?.let { now() - it } ?: 0L)
        }
        @Synchronized private fun oldest() = pending.values.minOfOrNull { it.started }
        @Synchronized fun stalled(): Boolean {
            val since = lanes.values.mapNotNull { it.oldest() }.minOrNull() ?: uploads.firstOrNull()?.queuedAt
                ?: return false
            return now() - maxOf(since, fileAck) >= FILE_STALL_MS
        }
        @Synchronized private fun acknowledge(id: Long): Pending? {
            val ack = pending.remove(id) ?: return null
            val at = now()
            if (parent != null) {
                lastAck = at
                val elapsed = at - ack.started
                stats.record(ack.started, at, ack.bytes)
                if (elapsed > 3000) {
                    window = if (parent.compact) 96 * 1024 else 64 * 1024
                } else if (elapsed < 1200) {
                    window = (window * 2).coerceAtMost(2 * 1024 * 1024)
                }
            }
            return ack
        }
        @Synchronized private fun sample(ack: Pending): String? {
            val at = now()
            if (ack.streamBytes == 0 || (pending.isNotEmpty() && at - reportedAt < 1000)) return null
            reportedAt = at
            return "path=tail lane=$slot ack_ms=${lastAck - ack.started} " +
                "write_ms=${ack.writtenAt?.minus(ack.started) ?: -1} rate_Bps=${stats.rate} " +
                "pending_bytes=${pending.values.sumOf { it.bytes }} queued=${queue.size} " +
                "oldest_ms=${oldest()?.let { at - it } ?: 0L} slow=${stats.slow}"
        }
        fun fileLane(limitWindow: Boolean = false): Session? {
            expand()
            return lanes.values.mapNotNull { lane -> lane.cost(limitWindow)?.let { lane to it } }
                .minByOrNull { it.second }?.first
                ?: takeIf { !parallel && lanes.isEmpty() }
        }
        // Share the original byte credit across all sockets. Keep excess blocks here
        // until an ACK or a new lane arrives, not behind a slow socket's TCP writes.
        private val uploads = ArrayDeque<Upload>()
        private var uploadBytes = 0
        private var uploadCount = 0
        @Synchronized fun submit(topic: String, blocks: List<ByteArray>, complete: (Boolean) -> Unit): Boolean {
            if (!parallel) return fileLane()?.stream(topic, blocks, complete) == true
            if (!ready() || topic !in binding.sendTopics || blocks.isEmpty() ||
                blocks.size > 3 * MqttBrokerCatalog.INFLIGHT_PACKETS ||
                blocks.any { it.size !in 33..(512 * 1024 + 28) } ||
                uploadBytes + blocks.sumOf { it.size } > MqttBrokerCatalog.INFLIGHT_BYTES ||
                uploadCount + blocks.size > 3 * MqttBrokerCatalog.INFLIGHT_PACKETS) return false
            val left = AtomicLong(blocks.size.toLong())
            val failed = java.util.concurrent.atomic.AtomicBoolean()
            for (block in blocks) {
                uploadBytes += block.size
                uploadCount++
                uploads.addLast(Upload(topic, block) { ok ->
                    synchronized(this) {
                        uploadBytes -= block.size
                        uploadCount--
                    }
                    if (!ok) failed.set(true)
                    val last = left.decrementAndGet() == 0L
                    if (last) complete(ok && !failed.get())
                })
            }
            drain()
            return true
        }
        fun pump() {
            val expired = synchronized(this) {
                if (uploads.isEmpty()) return
                drain()
                if (uploads.isEmpty() || !stalled() || lanes.values.any { it.ready() }) return
                uploads.toList().also { uploads.clear() }
            }
            // Only release work not yet assigned to a socket. Never replay a live write.
            expired.forEach { it.done(false) }
        }
        @Synchronized fun drain() {
            while (uploads.isNotEmpty() && current()) {
                val lane = fileLane(limitWindow = true) ?: break
                val item = uploads.first()
                if (!lane.stream(item.topic, listOf(item.block), item.done)) break
                uploads.removeFirst()
            }
        }
        private val pending = mutableMapOf<Long, Pending>()
        private val queue = MqttSendQueue<ByteArray>()
        private val queued = Semaphore(0)
        private val counter: AtomicLong = parent?.counter ?: AtomicLong()
        @Volatile private var seen = now()
        fun bound() = !closed && !socket.isClosed && peers[binding.scope] == binding &&
            (listening?.invoke() ?: (endpoint(binding.scope) == address))
        fun current(): Boolean = bound() && if (parent == null) sessions[binding.scope] === this
            else parent.lanes[slot] === this && parent.current()

        @Volatile private var writingSince: Long? = null
        @Synchronized fun ready(): Boolean {
            val at = now()
            val idle = if (parent == null) 30_000L else 90_000L
            val timeout = if (parent == null) 45_000L else 90_000L
            return current() && at - seen < idle && writingSince?.let { at - it < timeout } != false &&
                pending.values.all { entry -> entry.writtenAt?.let { at - maxOf(it, lastAck) < timeout } != false }
        }

        @Synchronized private fun offer(body: ByteArray, chunk: Boolean): Boolean {
            if (queue.size >= 4 * MqttBrokerCatalog.INFLIGHT_PACKETS + 2) return false
            queue.add(body, chunk)
            queued.release()
            return true
        }

        @Synchronized fun send(topic: String, data: ByteArray, attempt: String, chunk: Boolean): Long? {
            if (!ready() || topic !in binding.sendTopics ||
                pending.values.count { it.streamBytes == 0 } >= MqttBrokerCatalog.INFLIGHT_PACKETS) return null
            val id = counter.incrementAndGet()
            val name = topic.toByteArray()
            val body = ByteBuffer.allocate(11 + name.size + data.size).put('D'.code.toByte()).putLong(id)
                .putShort(name.size.toShort()).put(name).put(data).array()
            if (!offer(body, chunk)) return null
            val physical = MqttMultipathPolicy.PhysicalKey("tail", generation, id.toInt())
            pending[id] = Pending({ ok -> published(MqttBrokerPool.PublishReceipt(id, physical, attempt, ok)) },
                bytes = data.size)
            return id
        }

        @Synchronized fun stream(topic: String, blocks: List<ByteArray>, complete: (Boolean) -> Unit): Boolean {
            // Backpressure bounds retained memory, not throughput. Ordinary packets and ACKs
            // keep independent slots even while an entire attachment window is in flight.
            val limit = if (blockLimit == 11) 512 * 1024 + 28 else 256 * 1024 + 28
            if (blockLimit == 0 || !ready() || topic !in binding.sendTopics || blocks.isEmpty() ||
                blocks.any { it.size !in 33..limit } ||
                pending.values.sumOf { it.streamBytes } + blocks.sumOf { it.size } > MqttBrokerCatalog.INFLIGHT_BYTES ||
                pending.size + blocks.size > 3 * MqttBrokerCatalog.INFLIGHT_PACKETS ||
                queue.size + blocks.size > 3 * MqttBrokerCatalog.INFLIGHT_PACKETS) return false
            val name = topic.toByteArray()
            val remaining = AtomicLong(blocks.size.toLong())
            for (bytes in blocks) {
                val id = counter.incrementAndGet()
                val body = ByteBuffer.allocate(11 + name.size + bytes.size).put('B'.code.toByte()).putLong(id)
                    .putShort(name.size.toShort()).put(name).put(bytes).array()
                pending[id] = Pending({ ok ->
                    if (!ok) {
                        if (remaining.getAndSet(0) > 0) complete(false)
                    } else if (remaining.decrementAndGet() == 0L) complete(true)
                }, bytes.size)
                check(offer(body, true))
            }
            return true
        }

        fun abort() {
            socket.close()
            val waiting = synchronized(this) { uploads.toList().also { uploads.clear() } }
            waiting.forEach { it.done(false) }
            val lost = synchronized(this) { pending.values.toList().also { pending.clear() } }
            lost.forEach { it.done(false) }
        }

        fun writeLoop(output: DataOutputStream) {
            try {
                var seq = 0L
                while (current()) {
                    val body = if (queued.tryAcquire(3, TimeUnit.SECONDS)) synchronized(this) { queue.removeFirst() }
                        else byteArrayOf('P'.code.toByte())
                    if (!ready()) break
                    val mac = tag(key, if (listening == null) "C" else "S", body, seq++)
                    writingSince = now()
                    output.write(ByteBuffer.allocate(4 + body.size + mac.size).putInt(body.size).put(body).put(mac).array())
                    writingSince = null
                    if (body[0] == 'D'.code.toByte() || body[0] == 'B'.code.toByte()) synchronized(this) {
                        pending[ByteBuffer.wrap(body).getLong(1)]?.writtenAt = now()
                    }
                }
            } catch (_: java.io.IOException) {
                // Closing wakes the reader, which fails all unacknowledged attempts.
            } finally { socket.close() }
        }

        fun readLoop(input: DataInputStream) {
            var seq = 0L
            while (current()) {
                val size = input.readInt()
                require(size in 1..MqttBrokerCatalog.PACKET_BYTES + 11)
                val body = input.take(size)
                require(MessageDigest.isEqual(tag(key, if (listening == null) "S" else "C", body, seq++), input.take(32)))
                if (!current()) break
                seen = now()
                val frame = ByteBuffer.wrap(body)
                when (val kind = frame.get().toInt().toChar()) {
                    'P' -> require(size == 1)
                    'A' -> {
                        require(size == 9)
                        acknowledge(frame.long)?.let { ack ->
                            parent?.progress(ack)
                            // Refill before a completion callback can block on durable storage.
                            parent?.drain()
                            ack.done(true)
                            if (parent != null) sample(ack)?.let { line -> runCatching { onFileSample(line) } }
                        }
                    }
                    'D', 'B' -> {
                        require(kind != 'B' || binaryDown)
                        if (size >= 32 * 1024) parent?.expand()
                        val id = frame.long
                        val length = frame.short.toInt() and 65535
                        require(length in 1 until frame.remaining())
                        val topic = ByteArray(length).also { frame.get(it) }.decodeToString(throwOnInvalidSequence = true)
                        require(topic in binding.receiveTopics)
                        val raw = body.copyOfRange(frame.position(), size)
                        // Restore the canonical opaque packet before the normal Link and Signal checks.
                        val payload = if (kind == 'B') {
                            require(raw.size in 33..(512 * 1024 + 28))
                            java.util.Base64.getUrlEncoder().withoutPadding().encode(raw)
                        } else raw
                        require(mqttPublishPacketBytes(topic, payload.size) <= MqttBrokerCatalog.PACKET_BYTES)
                        packet(MqttBrokerPool.Ingress("tail", generation, seen), topic, payload)
                        check(offer(byteArrayOf('A'.code.toByte()) + sequence(id), chunk = false))
                    }
                    else -> error("Unexpected link frame")
                }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        timer.shutdownNow()
        listener?.close()
        sessions.values.forEach { it.socket.close() }
    }
}

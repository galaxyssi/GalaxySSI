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

/** Authenticated duplex Link for paired computers and phones, with an optional bulk lane. */
internal class TailscaleLink(
    private val endpoint: (String) -> String?,
    private val packet: (MqttBrokerPool.Ingress, String, ByteArray) -> Unit,
    private val published: (MqttBrokerPool.PublishReceipt) -> Unit,
    private val changed: () -> Unit,
    private val connect: (String) -> Socket = { address ->
        Socket().apply {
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

    private val bulkConnecting = ConcurrentHashMap.newKeySet<Long>()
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
                session.bulk?.takeUnless { it.ready() }?.socket?.close()
                if (session.dual && session.bulk == null && now() >= session.bulkRetry) startBulk(session)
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

    private fun startBulk(parent: Session) {
        if (!parent.current() || !bulkConnecting.add(parent.generation)) return
        thread("tail-bulk") {
            try { dial(parent.binding, parent.address, parent) }
            catch (_: Exception) { /* Main socket remains usable, including for files. */ }
            finally {
                parent.bulkRetry = now() + 3000
                bulkConnecting.remove(parent.generation)
            }
        }
    }

    private fun dial(binding: MqttPeerRoutes.Binding, address: String, parent: Session?) {
        connect(address).use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            require(input.take(magic.size).contentEquals(magic))
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (parent != null) lanePrefix.copyInto(nonce)
            val challenge = input.take(32)
            val seed = challenge + nonce
            val secret = parent?.key ?: binding.secret.toByteArray()
            output.write(nonce + tag(secret, "phone", seed))
            val key = tag(secret, "session", seed)
            require(MessageDigest.isEqual(tag(key, "desktop", seed), input.take(32)))
            output.write(tag(key, "ready", seed))
            val banner = String(challenge, Charsets.US_ASCII)
            val limit = when {
                binding.phone -> 0
                banner.startsWith("GSSIBIN1WIDE") -> 11
                banner.startsWith("GSSIBIN1") -> 5
                else -> 0
            }
            val dual = parent == null && banner.startsWith(if (binding.phone) "GSSIPEER+" else "GSSIBIN1WIDE+")
            val session = Session(socket, binding, address, parent?.generation ?: generations.incrementAndGet(),
                key, limit, parent, dual)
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
        session.socket.soTimeout = 30000
        synchronized(this) {
            if (!session.bound()) return
            if (parent == null) sessions.put(scope, session)?.socket?.close()
            else {
                if (!parent.ready()) return
                parent.bulk?.socket?.close()
                parent.bulk = session
            }
        }
        try {
            thread("tail-send") { session.writeLoop(output) }
            if (parent == null) {
                changed()
                if (session.dual) startBulk(session)
            }
            session.readLoop(input)
        } finally {
            synchronized(this) {
                if (parent == null) {
                    sessions.remove(scope, session)
                    session.bulk?.socket?.close()
                } else if (parent.bulk === session) parent.bulk = null
            }
            try { if (parent == null) changed() } finally { session.abort() }
        }
    }

    fun bulkReady(scope: String) = sessions[scope]?.bulk?.ready() == true

    fun generation(scope: String): Long? = sessions[scope]?.takeIf { it.ready() }?.generation
    fun blockLimit(scope: String) = sessions[scope]?.takeIf { it.ready() }?.blockLimit ?: 0
    fun supportsStream(scope: String) = blockLimit(scope) > 0
    fun stream(scope: String, topic: String, blocks: List<ByteArray>, complete: (Boolean) -> Unit) =
        sessions[scope]?.fileLane()?.stream(topic, blocks, complete) == true
    fun activeTopics() = sessions.values.filter { it.ready() }.flatMap { it.binding.receiveTopics }.toSet()
    fun publish(generation: Long, topic: String, bytes: ByteArray, attempt: String, chunk: Boolean = false): Long? =
        sessions.values.firstOrNull { it.generation == generation }?.let {
            (if (chunk) it.fileLane() else it).send(topic, bytes, attempt, chunk)
        }

    private class Pending(val done: (Boolean) -> Unit, val streamBytes: Int = 0, var writtenAt: Long? = null)
    private inner class Session(val socket: Socket, val binding: MqttPeerRoutes.Binding,
                                val address: String, val generation: Long, val key: ByteArray, val blockLimit: Int,
                                val parent: Session?, val dual: Boolean, val listening: (() -> Boolean)? = null) {
        @Volatile var bulk: Session? = null
        @Volatile var bulkRetry = 0L
        fun fileLane(): Session = bulk?.takeIf { it.ready() } ?: this
        private val pending = mutableMapOf<Long, Pending>()
        private val queue = MqttSendQueue<ByteArray>()
        private val queued = Semaphore(0)
        private val counter: AtomicLong = parent?.counter ?: AtomicLong()
        @Volatile private var seen = now()
        fun bound() = !closed && !socket.isClosed && peers[binding.scope] == binding &&
            (listening?.invoke() ?: (endpoint(binding.scope) == address))
        fun current(): Boolean = bound() && if (parent == null) sessions[binding.scope] === this
            else parent.bulk === this && parent.current()

        @Volatile private var writingSince: Long? = null
        @Synchronized fun ready(): Boolean {
            val at = now()
            return current() && at - seen < 30000 && writingSince?.let { at - it < 45000 } != false &&
                pending.values.all { entry -> entry.writtenAt?.let { at - it < 45000 } != false }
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
            pending[id] = Pending({ ok -> published(MqttBrokerPool.PublishReceipt(id, physical, attempt, ok)) })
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
                when (frame.get().toInt().toChar()) {
                    'P' -> require(size == 1)
                    'A' -> {
                        require(size == 9)
                        synchronized(this) { pending.remove(frame.long) }?.done?.invoke(true)
                    }
                    'D' -> {
                        val id = frame.long
                        val length = frame.short.toInt() and 65535
                        require(length in 1 until frame.remaining())
                        val topic = ByteArray(length).also { frame.get(it) }.decodeToString(throwOnInvalidSequence = true)
                        require(topic in binding.receiveTopics &&
                            mqttPublishPacketBytes(topic, frame.remaining()) <= MqttBrokerCatalog.PACKET_BYTES)
                        packet(MqttBrokerPool.Ingress("tail", generation, seen), topic, body.copyOfRange(frame.position(), size))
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

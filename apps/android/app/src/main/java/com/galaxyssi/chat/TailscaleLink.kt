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

/** A duplex socket per paired Desktop. Payloads remain the original sealed Link envelopes. */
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
        private val magic = "GalaxySSI/Tail/1\u0000".toByteArray()
        private fun now() = System.nanoTime() / 1_000_000
        fun valid(address: String): Boolean {
            val octets = address.split('.')
            return octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it } &&
                octets[0] == "100" && octets[1].toInt() in 64..127
        }

        private fun tag(key: ByteArray, role: String, bytes: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                update(magic)
                update(role.toByteArray())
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

    private fun checkPeers() {
        sessions.values.filterNot { it.ready() }.forEach { it.socket.close() }
        for ((scope, binding) in peers) {
            if (closed || connecting.size >= 16) return
            if (scope in connecting || now() < (nextTry[scope] ?: 0)) continue
            val address = endpoint(scope)?.takeIf(::valid) ?: continue
            if (!connecting.add(scope)) continue
            thread("tail-receive") {
                try {
                    connect(address).use { socket ->
                        socket.tcpNoDelay = true
                        socket.soTimeout = 5000
                        val input = DataInputStream(socket.getInputStream())
                        val output = DataOutputStream(socket.getOutputStream())
                        require(input.take(magic.size).contentEquals(magic))
                        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                        val seed = input.take(32) + nonce
                        val secret = binding.secret.toByteArray()
                        output.write(nonce + tag(secret, "phone", seed))
                        val key = tag(secret, "session", seed)
                        require(MessageDigest.isEqual(tag(key, "desktop", seed), input.take(32)))
                        output.write(tag(key, "ready", seed))
                        socket.soTimeout = 10000
                        val session = Session(socket, binding, address, generations.incrementAndGet(), key)
                        synchronized(this) {
                            if (closed || peers[scope] != binding || endpoint(scope) != address) return@use
                            sessions[scope] = session
                        }
                        try {
                            thread("tail-send") { session.writeLoop(output) }
                            changed()
                            session.readLoop(input)
                        } finally {
                            sessions.remove(scope, session)
                            try { changed() } finally { session.abort() }
                        }
                    }
                } catch (_: Exception) {
                    // Offline VPN, closed socket or failed pair authentication: keep MQTT live.
                } finally {
                    nextTry[scope] = now() + 5000
                    connecting.remove(scope)
                }
            }
        }
    }

    fun generation(scope: String): Long? = sessions[scope]?.takeIf { it.ready() }?.generation
    fun activeTopics() = sessions.values.filter { it.ready() }.flatMap { it.binding.receiveTopics }.toSet()
    fun publish(generation: Long, topic: String, bytes: ByteArray, attempt: String, chunk: Boolean = false): Long? =
        sessions.values.firstOrNull { it.generation == generation }?.send(topic, bytes, attempt, chunk)

    private inner class Session(val socket: Socket, val binding: MqttPeerRoutes.Binding,
                                val address: String, val generation: Long, val key: ByteArray) {
        private val pending = mutableMapOf<Long, Pair<MqttBrokerPool.PublishReceipt, Long>>()
        private val queue = MqttSendQueue<ByteArray>()
        private val queued = Semaphore(0)
        private var counter = 0L
        @Volatile private var seen = now()
        fun current() = !closed && !socket.isClosed && peers[binding.scope] == binding &&
            endpoint(binding.scope) == address && sessions[binding.scope] === this

        @Synchronized fun ready() = current() && now() - seen < 10000 && pending.values.all { now() - it.second < 10000 }

        @Synchronized private fun offer(body: ByteArray, chunk: Boolean): Boolean {
            if (queue.size >= 2 * MqttBrokerCatalog.INFLIGHT_PACKETS + 2) return false
            queue.add(body, chunk)
            queued.release()
            return true
        }

        @Synchronized fun send(topic: String, data: ByteArray, attempt: String, chunk: Boolean): Long? {
            if (!ready() || topic !in binding.sendTopics || pending.size >= MqttBrokerCatalog.INFLIGHT_PACKETS) return null
            val id = ++counter
            val name = topic.toByteArray()
            val body = ByteBuffer.allocate(11 + name.size + data.size).put('D'.code.toByte()).putLong(id)
                .putShort(name.size.toShort()).put(name).put(data).array()
            if (!offer(body, chunk)) return null
            val physical = MqttMultipathPolicy.PhysicalKey("tail", generation, id.toInt())
            pending[id] = MqttBrokerPool.PublishReceipt(id, physical, attempt, true) to now()
            return id
        }

        fun abort() {
            socket.close()
            val lost = synchronized(this) { pending.values.toList().also { pending.clear() } }
            lost.forEach { published(it.first.copy(brokerAcked = false)) }
        }

        fun writeLoop(output: DataOutputStream) {
            try {
                var seq = 0L
                while (current()) {
                    val body = if (queued.tryAcquire(3, TimeUnit.SECONDS)) synchronized(this) { queue.removeFirst() }
                        else byteArrayOf('P'.code.toByte())
                    if (!ready()) break
                    output.writeInt(body.size)
                    output.write(body)
                    output.write(tag(key, "C", sequence(seq++) + body))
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
                require(MessageDigest.isEqual(tag(key, "S", sequence(seq++) + body), input.take(32)))
                if (!current()) break
                seen = now()
                val frame = ByteBuffer.wrap(body)
                when (frame.get().toInt().toChar()) {
                    'P' -> require(size == 1)
                    'A' -> {
                        require(size == 9)
                        synchronized(this) { pending.remove(frame.long) }?.let { published(it.first) }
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
        sessions.values.forEach { it.socket.close() }
    }
}

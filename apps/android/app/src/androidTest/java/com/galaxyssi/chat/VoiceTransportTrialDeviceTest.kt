package com.galaxyssi.chat

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** tools/testing/voice_link_lab.py only. Works with synthetic bytes, never the user's pairing. */
class VoiceTransportTrialDeviceTest {
    private val cases = listOf("command", "status", "image_up", "image_down", "file_up", "file_down")
    private val sizes = listOf(256, 160, 500_000, 500_000, 10_000_000, 10_000_000)
    private val chunk = 32768
    private val bytes = ByteArray(chunk).apply { SecureRandom().nextBytes(this) }
    private val mac = Mac.getInstance("HmacSHA256")
    private val digest = MessageDigest.getInstance("SHA-256")
    private fun now() = SystemClock.elapsedRealtime()

    private interface Link : Closeable {
        fun open()
        fun write(frame: ByteArray)
        fun read(): ByteArray
        fun brokerMs(): Long? = null
    }

    private inner class Tunnel(val host: String, val port: Int) : Link {
        private val socket = Socket()
        private lateinit var input: DataInputStream
        private lateinit var output: DataOutputStream

        override fun open() {
            val parts = host.split('.')
            require(parts.size == 4 && parts.all { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } == true })
            require(parts.first() == "100" && parts[1].toInt() in 64..127)
            socket.soTimeout = 12_000
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 8_000)
            input = DataInputStream(socket.getInputStream())
            output = DataOutputStream(socket.getOutputStream())
        }

        override fun write(frame: ByteArray) {
            output.write(ByteBuffer.allocate(2 + frame.size).putShort(frame.size.toShort()).put(frame).array())
        }

        override fun read(): ByteArray {
            val size = input.readUnsignedShort()
            require(size in 38..(chunk + 38))
            return ByteArray(size).also { input.readFully(it) }
        }

        override fun close() = socket.close()
    }

    private inner class Broker(host: String, port: Int, key: ByteArray) : Link, MqttCallback {
        private val queue = ArrayBlockingQueue<ByteArray>(32)
        private val topic = "galaxyssi-diagnostics/" + AgentAttachmentTransferProtocol.sha256(key)
        private val client = MqttAsyncClient("ssl://$host:$port", "lab-" + UUID.randomUUID().toString().take(16),
            MemoryPersistence())
        private val acknowledgements = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        private var first = -1
        private var sentAt = 0L

        override fun open() {
            client.setCallback(this)
            client.connect(MqttConnectOptions().apply {
                isCleanSession = true
                isAutomaticReconnect = false
                connectionTimeout = 8
                isHttpsHostnameVerificationEnabled = true
            }).waitForCompletion(12_000)
            val sub = client.subscribe("$topic/down", 1)
            sub.waitForCompletion(10_000)
            check(sub.grantedQos.singleOrNull() == 1)
        }

        override fun connectionLost(cause: Throwable?) { queue.offer(ByteArray(0)) }
        override fun messageArrived(name: String, message: MqttMessage) {
            if (name == "$topic/down" && !message.isRetained && message.payload.size in 38..(chunk + 38))
                queue.offer(message.payload)
        }

        override fun deliveryComplete(token: IMqttDeliveryToken) {
            acknowledgements[token.messageId] = now()
        }

        override fun write(frame: ByteArray) {
            val start = now()
            val token = client.publish("$topic/up", frame, 1, false)
            if (frame[4].toInt() == 0 && frame[5].toInt() == 0) {
                first = token.messageId
                sentAt = start
            }
        }

        override fun read() = checkNotNull(queue.poll(12, TimeUnit.SECONDS))
        override fun brokerMs() = acknowledgements[first]?.minus(sentAt)?.takeIf { it >= 0 }
        override fun close() {
            runCatching { client.disconnectForcibly(0, 500) }
            runCatching { client.close(true) }
        }
    }

    private fun exchange(link: Link, trial: Int, case: Int, row: JSONObject) {
        val amount = sizes[case]
        val parts = (amount + chunk - 1) / chunk
        val received = BooleanArray(parts)
        val upload = case % 2 == 0
        val started = now()
        var sent = 0
        var count = 0
        var repeats = 0
        fun size(index: Int) = minOf(chunk, amount - index * chunk)
        while (count < parts) {
            check(now() - started < 75_000)
            while (sent < minOf(parts, count + 6)) {
                val frame = ByteBuffer.allocate(6 + if (upload) size(sent) else 0)
                    .put(1.toByte()).put(case.toByte()).putShort(trial.toShort()).putShort(sent.toShort())
                if (upload) frame.put(bytes, 0, size(sent))
                val body = frame.array()
                link.write(body + mac.doFinal(body))
                sent++
            }
            val packet = link.read()
            val unsigned = packet.size - 32
            check(unsigned >= 6)
            mac.update(packet, 0, unsigned)
            check(MessageDigest.isEqual(mac.doFinal(), packet.copyOfRange(unsigned, packet.size)))
            val header = ByteBuffer.wrap(packet)
            check(header.get().toInt() == 2)
            val replyCase = header.get().toInt()
            val replyTrial = header.short.toInt()
            val index = header.short.toInt()
            if (replyTrial != trial || replyCase != case || index in received.indices && received[index]) {
                row.put("duplicatesOrLate", ++repeats)
                continue
            }
            check(index in 0 until sent)
            if (upload) {
                digest.update(bytes, 0, size(index))
                check(MessageDigest.isEqual(digest.digest(), packet.copyOfRange(6, unsigned)))
            } else check(unsigned == 6 + size(index))
            received[index] = true
            if (count++ == 0) row.put("firstVerifiedMs", now() - started)
            row.put("verifiedChunks", count)
        }
        row.put("exchangeMs", now() - started)
        link.brokerMs()?.let { row.put("firstBrokerAckMs", it) }
    }

    private fun network(cm: ConnectivityManager): String {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "unknown"
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return when {
            wifi && !cellular -> "wifi"
            cellular && !wifi -> "cellular"
            else -> "unknown"
        }
    }

    private fun charge(context: Context): Int? {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) != 0) return null
        return context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 }
    }

    // No wake lock, network switch, screen control or traffic generation during the hold.
    // The charge counter is device-wide. Only report it when every sample was unplugged.
    private fun hold(context: Context, seconds: Int, changes: AtomicInteger, usable: () -> Boolean): JSONObject {
        val power = requireNotNull(context.getSystemService(PowerManager::class.java))
        val start = now()
        val before = changes.get()
        val initial = charge(context)
        var last = initial
        var stable = usable()
        var dark = !power.isInteractive
        var unplugged = initial != null
        var samples = 1
        val until = start + seconds * 1000L
        while (now() < until) {
            Thread.sleep((until - now()).coerceIn(1L, 5_000L))
            last = charge(context)
            unplugged = unplugged && last != null
            stable = stable && usable()
            dark = dark && !power.isInteractive
            samples++
        }
        return JSONObject().put("requestedSeconds", seconds).put("elapsedMs", now() - start)
            .put("samples", samples).put("screenOffAtSamples", dark)
            .put("stableNetwork", stable && changes.get() == before)
            .apply { if (unplugged && initial != null) put("deviceChargeDeltaUah", initial - requireNotNull(last)) }
    }

    @Test fun matchedSyntheticFrames() {
        val args = InstrumentationRegistry.getArguments()
        val path = args.getString("voice_lab")
        assumeTrue(path == "mqtt" || path == "tailscale")
        require(args.getString("lab_expected") == Build.MODEL)
        fun parameter(name: String) = requireNotNull(args.getString("lab_$name"))
        val host = parameter("host")
        require(Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,251}").matches(host))
        val port = parameter("port").toInt().also { require(it in 1..65535) }
        val key = parameter("key").also { require(it.matches(Regex("[a-f0-9]{64}"))) }
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val rounds = parameter("rounds").toInt()
        val number = parameter("cases").toInt()
        require(number == 2 && rounds in 1..20 || number == 6 && rounds in 1..3)
        val idle = args.getString("lab_idle")?.toInt() ?: 0
        require(idle == 0 || number == 2 && rounds >= 2 && idle in 60..300)
        val expected = parameter("network")
        require(expected == "wifi" || expected == "cellular")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun usable() = network(cm) == expected && (path != "tailscale" ||
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        check(usable()) { "Underlying network or tunnel unconfirmed" }
        val changes = AtomicInteger()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) { changes.incrementAndGet() }
            override fun onAvailable(network: Network) { changes.incrementAndGet() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!usable()) changes.incrementAndGet()
            }
        }
        cm.registerDefaultNetworkCallback(callback)
        val deadline = now() + 840_000L + idle * 1000L
        var link: Link? = null
        var failedAt: Long? = null
        try {
            Thread.sleep(400)
            for (trial in 1..rounds) for (case in 0 until number) {
                check(now() < deadline)
                val hold = if (trial == 2 && case == 0 && idle != 0) {
                    check(link != null) { "No connection available for idle sampling" }
                    hold(app, idle, changes, ::usable)
                } else null
                val started = now()
                val before = changes.get()
                val initial = charge(app)
                val row = JSONObject().put("trial", trial).put("case", cases[case]).put("network", expected)
                    .put("bytes", sizes[case]).put("ok", false).put("warm", link != null)
                    .put("version", BuildConfig.VERSION_NAME)
                if (hold != null) row.put("idle", hold)
                try {
                    check(usable())
                    if (link == null) {
                        link = if (path == "mqtt") Broker(host, port, key) else Tunnel(host, port)
                        link.open()
                        row.put("connectMs", now() - started)
                    }
                    exchange(requireNotNull(link), trial, case, row)
                    check(changes.get() == before && usable())
                    failedAt?.let { row.put("observedRecoveryMs", now() - it) }
                    failedAt = null
                    row.put("ok", true)
                } catch (error: Exception) {
                    row.put("failure", error.javaClass.simpleName)
                    if (failedAt == null) failedAt = now()
                    link?.close()
                    link = null
                }
                val after = charge(app)
                if (initial != null && after != null) row.put("deviceChargeDeltaUah", initial - after)
                row.put("networkEvents", changes.get() - before)
                row.put("totalMs", now() - started)
                inst.sendStatus(2, Bundle().apply { putString("voice_lab", row.toString()) })
                Thread.sleep(800)
            }
        } finally {
            cm.unregisterNetworkCallback(callback)
            link?.close()
            key.fill(0)
        }
    }
}

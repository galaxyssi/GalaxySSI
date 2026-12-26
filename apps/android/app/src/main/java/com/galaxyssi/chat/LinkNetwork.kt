package com.galaxyssi.chat

import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.internal.NetworkModule
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence

/** Per-socket only. Android still selects the network, DNS and any required VPN. */
internal object LinkNetwork {
    fun open() = Socket(Proxy.NO_PROXY)

    fun interfaceName(socket: Socket): String? = runCatching {
        NetworkInterface.getByInetAddress(socket.localAddress)?.name
    }.getOrNull()
}

internal class LinkMqttClient(private val endpoint: MqttBrokerCatalog.Endpoint) :
    MqttAsyncClient(endpoint.serverUri, UUID.randomUUID().toString().replace("-", "").take(22), MemoryPersistence()) {
    @Volatile var adapter: String? = null
        private set

    // Paho's default TLS module creates an unconnected socket with the process proxy policy.
    override fun createNetworkModules(serverURI: String, options: MqttConnectOptions): Array<NetworkModule> {
        require(serverURI == endpoint.serverUri && options.isHttpsHostnameVerificationEnabled)
        return arrayOf(LinkTlsModule(endpoint, options.connectionTimeout * 1000) { adapter = it })
    }
}

internal class LinkTlsModule(
    private val endpoint: MqttBrokerCatalog.Endpoint,
    private val timeoutMs: Int,
    private val onConnected: (String?) -> Unit
) : NetworkModule {
    private val active = java.util.concurrent.atomic.AtomicReference<Socket?>()

    override fun getServerURI() = endpoint.serverUri
    override fun start() {
        val raw = LinkNetwork.open()
        if (!active.compareAndSet(null, raw)) {
            raw.close()
            throw IOException("Link already started")
        }
        try {
            raw.connect(InetSocketAddress(endpoint.host, endpoint.tlsPort), timeoutMs)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, endpoint.host, endpoint.tlsPort, true) as SSLSocket
            if (!active.compareAndSet(raw, tls)) {
                tls.close()
                throw IOException("Link stopped during connect")
            }
            tls.soTimeout = timeoutMs
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            tls.soTimeout = 1000
            onConnected(LinkNetwork.interfaceName(tls))
        } catch (error: Exception) {
            runCatching { stop() }
            throw error
        }
    }

    private fun tls() = active.get() as? SSLSocket ?: throw IOException("Link not connected")
    override fun getInputStream() = tls().inputStream
    override fun getOutputStream() = tls().outputStream
    override fun stop() { active.getAndSet(null)?.close() }
}

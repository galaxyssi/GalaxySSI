package com.galaxyssi.chat

import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class LinkNetworkTest {
    @Test fun directSocketsKeepTlsAndNeverConsultJvmProxySelector() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val previous = ProxySelector.getDefault()
        val selections = AtomicInteger()
        val spy = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                if (uri.scheme == "socket") selections.incrementAndGet()
                return listOf(Proxy.NO_PROXY)
            }
            override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
        }
        ServerSocket(0, 4, loopback).use { server ->
            server.soTimeout = 6000
            val endpoint = MqttBrokerCatalog.Endpoint("127.0.0.1", server.localPort)
            val client = LinkMqttClient(endpoint)
            try {
                ProxySelector.setDefault(spy)
                LinkNetwork.open().use { raw ->
                    raw.connect(InetSocketAddress(loopback, server.localPort), 3000)
                    server.accept().use { assertTrue(raw.isConnected) }
                }
                val token = client.connect(MqttConnectOptions().apply {
                    connectionTimeout = 3
                    isHttpsHostnameVerificationEnabled = true
                    isAutomaticReconnect = false
                })
                server.accept().use { inbound ->
                    inbound.soTimeout = 5000
                    // TLS handshake record, not a plaintext MQTT CONNECT or SOCKS request.
                    assertEquals(0x16, inbound.getInputStream().read())
                }
                assertTrue(runCatching { token.waitForCompletion(6000) }.isFailure)
                assertFalse(client.isConnected)
                assertEquals(0, selections.get())
            } finally {
                ProxySelector.setDefault(previous)
                client.close(true)
            }
        }
    }
}

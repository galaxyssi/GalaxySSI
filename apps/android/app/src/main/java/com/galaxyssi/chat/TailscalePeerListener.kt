package com.galaxyssi.chat

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore

/** Bind only the active VPN address, never the Wi-Fi or wildcard interface. */
internal class TailscalePeerListener(
    private val address: () -> String?,
    private val accept: (Socket, String) -> Unit
) : AutoCloseable {
    private val slots = Semaphore(8)
    @Volatile private var listener: ServerSocket? = null
    val boundAddress: String? get() = listener?.inetAddress?.hostAddress

    @Synchronized fun refresh(enabled: Boolean) {
        val local = if (enabled) runCatching(address).getOrNull()?.takeIf { TailscaleLink.valid(it) } else null
        if (boundAddress == local) return
        close()
        if (local == null) return
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(local, TailscaleLink.PORT), 8)
            listener = server
        } catch (_: Exception) {
            server.close()
            return
        }
        Thread({
            try {
                while (listener === server) {
                    val socket = server.accept()
                    if (listener !== server || !TailscaleLink.valid(socket.inetAddress.hostAddress.orEmpty()) ||
                        !slots.tryAcquire()) {
                        socket.close()
                        continue
                    }
                    Thread({
                        try { socket.use { if (listener === server) accept(it, local) } }
                        catch (_: Exception) { /* Invalid pairing or disconnected peer. */ }
                        finally { slots.release() }
                    }, "tail-peer").apply { isDaemon = true; start() }
                }
            } catch (_: java.io.IOException) {
                // Closing the VPN or switching networks also wakes accept().
            } finally {
                synchronized(this) { if (listener === server) close() }
            }
        }, "tail-listen").apply { isDaemon = true; start() }
    }

    @Synchronized override fun close() {
        val previous = listener
        listener = null
        previous?.close()
    }
}

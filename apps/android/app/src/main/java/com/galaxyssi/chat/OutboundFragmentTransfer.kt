package com.galaxyssi.chat

import android.os.SystemClock
import com.galaxyssi.chat.metrics.AgentTransportTiming

internal data class PendingPairingClaim(
    val desktopId: String,
    val clientRouteId: String,
    val localFingerprint: String,
    val remoteFingerprint: String,
    val topic: String,
    val wirePayload: String,
    val queuedAtMillis: Long
) {
    fun matches(link: GalaxySSILinkProtocol.ServerLink?, currentIdentity: String): Boolean =
        link != null && !link.paired && desktopId == link.desktopId &&
            clientRouteId == link.routes.clientRouteId &&
            currentIdentity == localFingerprint && link.routes.localFingerprint == localFingerprint &&
            link.desktopFingerprint == remoteFingerprint && link.routes.remoteFingerprint == remoteFingerprint
}

internal data class OutboundFragmentTransfer(
    val key: String,
    val durableMessageId: String?,
    val topic: String,
    val packets: List<String>,
    val purpose: String,
    val brokerAckTimeoutMillis: Long,
    val timing: AgentTransportTiming.Attempt? = null,
    val queuedAtElapsedMillis: Long = SystemClock.elapsedRealtime(),
    var nextPacketIndex: Int = 0,
    var outstanding: Int = 0,
    var failed: Boolean = false,
    val publications: List<MqttPoolTransport.Publication> = emptyList()
)

package com.galaxyssi.chat

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/** Refresh capabilities only for a paired, ready route. A failed publish releases its own throttle slot. */
internal class DesktopConnectorRequests(
    private val retryHandler: Handler,
    private val client: () -> MqttPoolTransport?,
    private val ready: (String) -> Boolean,
    private val publish: (MqttPoolTransport, String, String) -> Boolean
) {
    private val connectorRefresh = ConnectorRefreshWindow()

    fun request(
        context: Context,
        forceCapabilityManifest: Boolean = false,
        targetDesktopId: String? = null,
        bypassThrottle: Boolean = false
    ) {
        val mqtt = client() ?: return
        if (!mqtt.isConnected) return
        val eligibleLinks = GalaxySSILinkProtocol.allServerLinks(context)
            .filter { link ->
                link.paired &&
                    ready(link.routes.control) &&
                    GalaxySSICrypto.hasDesktopSession(context, link.desktopId) &&
                    (targetDesktopId == null || link.desktopId == targetDesktopId)
            }
        if (eligibleLinks.isEmpty()) return
        val now = System.currentTimeMillis()
        eligibleLinks.forEach { link ->
            if (!ready(link.routes.control)) return@forEach
            val route = link.routes.clientRouteId
            val requestManifest = forceCapabilityManifest ||
                GalaxySSILinkProtocol.needsCapabilityManifest(link) ||
                DesktopToolCapabilityStore.missing(context, link) ||
                AndroidCollaborationRemoteEvidence.needsManifest(context, link.desktopId, route)
            val started = SystemClock.elapsedRealtime()
            if (!connectorRefresh.begin(route, started, requestManifest, forceCapabilityManifest, bypassThrottle)) return@forEach
            var published = false
            try {
                val payload = JSONObject()
                    .put("type", "connector_status_request")
                    .put("contact_id", "system")
                    .put("desktop_id", link.desktopId)
                    .put("capability_manifest_version", link.capabilityManifestVersion)
                    .put("request_capability_manifest", requestManifest)
                    .put("request_native_tools_v1", true)
                    .put("request_blob_configuration", true)
                    .put("time", now)
                val envelope = GalaxySSILinkProtocol.makeEnvelope(
                    payload,
                    GalaxySSICrypto.localGalaxySSIId(),
                    link.desktopId
                )
                val encrypted = GalaxySSICrypto.encryptPayloadForDesktop(link.desktopId, envelope)
                    ?: return@forEach
                published = publish(mqtt, link.routes.control, encrypted.toString())
                if (published) {
                    Log.i("GalaxySSILink", "Requested connector status desktop=${link.desktopId.takeLast(8)}")
                }
            } finally {
                if (!published) connectorRefresh.failed(route, started)
            }
        }
    }

    fun refreshManifest(context: Context?, force: Boolean): Boolean {
        context ?: return false
        val mqtt = client() ?: return false
        if (!mqtt.isConnected) return false
        if (!force && GalaxySSILinkProtocol.allServerLinks(context).none {
                it.paired && GalaxySSILinkProtocol.needsCapabilityManifest(it)
            }
        ) return false
        retryHandler.post {
            request(context, forceCapabilityManifest = force)
        }
        return true
    }
}

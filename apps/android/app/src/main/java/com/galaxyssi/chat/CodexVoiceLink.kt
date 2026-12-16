package com.galaxyssi.chat

import android.content.Context
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Transient paired signalling, including receipts for text displayed in this call. */
internal class CodexVoiceLink(
    private val desktop: String,
    private val route: String,
    private val onEvent: (JSONObject) -> Unit
) {
    private val id = UUID.randomUUID().toString().replace("-", "")
    private var offered = false

    fun offer(sdp: String, meeting: Boolean = false): Boolean {
        if (offered || !sdp.startsWith("v=0") || sdp.length > 32000 || !active.compareAndSet(null, this)) return false
        offered = true
        send("start", sdp, meeting)
        return true
    }

    fun heartbeat() = send("alive")

    fun displayed(token: String) = send("displayed", displayId = token)

    fun close() {
        if (active.compareAndSet(this, null)) send("stop")
    }

    private fun send(op: String, sdp: String? = null, meeting: Boolean = false, displayId: String? = null) {
        sender.execute {
            if (op != "stop" && active.get() !== this) return@execute
            val sent = runCatching {
                val data = JSONObject().put("type", "codex_voice").put("session_id", id).put("op", op)
                    .put("client_route_id", route)
                if (sdp != null) data.put("sdp", sdp)
                if (meeting) data.put("mode", "meeting")
                if (op == "start" && !meeting) data.put("display_text", true)
                if (displayId != null) data.put("display_id", displayId)
                GalaxySSIMqttClient.publishDesktopControlPayload(desktop, data, durable = false,
                    clientRouteId = route, transient = true)
            }.getOrDefault(false)
            if (!sent && op == "start" && active.get() === this)
                onEvent(JSONObject().put("op", "error").put("reason", "offline"))
        }
    }

    companion object {
        private val sender = Executors.newSingleThreadExecutor()
        private val active = AtomicReference<CodexVoiceLink?>()

        fun receive(context: Context, desktop: String, payload: JSONObject) {
            val link = active.get() ?: return
            if (link.desktop != desktop || payload.optString("session_id") != link.id) return
            if (GalaxySSILinkProtocol.serverLink(context, desktop, link.route)?.paired == true) link.onEvent(payload)
        }

        fun resolve(context: Context, conversation: String, onEvent: (JSONObject) -> Unit): CodexVoiceLink? {
            val registry = AppStoreAgentConnectorRegistry(context)
            val contacts = AgentConnectorContactSnapshot.from(AppStore.contacts(context))
            val preferred = AgentModelSelectionSettings.selection(context, conversation).targetId
            val blocked = EncryptedAgentDataDisclosureStore(context).blockedDestinationIds()
            return registry.availableTargets().filter { candidate ->
                candidate.kind == AgentConnectorKind.AGENT && (candidate.id == "codex" || candidate.id.endsWith(":codex")) &&
                    (!preferred.endsWith(":codex") || candidate.id == preferred)
            }.firstNotNullOfOrNull { candidate ->
                val contact = contacts.preferredMatchingContactId(candidate.id) { id ->
                    id !in blocked && AppStore.usesPcConnectorTunnel(context, id) &&
                        AppStore.agentIdForContact(context, id) == "codex" && registry.contactReady(id, contacts)
                } ?: return@firstNotNullOfOrNull null
                val desktop = AppStore.desktopIdForContact(context, contact)
                val link = GalaxySSILinkProtocol.serverLink(context, desktop)?.takeIf { it.paired }
                    ?: return@firstNotNullOfOrNull null
                CodexVoiceLink(desktop, link.routes.clientRouteId, onEvent)
            }
        }
    }
}

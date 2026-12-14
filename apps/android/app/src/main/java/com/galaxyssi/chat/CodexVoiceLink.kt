package com.galaxyssi.chat

import android.content.Context
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Transient paired signalling, including receipts for text displayed in this call. */
internal class CodexVoiceLink(
    val desktop: String,
    val route: String,
    val contact: String,
    val label: String,
    private val language: String,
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

    fun taskStatus(token: String, status: String) = send("task_progress", task = token to status)

    fun paired(context: Context): Boolean = active.get() === this &&
        GalaxySSILinkProtocol.serverLink(context, desktop, route)?.let {
            it.paired && it.routes.clientRouteId == route && GalaxySSILinkProtocol.isCryptographicallyReady(context, it)
        } == true

    fun close() {
        if (active.compareAndSet(this, null)) send("stop")
    }

    private fun send(op: String, sdp: String? = null, meeting: Boolean = false, displayId: String? = null,
                     task: Pair<String, String>? = null) {
        sender.execute {
            if (op != "stop" && active.get() !== this) return@execute
            val sent = runCatching {
                val data = JSONObject().put("type", "codex_voice").put("session_id", id).put("op", op)
                    .put("client_route_id", route)
                if (sdp != null) data.put("sdp", sdp)
                if (meeting) data.put("mode", "meeting")
                if (op == "start" && !meeting) data.put("display_text", true)
                    .put("agent_tasks", true).put("language", language)
                task?.let { data.put("proposal_id", it.first).put("status", it.second) }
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

        fun candidates(context: Context, conversation: String, onEvent: (JSONObject) -> Unit): List<CodexVoiceLink> {
            val registry = AppStoreAgentConnectorRegistry(context)
            val contacts = AgentConnectorContactSnapshot.from(AppStore.contacts(context))
            val preferred = AgentModelSelectionSettings.selection(context, conversation).targetId
            val blocked = EncryptedAgentDataDisclosureStore(context).blockedDestinationIds()
            return registry.availableTargets().filter { candidate ->
                candidate.kind == AgentConnectorKind.AGENT && (candidate.id == "codex" || candidate.id.endsWith(":codex")) &&
                    (!preferred.endsWith(":codex") || candidate.id == preferred)
            }.flatMap { candidate -> contacts.matchingContactIds(candidate.id) }.distinct().mapNotNull { contact ->
                if (contact in blocked || !AppStore.usesPcConnectorTunnel(context, contact) ||
                    AppStore.agentIdForContact(context, contact) != "codex" || !registry.contactReady(contact, contacts))
                    return@mapNotNull null
                val desktop = AppStore.desktopIdForContact(context, contact)
                val link = GalaxySSILinkProtocol.serverLink(context, desktop)?.takeIf { it.paired }
                    ?: return@mapNotNull null
                val name = contacts.contactById(contact)?.optString("desktop_name").orEmpty().ifBlank { "Desktop" }
                CodexVoiceLink(desktop, link.routes.clientRouteId, contact, name.take(60) + " · " + desktop.takeLast(6),
                    context.resources.configuration.locales[0].language, onEvent)
            }.distinctBy { it.desktop }
        }
    }
}

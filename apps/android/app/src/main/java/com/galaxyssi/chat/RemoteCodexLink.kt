package com.galaxyssi.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Each browser instance owns a fresh session, even when two phones view the same thread. */
internal class RemoteCodexLink(
    private val target: CodexVoiceLink.Companion.PairedTarget,
    private val onEvent: (JSONObject) -> Unit
) : AutoCloseable {
    private val session = id()

    init { sessions[session] = this }

    private fun paired(context: Context): Boolean {
        val link = GalaxySSILinkProtocol.serverLink(context, target.desktop, target.route) ?: return false
        return link.paired && link.fullDesktopExecutor && link.routes.clientRouteId == target.route &&
            target.fingerprint.isNotBlank() && link.desktopFingerprint == target.fingerprint
    }

    fun send(fields: JSONObject): String {
        val request = id()
        fields.put("type", "codex_remote").put("client_route_id", target.route)
            .put("session_id", session).put("request_id", request)
        sender.execute {
            if (sessions[session] !== this) return@execute
            val sent = runCatching {
                val context = GalaxySSIMqttClient.applicationContext() ?: return@runCatching false
                paired(context) && CodexVoiceLink.pairedTargets(context, "").contains(target) &&
                    GalaxySSIMqttClient.publishDesktopControlPayload(target.desktop, fields, durable = false,
                        clientRouteId = target.route, transient = true)
            }.getOrDefault(false)
            if (!sent) deliver(JSONObject().put("op", "error").put("request_id", request)
                .put("thread", fields.optString("thread")).put("code", "offline"))
        }
        return request
    }

    private fun deliver(payload: JSONObject) {
        main.post { if (sessions[session] === this) onEvent(payload) }
    }

    override fun close() { sessions.remove(session) }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val sessions = ConcurrentHashMap<String, RemoteCodexLink>()
        private val sender = Executors.newSingleThreadExecutor()
        private fun id() = UUID.randomUUID().toString().replace("-", "")

        fun receive(context: Context, desktop: String, payload: JSONObject) {
            val link = sessions[payload.optString("session_id")] ?: return
            if (desktop == link.target.desktop && payload.optString("client_route_id") == link.target.route &&
                link.paired(context)) link.deliver(payload)
        }
    }
}

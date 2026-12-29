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

        fun connectorStatus(context: Context, link: GalaxySSILinkProtocol.ServerLink, payload: JSONObject) {
            if (link.fullDesktopExecutor && payload.opt("codex_notices_v1") == true) {
                notifications(context, link.desktopId, link.routes.clientRouteId)
            }
        }

        private fun notifications(context: Context, desktop: String, route: String, event: JSONObject? = null) {
            val app = context.applicationContext
            sender.execute {
                runCatching {
                    val target = CodexVoiceLink.pairedTargets(app, "").singleOrNull {
                        it.fullExecutor && it.desktop == desktop && it.route == route
                    } ?: return@execute
                    val fields = JSONObject().put("type", "codex_remote").put("client_route_id", route)
                    if (event == null) {
                        fields.put("op", "watch").put("notify_preview_v1", true)
                    } else {
                        val ack = RemoteCodexNotices.receive(app, target, event) ?: return@execute
                        fields.put("op", "notice_ack").put("event_id", ack)
                    }
                    GalaxySSIMqttClient.publishDesktopControlPayload(desktop, fields, durable = false,
                        clientRouteId = route, transient = true)
                }.onFailure { android.util.Log.w("GalaxySSICodex", "Notification deferred: " + it.javaClass.simpleName) }
            }
        }

        fun receive(context: Context, desktop: String, payload: JSONObject) {
            if (payload.optString("op") == "notice")
                return notifications(context, desktop, payload.optString("client_route_id"), payload)
            val link = sessions[payload.optString("session_id")] ?: return
            if (desktop == link.target.desktop && payload.optString("client_route_id") == link.target.route &&
                link.paired(context)) link.deliver(payload)
        }
    }
}

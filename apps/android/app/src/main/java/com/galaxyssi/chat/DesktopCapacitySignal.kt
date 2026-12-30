package com.galaxyssi.chat

import android.content.Context
import org.json.JSONObject

internal object DesktopConnectorPresence {
    fun consumed(context: Context, link: GalaxySSILinkProtocol.ServerLink, payload: JSONObject): Boolean {
        if (payload.optString("type") != "connector_status") return false
        if (payload.optString("desktop_id") != link.desktopId) return true
        payload.optJSONObject("desktop_capacity_v1")?.let { DesktopCapacitySignal.record(context, link, it) }
        if (payload.optString("reason") == "capacity_heartbeat" && !payload.has("connector_agents")) return true
        DesktopToolCapabilityStore.updateStatus(context, link, payload)
        VoiceInlineInput.connectorStatus(link.routes.clientRouteId, payload)
        RemoteCodexLink.connectorStatus(context, link, payload)
        return false
    }

    fun updateRoster(context: Context, link: GalaxySSILinkProtocol.ServerLink, payload: JSONObject) {
        val roster = payload.optJSONArray("connector_agents") ?: return
        val scoped = MultiDesktopAgents.scope(roster, link.desktopId, link.desktopName, link.desktopFingerprint)
        payload.put("connector_agents", scoped)
        AppStore.updateConnectorAgentStatuses(context, scoped)
    }
}

/** One small authenticated sample per pairing, independent of the large agent catalog. */
internal data class DesktopCapacitySignal(
    val measured: Long, val interval: Long, val active: Int, val pending: Int, val slots: Int
) {
    fun expired(now: Long): Boolean = now - measured !in -60_000L..maxOf(120_000L, interval * 3)
    val full: Boolean get() = active >= slots || pending > 0
    val percent: Int get() = if (full) 100 else ((active * 100L + slots - 1) / slots).toInt()

    companion object {
        private const val STORE = "desktop_capacity_v1"
        private fun key(link: GalaxySSILinkProtocol.ServerLink) =
            "${link.desktopId}:${link.routes.clientRouteId}"

        fun parse(value: JSONObject): DesktopCapacitySignal? {
            val report = DesktopCapacitySignal(value.optLong("measured_at"),
                value.optLong("interval_seconds").coerceIn(1, 3600) * 1000,
                value.optInt("active", -1), value.optInt("pending", -1), value.optInt("slots", -1))
            return report.takeIf { it.measured > 0 && it.active >= 0 && it.pending >= 0 && it.slots >= 0 }
        }

        fun read(context: Context, link: GalaxySSILinkProtocol.ServerLink): DesktopCapacitySignal? {
            val raw = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(key(link), null) ?: return null
            return runCatching { parse(JSONObject(raw)) }.getOrNull()
        }

        @Synchronized
        fun record(context: Context, link: GalaxySSILinkProtocol.ServerLink, value: JSONObject) {
            val sample = parse(value) ?: return
            val now = System.currentTimeMillis()
            val last = read(context, link)
            if (sample.expired(now) || (last != null && !last.expired(now) && last.measured >= sample.measured)) return
            val compact = JSONObject().put("measured_at", sample.measured).put("interval_seconds", sample.interval / 1000)
                .put("active", sample.active).put("pending", sample.pending).put("slots", sample.slots)
            context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().putString(key(link), compact.toString()).apply()
        }
    }
}

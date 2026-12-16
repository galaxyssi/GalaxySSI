package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Discovery only. A status update cannot grant executor access or replace the full manifest. */
internal object DesktopToolIndex {
    private const val CONTRACT = "galaxyssi.desktop-native-tools/1.2"

    fun fromStatus(payload: JSONObject, link: GalaxySSILinkProtocol.ServerLink): JSONObject? {
        if (!link.paired || payload.opt("type") != "connector_status" ||
            payload.opt("desktop_id") != link.desktopId ||
            link.desktopFingerprint.isBlank() || payload.opt("desktop_fingerprint") != link.desktopFingerprint
        ) return null
        val native = payload.optJSONObject("native_tools_v1") ?: return null
        if (native.opt("client_route_id") != link.routes.clientRouteId ||
            native.opt("contract_version") != CONTRACT || native.opt("tool_version") != AgentDesktopRemoteNativeTools.VERSION ||
            native.optLong("generated_at") <= 0L) return null
        val available = native.optJSONArray("ids") ?: return null
        if (available.length() > 256) return null
        val ids = JSONArray()
        if (link.fullDesktopExecutor) {
            for (i in 0 until available.length()) {
                val id = available.opt(i) as? String ?: return null
                if (id in AgentDesktopRemoteNativeTools.toolIds || id == DesktopInboxSchedule.TOOL ||
                    id == VoiceProjectTask.TOOL) ids.put(id)
            }
        }
        return entry(link, native, ids, "status")
    }

    fun entry(link: GalaxySSILinkProtocol.ServerLink, native: JSONObject, tools: JSONArray, source: String) =
        JSONObject()
            .put("desktop_id", link.desktopId)
            .put("desktop_name", link.desktopName)
            .put("client_route_id", link.routes.clientRouteId)
            .put("contract_version", native.optString("contract_version"))
            .put("checked_tool_version", AgentDesktopRemoteNativeTools.VERSION)
            .put("receipt_lookup_v1", link.fullDesktopExecutor && native.opt("receipt_lookup_v1") == true)
            .put("desktop_fingerprint", link.desktopFingerprint)
            .put("generated_at", native.optLong("generated_at"))
            .put("source", source)
            .put("updated_at", System.currentTimeMillis())
            .put("tools", if (link.fullDesktopExecutor) tools else JSONArray())

    fun canRecover(entry: JSONObject?, link: GalaxySSILinkProtocol.ServerLink, tool: String): Boolean =
        link.paired && link.fullDesktopExecutor && link.desktopFingerprint.isNotBlank() &&
            entry != null && entry.opt("desktop_id") == link.desktopId && entry.opt("desktop_fingerprint") == link.desktopFingerprint &&
            entry.opt("receipt_lookup_v1") == true && tools(entry, link.routes.clientRouteId)?.contains(tool) == true

    fun accepts(previous: JSONObject?, incoming: JSONObject): Boolean {
        if (previous == null || previous.opt("client_route_id") != incoming.opt("client_route_id")) return true
        val order = incoming.optLong("generated_at").compareTo(previous.optLong("generated_at"))
        return order > 0 || (order == 0 && (incoming.opt("source") == "manifest" || previous.opt("source") != "manifest"))
    }

    fun tools(entry: JSONObject?, route: String): Set<String>? {
        if (route.isBlank() || entry == null || entry.opt("client_route_id") != route ||
            entry.opt("checked_tool_version") != AgentDesktopRemoteNativeTools.VERSION) return null
        val ids = entry.optJSONArray("tools") ?: return null
        return (0 until ids.length()).mapNotNullTo(mutableSetOf()) { ids.opt(it) as? String }
    }
}

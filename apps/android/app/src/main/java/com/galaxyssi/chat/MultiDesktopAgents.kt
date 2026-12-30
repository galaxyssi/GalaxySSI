package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

data class DesktopAgentEndpoint(
    val desktopId: String,
    val name: String,
    val active: Int,
    val capacity: Int,
    val fresh: Boolean,
    val machineLoad: Int = 0
)

internal object MultiDesktopAgents {
    fun labels(names: Map<String, String>): Map<String, String> {
        val duplicates = names.values.groupingBy { it.trim().lowercase() }.eachCount()
        return names.mapValues { (id, name) ->
            if (duplicates.getValue(name.trim().lowercase()) == 1) name
            else "$name · ${id.removePrefix("desktop_").takeLast(6)}"
        }
    }

    // A short agent id in a QR or a heartbeat belongs to its authenticated sender,
    // never to the most recently paired computer.
    fun scope(roster: JSONArray, desktopId: String, name: String, fingerprint: String): JSONArray {
        val result = JSONArray()
        for (i in 0 until roster.length()) {
            val entry = roster.optJSONObject(i) ?: continue
            val raw = entry.optString("id")
            val agent = entry.optString("agent_id").ifBlank {
                entry.optString("mobile_contact_id").ifBlank { raw }.removePrefix("$desktopId:")
            }
            if (agent.isBlank() || ':' in agent || (':' in raw && raw != "$desktopId:$agent")) continue
            if (entry.optString("desktop_id").ifBlank { desktopId } != desktopId) continue
            if (!entry.optString("desktop_fingerprint").ifBlank { fingerprint }.equals(fingerprint, true)) continue
            result.put(JSONObject(entry.toString())
                .put("id", "$desktopId:$agent").put("agent_id", agent)
                .put("desktop_id", desktopId).put("desktop_fingerprint", fingerprint)
                .put("desktop_name", entry.optString("desktop_name").ifBlank { name }))
        }
        return result
    }

    fun family(id: String) = when (val agent = id.substringAfterLast(':')) {
        "claude-code" -> "claude"
        else -> agent
    }

    fun concrete(targets: List<AgentCallableTarget>): List<AgentCallableTarget> {
        val scoped = targets.filter { it.kind == AgentConnectorKind.AGENT && ':' in it.id }
            .mapTo(hashSetOf()) { family(it.id) }
        return targets.filter { it.kind != AgentConnectorKind.AGENT || ':' in it.id || family(it.id) !in scoped }
    }

    fun autoTargets(targets: List<AgentCallableTarget>) = concrete(targets).filter { target ->
        target.desktop?.let { it.active < it.capacity && it.machineLoad < 100 } ?: true
    }

    fun preferred(targets: List<AgentCallableTarget>, remembered: String): AgentCallableTarget? {
        val available = autoTargets(targets).filter {
            it.status == AgentConnectorStatus.AVAILABLE && it.kind != AgentConnectorKind.DEVICE
        }
        val previous = available.firstOrNull { it.id == remembered }
        return available.filter { it.desktop != null &&
            it.capabilities.any { capability -> capability == AgentCapability.CHAT ||
                capability == AgentCapability.REASONING || capability == AgentCapability.RESEARCH } }
            .minWithOrNull(compareBy<AgentCallableTarget> { it.desktop?.fresh != true }
                .thenBy { it.desktop!!.machineLoad }
                .thenBy { it.desktop!!.active }
                .thenBy { it.id != remembered }
                .thenBy { family(it.id) != "codex" }
                .thenBy { it.id })
            ?: previous
    }
}

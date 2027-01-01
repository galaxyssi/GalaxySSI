package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MultiDesktopAgentsTest {
    private fun target(pc: String, agent: String = "codex", active: Int = 0, fresh: Boolean = true) =
        AgentCallableTarget("$pc:$agent", "$agent · Lab", AgentConnectorKind.AGENT,
            AgentConnectorStatus.AVAILABLE, listOf(AgentCapability.CHAT, AgentCapability.CODE),
            failureDomain = pc, desktop = DesktopAgentEndpoint(pc, "Lab", active, 2, fresh))

    @Test fun shortIdsAreScopedBySenderAndWrongDesktopCannotReplaceRoster() {
        val roster = JSONArray().put(JSONObject().put("id", "codex"))
            .put(JSONObject().put("id", "desktop_a:claude").put("desktop_id", "desktop_a"))
            .put(JSONObject().put("id", "grok").put("desktop_fingerprint", "not-a"))
        val a = MultiDesktopAgents.scope(roster, "desktop_a", "Lab", "fingerprint-a")
        val b = MultiDesktopAgents.scope(roster, "desktop_b", "Lab", "fingerprint-b")
        assertEquals(2, a.length())
        assertEquals(1, b.length())
        assertEquals("desktop_a:codex", a.getJSONObject(0).getString("id"))
        assertEquals("desktop_b:codex", b.getJSONObject(0).getString("id"))
        assertEquals("codex", roster.getJSONObject(0).getString("id"))
        val contacts = AgentConnectorContactSnapshot.from(a.put(b.getJSONObject(0)))
        assertNull(contacts.preferredMatchingContactId("desktop_a:codex") { it == "desktop_b:codex" })
        assertEquals("desktop_b:codex", contacts.preferredMatchingContactId("desktop_b:codex") { true })
    }

    @Test fun groupsKeepBothMachinesButDropGlobalAliases() {
        val a = target("desktop_a")
        val b = target("desktop_b")
        val claude = target("desktop_a", "claude")
        val grok = target("desktop_b", "grok")
        val agy = target("desktop_a", "antigravity")
        val rows = listOf(a.copy(id = "codex", desktop = null), b, a, grok, claude, agy,
            claude.copy(id = "claude-code", desktop = null))
        assertEquals(listOf(claude, a, agy, b, grok), AgentModelPickerPolicy.desktopTargets(rows, claude.id))
        val labels = MultiDesktopAgents.labels(mapOf("desktop_a" to "Lab", "desktop_b" to "Lab", "c" to "Studio"))
        assertNotEquals(labels["desktop_a"], labels["desktop_b"])
        assertEquals("Studio", labels["c"])
    }

    @Test fun autoUsesIdleFreshMachineAndRespectsHealthyAffinity() {
        val a = target("desktop_a")
        val b = target("desktop_b")
        assertEquals(b, AgentStableAutoRoutePolicy.displayedTarget(listOf(a, b), b.id))
        for (bad in listOf(a.copy(status = AgentConnectorStatus.DISCONNECTED),
                a.copy(status = AgentConnectorStatus.NEEDS_SETUP), target("desktop_a", active = 1),
                target("desktop_a", active = 2), target("desktop_a", fresh = false))) {
            assertEquals(b, AgentStableAutoRoutePolicy.displayedTarget(listOf(bad, b), a.id))
            assertEquals(bad, AgentModelSelectionPolicy.selectedTarget(
                AgentModelSelection(AgentModelSelectionMode.MANUAL, a.id), listOf(bad, b)))
        }
    }

    @Test fun heartbeatExpiresAndAFullComputerCannotBorrowAnIdleAgentSlot() {
        val frame = JSONObject().put("measured_at", 1000000L).put("interval_seconds", 60)
            .put("active", 2).put("pending", 0).put("slots", 4)
        val half = requireNotNull(DesktopCapacitySignal.parse(frame))
        assertEquals(50, half.percent)
        assertFalse(half.expired(1180000L))
        assertTrue(half.expired(1180001L))
        assertTrue(half.expired(900000L))
        assertTrue(half.copy(pending = 1).full)
        assertEquals(100, half.copy(slots = 0).percent)
        assertNull(DesktopCapacitySignal.parse(frame.put("active", -1)))
        val a = target("desktop_a")
        val loaded = a.copy(desktop = a.desktop!!.copy(machineLoad = half.percent))
        val b = target("desktop_b")
        assertEquals(b, MultiDesktopAgents.preferred(listOf(loaded, b), a.id))
        val full = a.copy(desktop = a.desktop!!.copy(machineLoad = 100))
        assertEquals(listOf(b), MultiDesktopAgents.autoTargets(listOf(full, b)))
        assertNull(AgentStableAutoRoutePolicy.displayedTarget(listOf(full), a.id))
        assertEquals(listOf(full), AgentModelPickerPolicy.desktopTargets(listOf(full), a.id))
    }

    @Test fun qualityEvidenceIsNotSharedAcrossComputers() {
        assertFalse(AgentQualityAwareRoutingPolicy.sameResource("desktop_a:codex", "desktop_b:codex"))
        assertFalse(AgentQualityAwareRoutingPolicy.sameResource("desktop_a:claude", "desktop_b:claude-code"))
        assertTrue(AgentQualityAwareRoutingPolicy.sameResource("target:desktop_a:claude", "desktop_a:claude-code"))
    }

    @Test fun fullEndpointCannotBeResurrectedByAliasAndHasIsolatedCapacity() {
        val a = target("desktop_a", active = 2)
        val cloud = AgentCallableTarget("cloud:chosen", "Cloud", AgentConnectorKind.MODEL,
            AgentConnectorStatus.AVAILABLE, listOf(AgentCapability.CHAT))
        val targets = listOf(a.copy(id = "codex", desktop = null), a, cloud)
        assertEquals(cloud, AgentStableAutoRoutePolicy.displayedTarget(targets, a.id))
        val resource = AgentResourceCatalog.buildTargets(listOf(a)).single()
        assertEquals("desktop_a", resource.failureDomain)
        assertEquals(2, resource.activeTasks)
        assertEquals(2, resource.maxParallelTasks)
    }
}

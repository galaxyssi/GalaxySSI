package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopToolIndexTest {
    private val route = "a".repeat(22)
    private val link = GalaxySSILinkProtocol.ServerLink(
        "desktop", "PC", "fingerprint", "desktop",
        GalaxySSILinkProtocol.Routes(route, "b".repeat(43), "phone", "fingerprint"), true,
        GalaxySSILinkProtocol.ACCESS_DESKTOP_EXECUTOR, setOf(GalaxySSILinkProtocol.SCOPE_DESKTOP_EXECUTOR)
    )
    private val read = AgentDesktopRemoteNativeTools.FILE_READ_TEXT
    private fun status(time: Long = 100L) = JSONObject().put("type", "connector_status")
        .put("desktop_id", "desktop").put("desktop_fingerprint", "fingerprint")
        .put("native_tools_v1", JSONObject().put("generated_at", time)
            .put("tool_version", AgentDesktopRemoteNativeTools.VERSION)
            .put("contract_version", "galaxyssi.desktop-native-tools/1.2")
            .put("client_route_id", route).put("ids", JSONArray().put(read).put("unknown.tool")))

    @Test fun receiptLookupRequiresOptInOnTheExactExecutorPair() {
        val source = status()
        assertFalse(DesktopToolIndex.canRecover(DesktopToolIndex.fromStatus(source, link), link, read))
        source.getJSONObject("native_tools_v1").put("receipt_lookup_v1", true)
        val index = requireNotNull(DesktopToolIndex.fromStatus(source, link))
        assertTrue(DesktopToolIndex.canRecover(index, link, read))
        assertFalse(DesktopToolIndex.canRecover(index, link, AgentDesktopRemoteNativeTools.FILE_WRITE_TEXT))
        assertFalse(DesktopToolIndex.canRecover(index, link.copy(paired = false), read))
        for (field in listOf("desktop_fingerprint", "client_route_id", "desktop_id", "checked_tool_version"))
            assertFalse(DesktopToolIndex.canRecover(JSONObject(index.toString()).put(field, "other"), link, read))
    }

    @Test fun onlyAdvertisedKnownIdsReachThePairedRoute() {
        val entry = DesktopToolIndex.fromStatus(status(), link)
        assertEquals(setOf(read), DesktopToolIndex.tools(entry, route))
        assertNull(DesktopToolIndex.tools(entry, "c".repeat(22)))
        assertNull(DesktopToolIndex.tools(entry?.put("checked_tool_version", "0"), route))
    }

    @Test fun discoveryCannotGrantARestrictedPhoneAccess() {
        val restricted = link.copy(accessScopes = emptySet())
        val entry = DesktopToolIndex.fromStatus(status(), restricted)
        assertEquals(emptySet<String>(), DesktopToolIndex.tools(entry, route))
        assertNull(DesktopToolIndex.fromStatus(status(), link.copy(paired = false)))
    }

    @Test fun rejectOtherRoutesPeersAndUnknownVersions() {
        assertNull(DesktopToolIndex.fromStatus(status().put("desktop_id", "another"), link))
        assertNull(DesktopToolIndex.fromStatus(status().put("desktop_fingerprint", "changed"), link))
        for (key in listOf("contract_version", "tool_version", "client_route_id", "ids", "generated_at")) {
            val payload = status()
            payload.getJSONObject("native_tools_v1").put(key, "invalid")
            assertNull(key, DesktopToolIndex.fromStatus(payload, link))
        }
    }

    @Test fun fullManifestWorksIndependentlyAndOutOfOrderUpdatesCannotRestoreTools() {
        assertNull(DesktopToolIndex.fromStatus(status().apply { remove("native_tools_v1") }, link))
        val full = DesktopToolIndex.entry(link, JSONObject().put("generated_at", 100L), JSONArray(), "manifest")
        assertTrue(DesktopToolIndex.accepts(null, full))
        assertEquals(emptySet<String>(), DesktopToolIndex.tools(full, route))
        val older = requireNotNull(DesktopToolIndex.fromStatus(status(99), link))
        val same = requireNotNull(DesktopToolIndex.fromStatus(status(), link))
        val newer = requireNotNull(DesktopToolIndex.fromStatus(status(101), link))
        assertFalse(DesktopToolIndex.accepts(full, older))
        assertFalse(DesktopToolIndex.accepts(full, same))
        assertTrue(DesktopToolIndex.accepts(same, full))
        assertTrue(DesktopToolIndex.accepts(full, newer))
        assertFalse(DesktopToolIndex.accepts(newer, full))
        assertTrue(DesktopToolIndex.accepts(newer.put("client_route_id", "old"), full))
    }
}

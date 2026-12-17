package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class DesktopConnectorRefreshTest {
    private val window = ConnectorRefreshWindow()

    @Test fun coldStartAndSimultaneousVoiceRequestShareOneManifest() {
        assertTrue(window.begin("A", 0, manifest = true, force = false, bypass = false))
        assertFalse(window.begin("A", 111, manifest = true, force = true, bypass = false))
        assertTrue(window.begin("B", 120, manifest = true, force = true, bypass = false))
        assertFalse(window.begin("A", 500, manifest = false, force = false, bypass = false))
        assertTrue(window.begin("A", 15_000, manifest = true, force = true, bypass = false))
    }

    @Test fun ordinaryPresenceDoesNotPreventFirstExplicitRefreshOrPairing() {
        assertTrue(window.begin("pc", 0, manifest = false, force = false, bypass = false))
        assertTrue(window.begin("pc", 5, manifest = true, force = true, bypass = false))
        assertTrue(window.begin("pc", 10, manifest = true, force = true, bypass = true))
        window.failed("pc", 5)
        assertFalse(window.begin("pc", 15, manifest = true, force = true, bypass = false))
        window.failed("pc", 10)
        assertTrue(window.begin("pc", 20, manifest = true, force = true, bypass = false))
    }
}

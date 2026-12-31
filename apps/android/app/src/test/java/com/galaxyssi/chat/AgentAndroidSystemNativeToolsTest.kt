package com.galaxyssi.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAndroidSystemNativeToolsTest {
    @Test
    fun catalogUsesUniqueStableNamespacedIds() {
        val ids = AgentAndroidSystemNativeTools.toolIds

        assertEquals(33, ids.size)
        assertTrue(AgentAndroidSystemNativeTools.QUICK_SETTINGS_OPEN in ids)
        assertTrue(ids.all { it.startsWith("galaxyssi.android.") })
        assertTrue(ids.none { it.contains(' ') })
    }

    @Test
    fun catalogCoversRequestedSystemDomains() {
        val ids = AgentAndroidSystemNativeTools.toolIds
        listOf(
            ".telephony.", ".sms.", ".contacts.", ".calendar.", ".wifi.",
            ".audio.", ".download.", ".biometric.", ".vpn.", ".device_policy."
        ).forEach { domain -> assertTrue("Missing $domain tools", ids.any { domain in it }) }
    }
}

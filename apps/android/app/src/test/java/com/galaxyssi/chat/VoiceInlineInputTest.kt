package com.galaxyssi.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInlineInputTest {
    @Test fun capabilityIsTemporaryAndRouteBound() {
        val route = "test-route"
        assertFalse(VoiceInlineInput.supported(route, 1L))
        VoiceInlineInput.status(route, true, 10L)
        assertTrue(VoiceInlineInput.supported(route, 20L))
        assertFalse(VoiceInlineInput.supported("other-route", 20L))
        assertFalse(VoiceInlineInput.supported(route, 600010L))
        VoiceInlineInput.status(route, false, 30L)
        assertFalse(VoiceInlineInput.supported(route, 31L))
    }
}

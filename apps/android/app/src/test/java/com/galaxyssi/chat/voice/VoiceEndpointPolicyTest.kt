package com.galaxyssi.chat.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEndpointPolicyTest {
    @Test fun authenticatedVoiceTrafficRequiresTlsOrAnExactLoopbackHost() {
        for ((scheme, websocket) in listOf("http" to false, "ws" to true)) {
            for (host in listOf("localhost", "127.0.0.1", "[::1]")) {
                assertTrue(VoiceEndpointPolicy.allows("$scheme://$host:9080/stream", websocket))
            }
            assertTrue(VoiceEndpointPolicy.allows("${scheme}s://voice.example.invalid/v1?model=test", websocket))
            for (host in listOf("localhost.example.invalid", "127.0.0.10", "localhost@remote.invalid")) {
                assertFalse(VoiceEndpointPolicy.allows("$scheme://$host/stream", websocket))
            }
            assertFalse(VoiceEndpointPolicy.allows("${scheme}s://user@voice.example.invalid", websocket))
            assertFalse(VoiceEndpointPolicy.allows("${scheme}s://", websocket))
        }
        assertFalse(VoiceEndpointPolicy.allows("https://example.invalid", websocket = true))
        assertFalse(VoiceEndpointPolicy.allows("wss://example.invalid"))
    }
}

package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class DesktopVideoSignalTest {
    @Test fun audioIsExplicitOnlyOnTheOffer() {
        val video = DesktopVideoBinding("desktop", "grant", "session", 30)
        assertFalse(video.message("offer", "sdp").has("system_audio"))
        val audio = video.copy(systemAudio = true)
        assertTrue(audio.message("offer", "sdp").getBoolean("system_audio"))
        assertFalse(audio.message("stop").has("system_audio"))
        assertFalse(audio.message("keep").has("system_audio"))
    }

    @Test fun videoNegotiationIsBoundToOneDesktopAuthorizationAndSession() {
        val expected = DesktopVideoBinding("desktop", "grant", "session", 30)
        val answer = expected.message("answer")
        assertTrue(expected.matches("desktop", answer))
        assertFalse(expected.matches("other", answer))
        assertFalse(expected.copy(session = "other").matches("desktop", answer))
        assertFalse(expected.copy(authorization = "other").matches("desktop", answer))
        assertFalse(DesktopVideoBinding("desktop", "grant", "session", 30).matches("desktop", answer))
        assertFalse(answer.has("sdp"))
        assertFalse(expected.message("keep").has("sdp"))
        assertEquals(30, expected.message("offer", "session description").getInt("fps"))
    }

    @Test fun lateAnswerDoesNotRestartStoppedDisplay() {
        val binding = DesktopVideoBinding("desktop", "grant", "session", 30)
        val answer = binding.message("answer")
        var calls = 0
        DesktopVideoSignal.listen(binding.id) { _, _, _ -> calls++ }
        DesktopVideoSignal.receive("desktop", "route", answer)
        DesktopVideoSignal.forget(binding.id)
        DesktopVideoSignal.receive("desktop", "route", answer)
        assertEquals(1, calls)
    }
}

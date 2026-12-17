package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceReplyVolumeTest {
    private val volume = VoiceReplyVolume(100).apply { speaker = true }

    @Test fun clampsBothEndsWithoutDependingOnSystemVolume() {
        volume.step(up = true)
        assertEquals(100, volume.gain)
        for (expected in listOf(90, 80, 70, 60, 50, 40, 30, 25, 20, 15, 10, 5, 2, 0, 0)) {
            volume.step(up = false)
            assertEquals(expected, volume.gain)
            assertEquals(expected == 0, volume.muted)
        }
        for (expected in listOf(2, 5, 10, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100, 100)) {
            volume.step(up = true)
            assertEquals(expected, volume.gain)
            assertFalse(volume.muted)
        }
    }

    @Test fun muteButtonPreservesTheSelectedVolume() {
        repeat(5) { volume.step(false) }
        volume.toggle()
        assertTrue(volume.muted)
        volume.step(false)
        assertTrue(volume.muted)
        volume.toggle()
        assertFalse(volume.muted)
        assertEquals(50, volume.gain)
        volume.toggle()
        volume.step(true)
        assertFalse(volume.muted)
        assertEquals(50, volume.gain)
    }

    @Test fun rememberedSpeakerGainDoesNotAffectHeadphones() {
        val restored = VoiceReplyVolume(10)
        assertEquals(100, restored.gain)
        restored.step(false)
        assertEquals(90, restored.gain)
        restored.speaker = true
        assertEquals(10, restored.gain)
        restored.toggle()
        restored.speaker = false
        assertTrue(restored.muted)
        restored.resetMute()
        assertFalse(restored.muted)
        assertEquals(90, restored.gain)
        restored.speaker = true
        assertEquals(10, restored.gain)
    }

    @Test fun savedZeroCanBeUnmutedWithoutJumpingToFullVolume() {
        val silent = VoiceReplyVolume(0).apply { speaker = true }
        assertTrue(silent.muted)
        silent.toggle()
        assertFalse(silent.muted)
        assertEquals(2, silent.gain)
        assertEquals(100, VoiceReplyVolume(-1).speakerPercent)
    }
}

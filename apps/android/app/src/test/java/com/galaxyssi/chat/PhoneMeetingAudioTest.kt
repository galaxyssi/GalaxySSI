package com.galaxyssi.chat

import com.galaxyssi.chat.PhoneMeetingAudio.Input
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneMeetingAudioTest {
    private val meter = PhoneMeetingAudio.Meter()
    private val quiet = ByteArray(1280)
    private val sound = quiet.copyOf().apply { this[lastIndex] = -1 }

    @Test fun systemSilenceOverridesAudioAndClearsPreviousLevels() {
        assertEquals(Input.SIGNAL, meter.update(sound, false, 0))
        assertEquals(Input.SILENCED, meter.update(sound, true, 40))
        assertEquals(Input.WAITING, meter.update(quiet, false, 80))
        assertEquals(Input.SIGNAL, meter.update(sound, false, 120))
    }

    @Test fun briefPausesDoNotFlickerAndPlainSilenceIsNotADeviceBlock() {
        assertEquals(Input.WAITING, meter.update(quiet, false, 0))
        assertEquals(Input.SIGNAL, meter.update(byteArrayOf(64, 0), false, 40))
        assertEquals(Input.SIGNAL, meter.update(quiet, false, 2000))
        assertEquals(Input.WAITING, meter.update(quiet, false, 2040))
        assertEquals(Input.SIGNAL, meter.update(byteArrayOf(0, -128), false, 2080))
    }
}

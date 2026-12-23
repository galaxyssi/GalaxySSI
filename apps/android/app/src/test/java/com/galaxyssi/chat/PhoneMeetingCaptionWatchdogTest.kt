package com.galaxyssi.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMeetingCaptionWatchdogTest {
    private val watchdog = PhoneMeetingCaptionWatchdog()
    private var time = 0L

    private fun feed(frames: Int, speech: Boolean) {
        repeat(frames) {
            assertFalse(watchdog.shouldRecover(time, speech))
            time += 40
        }
    }

    @Test fun sustainedSpeechRecoversAtFiveSecondsEvenWithoutRemoteEvents() {
        feed(125, true)
        assertTrue(watchdog.shouldRecover(time, true))
    }

    @Test fun naturalPausesCountButAnExtendedPauseRestartsTheWindow() {
        feed(100, true)
        feed(55, false)
        repeat(5) {
            feed(15, true)
            feed(10, false)
        }
        assertTrue(watchdog.shouldRecover(time, true))
    }

    @Test fun pausesSilenceAndSparseBurstsDoNotLookLikeLostCaptions() {
        feed(2_000, false)
        repeat(30) {
            feed(4, true)
            feed(21, false)
        }
        feed(200, false)
        feed(120, true)
        watchdog.resetInput()
        feed(120, true)
    }

    @Test fun partialAndFinalProgressAllowContinuousSpeech() {
        repeat(15) {
            feed(125, true)
            watchdog.captionAdvanced()
        }
        feed(125, true)
        assertTrue(watchdog.shouldRecover(time, true))
    }

    @Test fun persistentOutagesBackOffUntilRealCaptionProgress() {
        for (window in listOf(125, 250, 500, 1000, 1600, 1600)) {
            watchdog.resetInput()
            feed(window, true)
            assertTrue(watchdog.shouldRecover(time, true))
        }
        watchdog.captionAdvanced()
        feed(125, true)
        assertTrue(watchdog.shouldRecover(time, true))
    }
}

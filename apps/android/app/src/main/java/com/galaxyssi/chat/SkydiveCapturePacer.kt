package com.galaxyssi.chat

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import kotlinx.coroutines.delay

/** The session gate serializes requests. Every window sample shares one clock, including
 * observe -> click across two different requests. Only the read can be retried. */
internal class SkydiveCapturePacer(
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    private var nextRead = 0L

    suspend fun <T : Any> take(ready: suspend () -> Boolean, read: suspend () -> Pair<T?, Int>): T? {
        repeat(2) {
            val remaining = nextRead - now()
            if (remaining > 0) pause(remaining)
            if (!ready()) return null
            nextRead = now() + 380L
            val (image, error) = read()
            if (error != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return image
            nextRead = now() + 550L
        }
        return null
    }
}

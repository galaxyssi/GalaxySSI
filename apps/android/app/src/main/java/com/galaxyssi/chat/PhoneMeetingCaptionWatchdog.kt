package com.galaxyssi.chat

/** Counts accepted 40 ms frames independently of WebRTC's speech/commit events. */
internal class PhoneMeetingCaptionWatchdog {
    private companion object {
        const val INITIAL_WINDOW_MS = 5_000L
        const val REQUIRED_FRAMES = 50 // Two seconds of speech in the latest five seconds.
    }

    private var firstSpeech: Long? = null
    private val speechTimes = ArrayDeque<Long>(REQUIRED_FRAMES)
    private var windowMs = INITIAL_WINDOW_MS

    fun resetInput() {
        firstSpeech = null
        speechTimes.clear()
    }

    fun captionAdvanced() {
        resetInput()
        windowMs = INITIAL_WINDOW_MS
    }

    fun shouldRecover(now: Long, speech: Boolean): Boolean {
        if (!speech) return false
        if (speechTimes.lastOrNull()?.let { now - it !in 0L..2_000L } == true) resetInput()
        if (firstSpeech == null) firstSpeech = now
        if (speechTimes.size == REQUIRED_FRAMES) speechTimes.removeFirst()
        speechTimes.addLast(now)
        if (now - requireNotNull(firstSpeech) < windowMs || speechTimes.size < REQUIRED_FRAMES ||
            now - speechTimes.first() >= INITIAL_WINDOW_MS) return false
        resetInput()
        windowMs = (windowMs * 2).coerceAtMost(64_000L)
        return true
    }
}

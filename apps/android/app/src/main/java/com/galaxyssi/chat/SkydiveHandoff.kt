package com.galaxyssi.chat

import kotlinx.coroutines.delay

/** A window gap is not a stopped session. Poll readiness only, never replay a gesture. */
internal object SkydiveHandoff {
    // Never issue a new target revision from a single sample of an animation.
    class Stability<T : Any>(private val before: T? = null) {
        private var previous: T? = null
        fun sample(value: T?, acceptUnchanged: Boolean = false): Boolean {
            val stable = value != null && value == previous && (acceptUnchanged || value != before)
            previous = value
            return stable
        }
    }

    suspend fun await(active: () -> Boolean, ready: suspend () -> Boolean,
                      pause: suspend (Long) -> Unit = { delay(it) }): Boolean {
        for (attempt in 0..32) {
            if (!active()) return false
            if (ready()) return active()
            if (attempt < 32) pause(if (attempt < 8) 25L else 75L)
        }
        return false
    }
}

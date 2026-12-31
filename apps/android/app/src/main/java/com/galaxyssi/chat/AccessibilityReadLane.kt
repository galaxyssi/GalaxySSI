package com.galaxyssi.chat

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal class AccessibilityReadTimeout : RuntimeException("Accessibility window read timed out")

/** Android can keep a Binder call blocked after the caller cancels. Only detach pure reads,
 * never actions. Hold the slot until the worker exits, even after the caller times out. */
internal class AccessibilityReadLane(private val timeoutMs: Long) {
    private val busy = AtomicBoolean()

    suspend fun <T> read(block: () -> T): T {
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Result<T>> { caller ->
                if (!busy.compareAndSet(false, true)) {
                    caller.resume(Result.failure(AccessibilityReadTimeout()))
                    return@suspendCancellableCoroutine
                }
                Dispatchers.IO.asExecutor().execute {
                    val value = try {
                        if (!caller.isActive) return@execute
                        runCatching(block)
                    } finally {
                        busy.set(false)
                    }
                    caller.resume(value)
                }
            }
        } ?: throw AccessibilityReadTimeout()
        return result.getOrThrow()
    }
}

internal class AccessibilityReadBudget(
    millis: Long = 1_400L,
    private var childSlots: Int = 4_999,
    private val clock: () -> Long = System::nanoTime
) {
    private val start = clock()
    private val limit = millis * 1_000_000L
    fun check() {
        if (clock() - start >= limit) throw AccessibilityReadTimeout()
    }

    // Charge attempts, including missing/recycled children, before crossing Binder.
    fun claimChildren(count: Int): Int {
        check()
        val allowed = count.coerceIn(0, childSlots)
        childSlots -= allowed
        return allowed
    }
}

/** Main-thread producer/consumer. Content ticks in the same window must not starve a read.
 * Switching away and back invalidates the earlier result even if the window ID is reused. */
internal class AccessibilitySamples {
    data class Request(val windowId: Int, val pkg: String, val title: String, val generation: Long)
    private val pending = Channel<Request>(Channel.CONFLATED)
    private var latest: Request? = null
    @Volatile var generation = 0L
        private set

    fun offer(windowId: Int, pkg: String, title: String, sample: Boolean) {
        if (latest?.windowId != windowId || latest?.pkg != pkg) generation++
        val request = Request(windowId, pkg, title, generation)
        latest = request
        if (sample) pending.trySend(request)
    }

    suspend fun <T : Any> consume(read: suspend (Request) -> T?, publish: (Request, T) -> Unit) {
        for (request in pending) {
            if (request.generation != generation) continue
            val value = read(request)
            if (value != null && request.generation == generation) publish(request, value)
            delay(180L)
        }
    }
}

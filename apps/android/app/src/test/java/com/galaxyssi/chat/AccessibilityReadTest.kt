package com.galaxyssi.chat

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AccessibilityReadTest {
    @Test fun missingChildrenStillConsumeTheTraversalLimit() {
        val budget = AccessibilityReadBudget(childSlots = 219)
        repeat(219) { assertEquals(1, budget.claimChildren(1)) }
        assertEquals(0, budget.claimChildren(1))
        val wider = AccessibilityReadBudget()
        assertEquals(4_999, wider.claimChildren(Int.MAX_VALUE))
        assertEquals(0, wider.claimChildren(900))
    }

    @Test(expected = AccessibilityReadTimeout::class)
    fun noExtraChildLookupAfterASlowBinderReturn() {
        var nanos = 0L
        val budget = AccessibilityReadBudget(100L) { nanos }
        assertEquals(1, budget.claimChildren(1))
        nanos += 100_000_000L
        budget.claimChildren(1)
    }

    @Test fun stuckWorkerDoesNotBlockCallerOrOtherLaneAndCannotBuildABacklog() = runBlocking {
        val caller = Thread.currentThread()
        val lane = AccessibilityReadLane(250)
        val other = AccessibilityReadLane(1000)
        val started = CompletableDeferred<Thread>()
        val release = CountDownLatch(1)
        try {
            val first = async {
                runCatching {
                    lane.read {
                        started.complete(Thread.currentThread())
                        release.await(4, TimeUnit.SECONDS)
                        "late"
                    }
                }
            }
            assertNotSame(caller, withTimeout(1500) { started.await() })
            assertEquals("video", other.read { "video" })
            assertTrue(first.await().exceptionOrNull() is AccessibilityReadTimeout)
            repeat(100) {
                val failure = runCatching { lane.read { error("queued behind blocked worker") } }.exceptionOrNull()
                assertTrue(failure is AccessibilityReadTimeout)
            }
        } finally {
            release.countDown()
        }
        withTimeout(1500) {
            while (runCatching { lane.read { "fresh" } }.getOrNull() != "fresh") delay(5)
        }
        assertNull(lane.read<String?> { null })
    }

    @Test fun cancellationDropsLateReplyAndDoesNotStartASecondWorker() = runBlocking {
        val lane = AccessibilityReadLane(1000)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var published = false
        try {
            val task = launch {
                lane.read {
                    entered.complete(Unit)
                    release.await(3, TimeUnit.SECONDS)
                }
                published = true
            }
            withTimeout(1500) { entered.await() }
            task.cancelAndJoin()
            val failure = runCatching { lane.read { error("overlap") } }.exceptionOrNull()
            assertTrue(failure is AccessibilityReadTimeout)
        } finally {
            release.countDown()
        }
        assertFalse(published)
    }

    @Test fun eventStormOnlySchedulesLatestAndCannotPublishTheOldWindow() = runBlocking {
        val samples = AccessibilitySamples()
        val reads = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val published = CompletableDeferred<String>()
        val task = launch {
            samples.consume({ request ->
                reads.add(request.title)
                started.complete(Unit)
                release.await()
                request.title
            }) { _, title -> published.complete(title) }
        }
        samples.offer(42, "map", "old", true)
        withTimeout(1500) { started.await() }
        samples.offer(89, "other", "", false)
        repeat(10_000) { samples.offer(42, "map", it.toString(), true) }
        release.complete(Unit)
        assertEquals("9999", withTimeout(1500) { published.await() })
        task.cancelAndJoin()
        assertEquals(listOf("old", "9999"), reads)
    }

    @Test fun sameWindowChangesDoNotStarveSamplingAndPassiveSuppressionDoesNotRead() = runBlocking {
        val samples = AccessibilitySamples()
        repeat(1000) { samples.offer(5, "map", "skip", false) }
        samples.offer(6, "clock", "first", true)
        val published = CompletableDeferred<String>()
        val task = launch {
            samples.consume({ request ->
                samples.offer(6, "clock", "next", true)
                request.title
            }) { _, title -> published.complete(title) }
        }
        assertEquals("first", withTimeout(1500) { published.await() })
        task.cancelAndJoin()
    }

    @Test fun userStoppingWhileWindowLookupIsSuspendedWins() = runBlocking {
        var active = true
        assertFalse(SkydiveHandoff.await({ active }, { delay(1); active = false; true }))
    }
}

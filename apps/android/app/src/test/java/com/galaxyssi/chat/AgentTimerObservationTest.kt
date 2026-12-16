package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class AgentTimerObservationTest {
    @Test fun onlyVerifiedSamplesGiveElapsedAndRemainingSeconds() {
        val a = AgentTimerObservation.Sample("ours", 23, false, 1000)
        val b = a.copy(remaining = 22, observedAt = 2000)
        assertEquals(AgentTimerObservation.Timing(8, 22), AgentTimerObservation.verifiedTiming(a, b, 30, 20))
        val paused = a.copy(paused = true)
        assertEquals(AgentTimerObservation.Timing(7, 23),
            AgentTimerObservation.verifiedTiming(paused, paused.copy(observedAt = 9000), 30, 0))
        assertNull(AgentTimerObservation.verifiedTiming(a, a, 30, 0))
        assertNull(AgentTimerObservation.verifiedTiming(a, b.copy(label = "another"), 30, 0))
        assertNull(AgentTimerObservation.verifiedTiming(a, b, 30, 29))
        assertNull(AgentTimerObservation.verifiedTiming(a, b, 10, 0))
    }

    private fun node(id: String, text: String = "", description: String = "", clickable: Boolean = false) =
        PhoneUiNode(id, text, description, "${AgentTimerObservation.PACKAGE}:id/$id", "android.widget.View",
            "", clickable, false, false, false, true, null, false)

    @Test fun pausedClockFrameRequiresUniqueMatchingTimerAndEnabledControl() {
        val frame = PhoneUiSnapshot(1, AgentTimerObservation.PACKAGE, "fixture", listOf(
            node("timer_name_view", "GalaxySSI-fixture"), node("timer_time_view", description = "23 秒钟"),
            node("timer_resume_button", clickable = true), node("timer_cancel_button", clickable = true)), false, 1000)
        assertEquals(AgentTimerObservation.Sample("GalaxySSI-fixture", 23, true, 1000),
            AgentTimerObservation.read(frame, "GalaxySSI-fixture"))
        assertEquals("timer_resume_button", AgentTimerObservation.control(frame, "GalaxySSI-fixture", "resume")?.path)
        assertNull(AgentTimerObservation.read(frame, "another"))
        assertNull(AgentTimerObservation.read(frame.copy(truncated = true), "GalaxySSI-fixture"))
        assertNull(AgentTimerObservation.read(frame.copy(nodes = frame.nodes + node("timer_name_view", "other")), "GalaxySSI-fixture"))
        assertNull(AgentTimerObservation.control(frame.copy(nodes = frame.nodes.map { it.copy(clickable = false) }),
            "GalaxySSI-fixture", "resume"))
    }
    private fun row(path: String, label: String, seconds: Int, running: Boolean) = listOf(
        node("timer_name_view", label).copy(path = "$path/0/0"),
        node("timer_time_view", description = "$seconds seconds").copy(path = "$path/0/1"),
        node(if (running) "timer_pause_button" else "timer_resume_button", clickable = true).copy(path = "$path/1/0"),
        node("timer_cancel_button", clickable = true).copy(path = "$path/1/1"))

    @Test fun multiTimerControlsAreIsolatedByRowNotByNodeOrderOrPathSubstring() {
        val ours = row("0/1", "owned", 25, true)
        val other = row("0/10", "other", 13, false)
        val global = node("timer_cancel_button", clickable = true).copy(path = "0/2")
        val frame = PhoneUiSnapshot(1, AgentTimerObservation.PACKAGE, "fixture", other + global + ours, false, 1000)
        assertEquals(25, AgentTimerObservation.read(frame, "owned")?.remaining)
        assertEquals(true, AgentTimerObservation.read(frame, "other")?.paused)
        assertEquals("0/1/1/1", AgentTimerObservation.control(frame, "owned", "cancel")?.path)
        assertNull(AgentTimerObservation.control(frame, "owned", "resume"))
        assertNull(AgentTimerObservation.control(frame.copy(nodes = other + global + ours.dropLast(1)), "owned", "cancel"))
        assertNull(AgentTimerObservation.read(frame.copy(nodes = ours + other.drop(1)), "owned"))
        assertNull(AgentTimerObservation.read(frame.copy(nodes = ours + row("0/3", "owned", 26, true)), "owned"))
        assertNull(AgentTimerObservation.read(frame.copy(nodes = ours + other + other[2]), "owned"))
        val swapped = frame.copy(nodes = row("0/1", "other", 13, false) + row("0/10", "owned", 24, true))
        assertEquals("0/10/1/1", AgentTimerObservation.control(swapped, "owned", "cancel")?.path)
    }

    @Test fun disappearanceInAnotherWindowOrPartialListIsNotVerifiedRemoval() {
        val other = row("0/0", "other", 13, false)
        val before = PhoneUiSnapshot(1, AgentTimerObservation.PACKAGE, "fixture",
            row("0/1", "owned", 25, true) + other, false, 1000)
        val after = before.copy(nodes = other, observedAt = 2000)
        assertTrue(AgentTimerObservation.provesRemoved(after, "owned", before))
        assertFalse(AgentTimerObservation.provesRemoved(after, "owned"))
        assertFalse(AgentTimerObservation.provesRemoved(after.copy(windowId = 2), "owned", before))
        assertFalse(AgentTimerObservation.provesRemoved(after.copy(nodes = row("0/0", "random", 13, false)), "owned", before))
        assertFalse(AgentTimerObservation.provesRemoved(after.copy(nodes = listOf(node("timer_start_button"))), "owned", before))
        assertFalse(AgentTimerObservation.provesRemoved(after.copy(nodes = other + node("list").copy(scrollable = true)), "owned", before))
    }

    private fun sample(seconds: Int, time: Long = 1000, paused: Boolean = false, label: String = "fixture") =
        AgentTimerObservation.Sample(label, seconds, paused, time)
    @Test fun runningNeedsIdentityAndActualTimeDecrease() {
        assertTrue(AgentTimerObservation.provesRunning(sample(60), sample(58, 3000), 60))
        assertFalse(AgentTimerObservation.provesRunning(sample(60), sample(60, 3000), 60))
        assertFalse(AgentTimerObservation.provesRunning(sample(60), sample(58, 3000, label = "another"), 60))
        assertFalse(AgentTimerObservation.provesRunning(sample(120), sample(118, 3000), 60))
        assertFalse(AgentTimerObservation.provesRunning(sample(60), sample(10, 3000), 60))
        assertFalse(AgentTimerObservation.provesRunning(sample(10), sample(8, 3000), 60, minimumRemaining = 55))
    }
    @Test fun pausedNeedsStableTimeAndResumeState() {
        assertTrue(AgentTimerObservation.provesPaused(sample(40, paused = true), sample(40, 2500, true)))
        assertFalse(AgentTimerObservation.provesPaused(sample(40), sample(40, 2500)))
        assertFalse(AgentTimerObservation.provesPaused(sample(40, paused = true), sample(39, 2500, true)))
    }
    @Test fun absentObservationNeverProvesCompletion() {
        assertFalse(AgentTimerObservation.provesRunning(null, sample(59), 60))
        assertFalse(AgentTimerObservation.provesPaused(null, null))
        assertNull(AgentTimerObservation.read(null, "fixture"))
    }
    @Test fun removalNeedsACompleteRecognizableClockFrameWithoutTheTarget() {
        val empty = PhoneUiSnapshot(1, AgentTimerObservation.PACKAGE, "fixture",
            listOf(node("timer_start_button")), false, 1000)
        assertTrue(AgentTimerObservation.provesRemoved(empty, "GalaxySSI-fixture"))
        assertFalse(AgentTimerObservation.provesRemoved(null, "GalaxySSI-fixture"))
        assertFalse(AgentTimerObservation.provesRemoved(empty.copy(packageName = "other.app"), "GalaxySSI-fixture"))
        assertFalse(AgentTimerObservation.provesRemoved(empty.copy(truncated = true), "GalaxySSI-fixture"))
        assertFalse(AgentTimerObservation.provesRemoved(empty.copy(nodes = emptyList()), "GalaxySSI-fixture"))
        assertFalse(AgentTimerObservation.provesRemoved(empty.copy(nodes = empty.nodes +
            node("timer_name_view", "GalaxySSI-fixture")), "GalaxySSI-fixture"))
    }
}

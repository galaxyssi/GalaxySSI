package com.galaxyssi.chat

import com.galaxyssi.chat.VoicePriorTask.State
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceDirectObservationTest {
    private val response = AgentConnectorResponse(42, "codex", "sensitive output", "chat",
        "rtvoice-direct-one", "task", taskStatus = "running", statusSequence = 3)

    private fun stage(status: String, seq: Long = 3, gen: Long = 1, disposition: String = "") =
        requireNotNull(VoiceDirectObservation.from(response.copy(taskStatus = status,
            statusSequence = seq, executionGeneration = gen), disposition))

    @Test fun receiptIsMetadataOnlyAndRejectsUnknownStagesAndUnversionedMessages() {
        assertNull(VoiceDirectObservation.from(response.copy(turnId = "ordinary")))
        assertNull(VoiceDirectObservation.from(response.copy(statusSequence = -1)))
        assertNull(VoiceDirectObservation.from(response.copy(executionGeneration = 0)))
        assertNull(VoiceDirectObservation.from(response.copy(taskStatus = "custom")))
        val row = JSONObject()
        val running = stage("running")
        assertTrue(running.record(row))
        assertEquals(running, VoiceDirectObservation.read(row))
        val saved = row.getJSONObject("voice_desktop_observation")
        assertEquals(setOf("execution_generation", "status_sequence", "state"), saved.keys().asSequence().toSet())
        assertEquals("prior_executing", saved.getString("state"))
        assertFalse(row.toString().contains("sensitive"))
    }

    @Test fun reorderedPacketsCannotReopenOrRegressTheTask() {
        val row = JSONObject()
        assertTrue(stage("running").record(row))
        assertFalse(stage("running").record(row))
        assertFalse(stage("queued", 2).record(row))
        assertTrue(stage("completed", 4).record(row))
        assertFalse(stage("running", 5).record(row))
        assertEquals(State.ENDED, VoiceDirectObservation.read(row)?.state)
        assertTrue(stage("queued", 1, 2).record(row))
        assertFalse(stage("completed", 23).record(row))
        assertEquals(State.QUEUED, VoiceDirectObservation.read(row)?.state)
    }

    @Test fun stopRequestIsNotProofAndTerminalCancellationCanBeEnrichedOnce() {
        val row = JSONObject()
        assertEquals("stop_received", stage("running", disposition = "stop_requested").liveWire())
        assertTrue(stage("cancelled").record(row))
        assertTrue(stage("cancelled", disposition = "withdrawn_before_dispatch").record(row))
        assertFalse(stage("cancelled", disposition = "stop_requested").record(row))
        assertEquals("not_started", VoiceDirectObservation.read(row)?.liveWire())
        assertEquals("interrupted", stage("cancelled", disposition = "stop_requested").liveWire())
        assertEquals("verifying", stage("completed", disposition = "stop_requested").liveWire())
    }

    @Test fun completionNeedsDeliveredReplyAndErrorTextIsNotSuccess() {
        assertEquals(State.ENDED, stage("completed").history(false, ""))
        assertEquals(State.REPLY, stage("completed").history(true, ""))
        assertEquals(State.AGENT_FAILED, stage("completed").history(true, AgentPhase.FAILED.name))
        assertEquals(State.AGENT_FAILED, stage("failed").history(true, ""))
        assertEquals(State.TIMEOUT, stage("timed_out").history(true, ""))
        assertEquals(State.CANCELLED, stage("cancelled").history(true, ""))
        assertEquals(State.REPLY, stage("running").history(true, ""))
        assertEquals("desktop_input", stage("waiting_input").liveWire())
        assertEquals("desktop_queued", stage("queued").liveWire())
    }

    @Test fun onlyVerifiedProgressOnAnUpgradedPairUsesPresentTense() {
        val task = VoicePriorTask(response.turnId, "request", 5L, State.EXECUTING, false)
        assertTrue(task.needsProgress())
        assertEquals("prior_executing", task.statusWire(true, true))
        assertEquals("prior_executing", task.copy(checked = true).statusWire(true))
        assertEquals("prior_running", task.copy(checked = true).statusWire(true, true))
        assertEquals("prior_received", task.copy(state = State.QUEUED).statusWire(true))
        assertEquals("prior_unknown", task.copy(state = State.WAITING).statusWire(true))
        assertFalse(task.copy(hasReply = true).needsProgress())
        assertFalse(task.copy(state = State.NOT_STARTED).needsProgress())
    }
}

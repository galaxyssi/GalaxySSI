package com.galaxyssi.chat

import com.galaxyssi.chat.DesktopStepReceipt.Event
import com.galaxyssi.chat.VoicePriorTask.State
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePriorTaskTest {
    private val route = VoiceTaskRoute("pc", "route", "desktop", "codex", fingerprint = "key")
    private val peer = InboxDestination("pc", "route", "key")
    private fun row(binding: VoiceTaskRoute = route) = JSONObject().put("voice_input", true)
        .put("sent", 1L).put("voice_recall", true).put("voice_route", binding.toJson())

    @Test fun onlyTheOriginalActiveExecutionCanBeStoppedAfterRejoining() {
        val first = VoiceDirectObservation(AgentRemoteExecutionVersion(2, 4), State.QUEUED)
        val selected = VoicePriorTask(route.newTurn(), "read", 1, first.state, false, observation = first)
        val running = VoiceDirectObservation(AgentRemoteExecutionVersion(2, 5), State.EXECUTING)
        val current = selected.copy(state = running.state, observation = running)
        val checked = current.verifiedBy(running)
        assertEquals(running, checked.stopProofFor(selected))
        for (task in listOf(current, current.verifiedBy(first), current.verifiedBy(null),
            checked.copy(at = 2), checked.copy(goal = "edited"), checked.copy(turn = route.newTurn()),
            checked.copy(hasReply = true))) assertEquals(null, task.stopProofFor(selected))
        for (version in listOf(AgentRemoteExecutionVersion(1, 9), AgentRemoteExecutionVersion(2, 3),
            AgentRemoteExecutionVersion(3, 1))) {
            val other = running.copy(version = version)
            assertEquals(null, current.copy(observation = other).verifiedBy(other).stopProofFor(selected))
        }
        assertEquals(null, checked.stopProofFor(selected.copy(observation = null)))
        for (state in listOf(State.UNKNOWN, State.STOP, State.NOT_STARTED, State.ENDED, State.INTERRUPTED,
            State.TIMEOUT, State.CANCELLED, State.AGENT_FAILED)) {
            val terminal = running.copy(state = state)
            assertEquals(null, current.copy(state = state, observation = terminal).verifiedBy(terminal)
                .stopProofFor(selected))
        }
    }

    @Test fun automaticWithdrawalCannotGuessAmongCurrentHiddenOrCompletedTasks() {
        val choices = VoicePriorStopChoices()
        val task = VoicePriorTask(route.newTurn(), "read", 1, State.EXECUTING, false)
        val ids = listOf(task.turn)
        val stop = "把刚才那个任务停一下"
        assertEquals(task, choices.automatic(ids, listOf(task), false, stop))
        assertEquals(task, choices.automatic(ids, listOf(task), false, "Stop the previous task"))
        assertEquals(null, choices.automatic(ids, listOf(task), true, stop))
        assertEquals(null, choices.automatic(ids + route.newTurn(), listOf(task), false, stop))
        assertEquals(null, choices.automatic(ids, listOf(task.copy(hasReply = true)), false, stop))
        for (utterance in listOf("进度怎么样", "为什么停止了", "不要取消", "Don't stop", "Did it stop?", "第二个"))
            assertEquals(null, choices.automatic(ids, listOf(task), false, utterance))
    }

    @Test fun spokenChoiceIsOneShotAndBoundToTheDisplayedOrderAndCall() {
        val choices = VoicePriorStopChoices()
        val first = VoicePriorTask(route.newTurn(), "read", 1, State.EXECUTING, false)
        val second = first.copy(turn = route.newTurn())
        val visible = mutableListOf(first, second)
        choices.present(visible, 10)
        visible.reverse()
        assertEquals(second, choices.select("第二个。", 11))
        assertEquals(null, choices.select("第二个", 12))
        for (answer in listOf("3", "不要第二个", "not the first", "0")) {
            choices.present(visible, 13)
            assertEquals(null, choices.select(answer, 14))
        }
        choices.present(visible, 20)
        assertEquals(null, choices.select("1", 30_020))
        choices.present(visible, 21)
        choices.clear()
        assertEquals(null, choices.select("1", 22))
    }

    @Test fun requiresOriginalComputerAndPairingAndRejectsSupersededPlans() {
        val original = row()
        assertTrue(VoicePriorTask.matches(original, peer))
        for (other in listOf(peer.copy(desktop = "other"), peer.copy(route = "other"),
            peer.copy(fingerprint = "repaired"))) assertFalse(VoicePriorTask.matches(original, other))
        for (other in listOf(route.copy(target = "phone"), route.copy(answerOnly = true),
            route.copy(fingerprint = ""))) assertFalse(VoicePriorTask.matches(row(other), peer))
        assertFalse(VoicePriorTask.matches(row().put("voice_input", false), peer))
        assertFalse(VoicePriorTask.matches(row().put("voice_recall", false), peer))
        assertFalse(VoicePriorTask.matches(row().apply { remove("voice_recall") }, peer))
        VoiceDesktopRevision.begin(original)
        assertTrue(VoiceDesktopRevision.retire(original, peer.desktop, peer.route))
        assertFalse(VoicePriorTask.matches(original, peer))
    }

    @Test fun delayedAcknowledgementsAndEarlierResultsDoNotProveFinalSuccess() {
        fun step(vararg events: Event) = DesktopStepReceipt.Step(AgentDesktopRemoteNativeTools.FILE_RETURN,
            events.mapIndexed { i, event -> event to i + 1L }, null)
        val returned = step(Event.RETURNED, Event.VERIFYING, Event.STORED)
        assertEquals(State.REQUESTED, VoicePriorTask.status(emptyList(), false))
        assertEquals(State.RETURNED, VoicePriorTask.status(listOf(returned), false))
        assertEquals(State.RECEIVED, VoicePriorTask.status(listOf(returned, step(Event.RECEIVED, Event.SENT)), false))
        assertEquals(State.TIMEOUT, VoicePriorTask.status(listOf(step(Event.TIMEOUT, Event.EXECUTING)), false))
        assertEquals(State.FAILED, VoicePriorTask.status(listOf(step(Event.FAILED, Event.RETURNED)), false))
        assertEquals(State.REPLY, VoicePriorTask.status(listOf(returned), true))
        assertEquals("prior_failed_stored", VoicePriorTask("turn", "goal", 1L, State.FAILED, true).wire)
    }

    @Test fun replayRequiresTheCanonicalLocalReplyFromThatTurn() {
        val turn = route.newTurn()
        val answer = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "Result", 2L,
            AgentFinalResponseIdentity.dedupeKey(turn), "chat", turn)
        assertTrue(VoicePriorTask.validReply(answer, "chat", turn))
        for (bad in listOf(answer.copy(id = "agent-stream-1"), answer.copy(dedupeKey = "preview"),
            answer.copy(sourceConversationId = "imported"), answer.copy(role = AgentTranscriptRole.USER),
            answer.copy(turnId = "other"), answer.copy(conversationId = "other"), answer.copy(text = "")))
            assertFalse(VoicePriorTask.validReply(bad, "chat", turn))
    }

    @Test fun receivingAnExplanationDoesNotHideAnUnsuccessfulTask() {
        for ((phase, expected) in listOf(AgentPhase.BLOCKED to State.BLOCKED, AgentPhase.CANCELLED to State.CANCELLED,
            AgentPhase.FAILED to State.AGENT_FAILED, AgentPhase.WAITING_CONFIRMATION to State.APPROVAL))
            assertEquals(expected, VoicePriorTask.status(emptyList(), true, phase.name))
        assertEquals(State.ENDED, VoicePriorTask.status(emptyList(), false, AgentPhase.COMPLETED.name))
    }

    @Test fun aReplyDoesNotEraseTheReasonAFileCouldNotBeSelected() {
        fun status(docs: DesktopStepReceipt.Documents) = VoicePriorTask.status(listOf(
            DesktopStepReceipt.Step(AgentDesktopRemoteNativeTools.FILE_COMPARE,
                listOf(Event.RETURNED to 1L, Event.VERIFYING to 2L), 1L, docs)), reply = true)
        assertEquals(State.AMBIGUOUS, status(DesktopStepReceipt.Documents(3, 2, false,
            DesktopStepReceipt.Choice.UNRESOLVED)))
        assertEquals(State.PARTIAL, status(DesktopStepReceipt.Documents(3, 0, true)))
        assertEquals(State.NO_MATCH, status(DesktopStepReceipt.Documents(3, 0, false)))
    }
}

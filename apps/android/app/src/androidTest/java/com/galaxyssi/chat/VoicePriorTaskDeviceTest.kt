package com.galaxyssi.chat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoicePriorTaskDeviceTest {
    @Test fun sameTitleLateReplyStaysWithOriginalTurnAndPeer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val chat = "prior-voice-" + UUID.randomUUID()
        val other = "other-" + UUID.randomUUID()
        val store = AgentTranscriptStore(context, chat)
        val db = AgentTranscriptEntryDatabase.shared(context)
        val route = VoiceTaskRoute("test-desktop", "test-route", "desktop", "test-planner", fingerprint = "test-key")
        val destination = InboxDestination(route.desktop, route.route, route.fingerprint)
        fun request(id: String, binding: VoiceTaskRoute = route, recall: Boolean = true): String {
            val turn = binding.newTurn()
            AgentTurnReceipt.begin(context, id, turn, AgentModelSelection(), voice = true,
                voiceRoute = binding, allowVoiceRecall = recall)
            assertTrue(db.insert(AgentTranscriptEntry(UUID.randomUUID().toString(), AgentTranscriptRole.USER,
                "Check the sample file", System.currentTimeMillis(), conversationId = id, turnId = turn, taskId = turn)))
            return turn
        }
        fun lookup(turn: String, read: Boolean = false, peer: InboxDestination = destination) =
            VoicePriorTask.load(context, store, chat, turn, peer, read)
        try {
            val first = request(chat)
            val second = request(chat)
            val privateTurn = request(chat, recall = false)
            val question = request(chat, route.copy(answerOnly = true))
            val unrelated = request(other)
            assertEquals(VoicePriorTask.State.REQUESTED, lookup(first)?.first?.state)
            assertTrue(db.insert(AgentTranscriptEntry(UUID.randomUUID().toString(), AgentTranscriptRole.ASSISTANT,
                "First synthetic answer", System.currentTimeMillis(), AgentFinalResponseIdentity.dedupeKey(first),
                chat, first, first)))
            assertEquals(listOf(privateTurn, second, first), store.recentVoiceTurnIds(chat))
            assertEquals(VoicePriorTask.State.REPLY, lookup(first)?.first?.state)
            assertNull(lookup(first)?.second)
            assertEquals("First synthetic answer", lookup(first, true)?.second)
            AgentTurnReceipt.voicePhase(context, chat, first, AgentPhase.FAILED)
            val failed = requireNotNull(lookup(first, true))
            assertEquals(VoicePriorTask.State.AGENT_FAILED, failed.first.state)
            assertTrue(failed.first.hasReply)
            assertEquals("First synthetic answer", failed.second)
            assertNull(lookup(second, true)?.second)
            assertNull(lookup(first, true, destination.copy(fingerprint = "other-key")))
            for (turn in listOf(privateTurn, unrelated, question)) assertNull(lookup(turn, true))
            VoiceDesktopStop.beforeDispatch(context, chat, second)
            val stopped = requireNotNull(lookup(second)).first
            assertEquals(VoicePriorTask.State.NOT_STARTED, stopped.state)
            assertFalse(stopped.needsProgress())
            assertNull(VoiceDirectObservation.read(AgentTurnReceipt.fileRow(context, chat, second)))

            val fresh = request(chat)
            val delivery = VoiceTaskRoute.delivery(chat, fresh, route.contact)
            val response = AgentConnectorResponse(delivery.sourceMessageId, route.contact, "private answer",
                chat, fresh, delivery.taskId, taskStatus = "running", statusSequence = 3)
            assertNull(AgentTurnReceipt.voiceObservation(context, response.copy(taskId = "other")))
            assertEquals(VoicePriorTask.State.REQUESTED, lookup(fresh)?.first?.state)
            AgentTurnReceipt.voiceObservation(context, response)
            AgentTurnReceipt.voiceObservation(context, response.copy(taskStatus = "queued", statusSequence = 2))
            assertEquals(VoicePriorTask.State.EXECUTING, lookup(fresh)?.first?.state)
            AgentTurnReceipt.voiceObservation(context, response.copy(taskStatus = "completed", statusSequence = 4))
            assertEquals(VoicePriorTask.State.ENDED, lookup(fresh)?.first?.state)
            assertFalse(AgentTurnReceipt.fileRow(context, chat, fresh).toString().contains("private answer"))
            assertEquals(VoicePriorTask.State.NOT_STARTED, lookup(second)?.first?.state)
            assertEquals(VoicePriorTask.State.AGENT_FAILED, lookup(first)?.first?.state)
        } finally {
            for (id in listOf(chat, other)) {
                db.deleteConversation(id)
                AgentTurnReceipt.delete(context, id)
            }
        }
    }
}

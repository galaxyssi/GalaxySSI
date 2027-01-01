package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceMessageContextTest {
    private val route = VoiceTaskRoute("desktop", "paired", "desktop", "contact", answerOnly = true)

    @Test fun onlyTheBoundPeerCanRestorePrivateMessages() {
        val row = JSONObject().put("voice_input", true).put("voice_route", route.copy(fingerprint = "key").toJson())
        assertTrue(VoiceMessageContext.samePeer(row, "desktop", "paired", "contact", "key"))
        assertFalse(VoiceMessageContext.samePeer(row, "desktop", "paired", "contact", "replacement"))
        assertFalse(VoiceMessageContext.samePeer(row, "desktop", "other", "contact", "key"))
        assertFalse(VoiceMessageContext.samePeer(row, "another", "paired", "contact", "key"))
    }

    @Test fun privateMessageIsAnswerOnlyNotARemoteCommand() {
        val id = route.newTurn(true)
        assertTrue(VoiceTaskRoute.isMessage(id))
        assertTrue(VoiceTaskRoute.isQuestion(id))
        assertFalse(VoiceTaskRoute.isDirect(id))
        assertFalse(VoiceTaskRoute.isMessage(route.newTurn()))
        assertFalse(VoiceTaskRoute.isMessage(route.copy(answerOnly = false).newTurn(true)))
        assertFalse(route.allowsTool("galaxyssi.tools.discover"))
    }

    @Test fun submittedSnapshotIncludesTranslationsAndPrivateAnswersButDoesNotAlterMinutes() {
        val context = VoiceMessageContext()
        val transcript = MeetingTranscript()
        transcript.append("Friday", 1, 2, "a")
        transcript.lines.single().translation = "vendredi"
        val frozen = context.snapshot(transcript.lines, "When?")!!
        val sent = context.submitted(route.newTurn(true), "When?", listOf("draft.pdf"))
        sent.reply = "After lunch"
        transcript.lines.single().original = "Saturday"
        assertTrue(frozen.contains("Friday") && frozen.contains("vendredi"))
        assertFalse(frozen.contains("Saturday") || frozen.contains("After lunch"))
        val updated = JSONObject(context.snapshot(transcript.lines, "And where?")!!)
        assertEquals("Saturday", updated.getJSONArray("conversation").getJSONObject(0).getString("text"))
        val prior = updated.getJSONArray("previous_messages").getJSONObject(0)
        assertEquals("After lunch", prior.getString("answer"))
        assertEquals("draft.pdf", prior.getJSONArray("files").getString(0))
        assertEquals("00:00  Saturday", MeetingSelection(transcript.lines).selected(0, 0))
        assertTrue(transcript.writtenChoices().isEmpty())
    }

    @Test fun newPeerHasNoEarlierQuestionsOrCaptions() {
        val context = VoiceMessageContext()
        val transcript = MeetingTranscript()
        transcript.append("other meeting", 1, 2, "a")
        context.submitted(route.newTurn(true), "old", emptyList()).reply = "private"
        context.reset(transcript.lines.size)
        val snapshot = context.snapshot(transcript.lines, "new")!!
        assertFalse(snapshot.contains("other meeting") || snapshot.contains("private"))
        assertTrue(context.recent().isEmpty())
        assertNull(context.snapshot(emptyList(), "\u4e00".repeat(VoiceMessageContext.MAX_BYTES / 3)))
    }

    @Test fun onlyPrivateMessagesCanIncludeExtraAttachments() {
        val message = route.newTurn(true)
        assertFalse(VoiceTaskRoute.validQuestionInput(message, 0))
        assertTrue(VoiceTaskRoute.validQuestionInput(message, 1))
        assertTrue(VoiceTaskRoute.validQuestionInput(message, MAX_AGENT_ATTACHMENTS))
        assertFalse(VoiceTaskRoute.validQuestionInput(message, MAX_AGENT_ATTACHMENTS + 1))
        assertTrue(VoiceTaskRoute.validQuestionInput(route.newTurn(), 1))
        assertFalse(VoiceTaskRoute.validQuestionInput(route.newTurn(), 2))
    }

    @Test fun oldQuestionSupportDoesNotImplyFileSupport() {
        val payload = JSONObject().put("voice_inline_v1", true).put("result_questions_v1", true)
        VoiceInlineInput.connectorStatus("composer", payload, 100)
        assertFalse(VoiceInlineInput.supportsMessages("composer", 101))
        VoiceInlineInput.connectorStatus("composer", payload.put("private_messages_v1", true), 200)
        assertTrue(VoiceInlineInput.supportsMessages("composer", 201))
        assertFalse(VoiceInlineInput.supportsMessages("composer", 600200))
        VoiceInlineInput.status("composer", false, 202)
        assertFalse(VoiceInlineInput.supportsMessages("composer", 203))
    }
}

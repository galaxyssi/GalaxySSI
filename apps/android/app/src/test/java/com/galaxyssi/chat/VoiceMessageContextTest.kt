package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceMessageContextTest {
    private val route = VoiceTaskRoute("desktop", "paired", "desktop", "contact", answerOnly = true)

    @Test fun answersStayInArrivalOrderAndUseTheSameRichBlocksAsHistory() {
        val context = VoiceMessageContext()
        val transcript = MeetingTranscript()
        val slots = MeetingTaskSlots(transcript)
        val first = context.submitted(java.util.UUID.randomUUID().toString(), "Read it", listOf("photo.jpg"))
        assertEquals(0, slots.put(first.turn, false))
        assertTrue(transcript.append("Spoken meanwhile", 100, 200, "a", "You"))
        val answer = AgentTranscriptEntry("id", AgentTranscriptRole.ASSISTANT, "81 + 29 = **110**", 3,
            conversationId = "chat", turnId = first.turn)
        val received = requireNotNull(MeetingAnswer("chat", first.turn).entry(listOf(answer), first))
        val live = VoiceAnswerBlocks.forEntry(received)
        assertTrue(live.isNotEmpty())
        val history = VoiceDisplayHistory.rows(answer, "chat", 4).single().blocks
        assertEquals(history.map { it.copy(id = "") }, live.map { it.copy(id = "") })
        assertEquals(2, slots.put(first.turn, true))
        assertTrue(transcript.append("Thanks", 300, 400, "b", "You"))
        val next = context.submitted(route.newTurn(true), "More", emptyList())
        assertEquals(4, slots.put(next.turn, false))
        assertEquals(5, slots.put(next.turn, true))
        assertEquals(2, slots.put(first.turn, true))
        assertEquals(3, slots.captionPosition(1))
        assertEquals(6, slots.size)
        assertEquals(listOf("Spoken meanwhile", "Thanks"), transcript.lines.map { it.original })
    }

    @Test fun matchingReplyRetainsReadOnlyChartAndPlainAnswersStillHaveTheirOwnRow() {
        val first = VoiceMessageContext().submitted(route.newTurn(true), "Plot it", emptyList())
        val chart = AgentRichBlock("plot", AgentRichBlockType.CHART, columns = listOf("x", "y"),
            rows = listOf(listOf("A", "1")), uri = "content://unavailable")
        val answer = AgentTranscriptEntry("id", AgentTranscriptRole.ASSISTANT, "Count", 3,
            conversationId = "chat", turnId = first.turn, richOutputJson = AgentRichContentCodec.encode(listOf(chart)))
        val received = requireNotNull(MeetingAnswer("chat", first.turn).entry(listOf(answer), first))
        val blocks = VoiceAnswerBlocks.forEntry(received)
        assertEquals(chart.rows, blocks.single { it.type == AgentRichBlockType.CHART }.rows)
        assertTrue(blocks.all { it.uri.isEmpty() && it.actions.isEmpty() })
        assertTrue(VoiceAnswerBlocks.forEntry(received.copy(richOutputJson = "")).isEmpty())
    }

    @Test fun photoWithoutTextStaysCaptionlessInBothAgentAndVoiceMemory() {
        val context = VoiceMessageContext()
        val input = context.submission(route, emptyList(), "", hasAttachments = true)!!
        assertEquals("", input.goal)
        assertNull(input.voiceRoute)
        assertNull(input.snapshot)
        val sent = context.submitted(java.util.UUID.randomUUID().toString(), input.goal, listOf("photo.jpg"))
        assertTrue(sent.attachmentOnly)
        sent.reply = "110"
        assertEquals("", context.recent().single().question)
        val previous = JSONObject(context.snapshot(emptyList(), "Why?")!!)
            .getJSONArray("previous_messages").getJSONObject(0)
        assertEquals("", previous.getString("question"))
        assertEquals("110", previous.getString("answer"))
        assertFalse(context.submitted(java.util.UUID.randomUUID().toString(), "Count", listOf("image.png")).attachmentOnly)
    }

    @Test fun aDocumentUsesOnlyExplicitInputEvenWhenMeetingExceedsVoiceSnapshotLimit() {
        val context = VoiceMessageContext()
        val longMeeting = listOf(MeetingTranscript.Line("00:01", "x".repeat(VoiceMessageContext.MAX_BYTES), 1L))
        val question = "Compare the selected files"
        assertNull(context.submission(route, longMeeting, question, hasAttachments = false))
        val input = context.submission(route, longMeeting, question, hasAttachments = true)!!
        assertEquals(question, input.goal)
        assertNull(input.voiceRoute)
        assertNull(input.snapshot)
        val text = context.submission(route, emptyList(), question, hasAttachments = false)!!
        assertEquals(route, text.voiceRoute)
        assertEquals(question, JSONObject(text.snapshot!!).getString("question"))
    }

    @Test fun realAgentTurnAndVoiceReferenceCannotSubstituteForEachOther() {
        val context = VoiceMessageContext()
        val id = java.util.UUID.randomUUID().toString()
        val sent = context.submitted(id, "Check it", listOf("photo.jpg", "table.csv"))
        assertTrue(sent.agentAttachment)
        assertFalse(VoiceTaskRoute.owns(sent.turn))
        assertTrue(VoiceTaskRoute.isMessage(sent.reference))
        assertEquals(id, sent.turn)
        val answer = MeetingAnswer("chat", id)
        val entry = AgentTranscriptEntry("id", AgentTranscriptRole.ASSISTANT, "110", 1L,
            conversationId = "chat", turnId = id)
        val wrong = listOf(entry.copy(turnId = sent.reference), entry.copy(conversationId = "other"),
            entry.copy(id = "agent-stream-one"), entry.copy(dedupeKey = "approval:one"))
        assertNull(answer.reply(wrong, sent))
        assertNull(answer.reply(listOf(entry)))
        assertNull(answer.reply(listOf(entry), context.submitted(route.newTurn(true), "Next", emptyList())))
        sent.reply = requireNotNull(answer.reply(wrong + entry, sent))
        assertEquals("110", context.recent().first().reply)
        assertTrue(context.snapshot(emptyList(), "Why?")!!.contains("110"))
    }

    @Test fun attachmentDoesNotMasqueradeAsARejectedProjectCommand() {
        val speech = VoiceProjectAdmission()
        assertFalse(speech.unrelatedToAttachmentSpeech(null))
        assertTrue(speech.unrelatedToAttachmentSpeech(100))
        speech.reset(90)
        speech.finish("Read the photo")
        assertTrue(speech.unrelatedToAttachmentSpeech(100))
        speech.reset(110)
        assertFalse(speech.unrelatedToAttachmentSpeech(100))
        speech.finish("Continue the project")
        assertFalse(speech.unrelatedToAttachmentSpeech(120))
    }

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

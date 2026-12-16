package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceConversationHistoryTest {
    private val chat = AgentConversation("same", "Example", 1, 2)
    private val user = AgentTranscriptEntry("id", AgentTranscriptRole.USER, "Topic: trains", 3, conversationId = chat.id)
    private val voice = user.copy(role = AgentTranscriptRole.PROCESS, dedupeKey = "meeting-caption:chat:a:0",
        text = "You · 00:03  Which train?\n哪趟车？\n\nGalaxySSI · 00:05  Train 8\n\n00:09  meeting only")

    @Test fun restoresOriginalTurnsWithoutTranslationOrUnrelatedData() {
        val entries = listOf(user, voice, user.copy(conversationId = "other"), user.copy(sourceConversationId = "other"),
            voice.copy(dedupeKey = "meeting-caption:b:0"), user.copy(dedupeKey = "approval:abc"),
            user.copy(id = "agent-stream-preview-1"), user.copy(role = AgentTranscriptRole.PROCESS),
            voice.copy(text = "你 · 10:05  明天几点？\nWhat time tomorrow?"))
        val result = VoiceConversationHistory.recent(chat, entries)
        assertEquals(listOf("user", "user", "assistant", "user"), result.map { it.role })
        assertEquals(listOf("Topic: trains", "Which train?", "Train 8", "明天几点？"), result.map { it.text })
    }

    @Test fun reconnectKeepsConversationButDoesNotResendTaskBodiesOrFileReceipts() {
        val reply = user.copy(role = AgentTranscriptRole.ASSISTANT)
        val entries = listOf(user, voice, reply.copy(turnId = "rtvoice-original", text = "Private mail"),
            user.copy(turnId = "rtvoice-answer-1", text = "Reviewed request"),
            reply.copy(turnId = "rtvoice-answer-1", text = "Private explanation"),
            reply.copy(dedupeKey = "desktop-return:file", text = "Private filename"),
            reply.copy(text = "Ordinary chat"))
        assertEquals(listOf("Topic: trains", "Which train?", "Train 8", "Ordinary chat"),
            VoiceConversationHistory.recent(chat, entries).map { it.text })
    }

    @Test fun privatePausedAndArchivedConversationsNeverSupplyHistory() {
        for (item in listOf(chat.copy(privateMode = true), chat.copy(trackingPaused = true),
            chat.copy(status = AgentConversationStatus.ARCHIVED))) {
            assertTrue(VoiceConversationHistory.recent(item, listOf(user, voice)).isEmpty())
        }
    }

    @Test fun newestTurnsWinAndSecretsAreRedacted() {
        val inputs = (1..30).map { user.copy(text = "Question $it") }
        val items = VoiceConversationHistory.recent(chat, inputs + user.copy(text = "password=hidden"))
        assertEquals(16, items.size)
        assertEquals("Question 16", items.first().text)
        assertFalse(items.last().text.contains("hidden"))
        val large = VoiceConversationHistory.recent(chat, List(20) { user.copy(text = "a".repeat(1500)) })
        assertEquals(6000, large.sumOf { it.text.length })
    }

    @Test fun bilingualDirectionIsLocalToEachUtterance() {
        assertEquals(true, MeetingTranscript.chineseSource("请介绍一下 GalaxySSI 的 API。"))
        assertEquals(false, MeetingTranscript.chineseSource("What does 你好 mean in English?"))
        assertEquals(true, MeetingTranscript.chineseSource("请看 https://example.org/document/index/1"))
        assertEquals(false, MeetingTranscript.chineseSource("Thank you!"))
        assertNull(MeetingTranscript.chineseSource("12:30 ..."))
    }
}

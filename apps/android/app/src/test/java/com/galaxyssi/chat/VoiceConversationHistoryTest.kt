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

    @Test fun reconnectIncludesSentMessagesAndAnswersButNotOtherVoiceTurns() {
        val id = VoiceTaskRoute("desktop", "route", "desktop", "contact", true).newTurn(true)
        val entries = listOf(
            user.copy(turnId = id, text = "My typed question"),
            user.copy(turnId = id, text = "Private answer", role = AgentTranscriptRole.ASSISTANT),
            user.copy(turnId = "rtvoice-answer-previous", text = "Unrelated reviewed excerpt"),
            user.copy(turnId = "rtvoice-direct-task", text = "Unrelated task"))
        assertTrue(VoiceConversationHistory.recent(chat, entries).isEmpty())
        val turns = VoiceConversationHistory.recent(chat, entries, includeMessage = { it == id })
        assertEquals(listOf("My typed question", "Private answer"), turns.map { it.text })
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
        assertTrue(items.first().text.contains("Question 16"))
        assertEquals((17..30).map { "Question $it" }, items.drop(1).dropLast(1).map { it.text })
        assertFalse(items.last().text.contains("hidden"))
        val large = VoiceConversationHistory.recent(chat, List(20) { user.copy(text = "a".repeat(1500)) })
        assertTrue(large.sumOf { it.text.length } in 4801..6000)
        assertEquals(List(4) { 1200 }, large.takeLast(4).map { it.text.length })
    }

    @Test fun reconnectIncludesSummaryEarlyDecisionsAndRecentCorrectionsAcrossPages() {
        val earlier = voice.copy(text = "你 · 00:00  讨论研讨会\n\nGalaxySSI · 00:03  结论是选蓝厅。\nTranslation")
        val middle = (1..80).map { user.copy(text = "记录 $it") }
        val latest = voice.copy(text = "你 · 11:56  地点改为绿厅。\n\nGalaxySSI · 12:01  绿厅，周五见。")
        val items = VoiceConversationHistory.recent(chat.copy(summary = "预算 2000，password=private"),
            listOf(latest), sequenceOf(middle, listOf(earlier)))
        assertTrue(items.size <= 16)
        assertEquals("assistant", items.first().role)
        assertTrue(items.first().text.contains("预算 2000"))
        assertTrue(items.first().text.contains("结论是选蓝厅。"))
        assertFalse(items.any { "Translation" in it.text || "private" in it.text })
        assertEquals(listOf("地点改为绿厅。", "绿厅，周五见。"), items.takeLast(2).map { it.text })
        assertEquals(listOf("user", "assistant"), items.takeLast(2).map { it.role })
    }

    @Test fun previousSummaryOnlyAndNoHistoryBothWork() {
        assertTrue(VoiceConversationHistory.recent(chat, emptyList()).isEmpty())
        val summary = chat.copy(summary = "Review is due Friday")
        assertTrue(VoiceConversationHistory.recent(summary, emptyList()).single().text.contains(summary.summary))
        for (hidden in listOf(summary.copy(privateMode = true), summary.copy(trackingPaused = true),
            summary.copy(status = AgentConversationStatus.ARCHIVED))) {
            val unused = sequence<List<AgentTranscriptEntry>> { fail("Private history must not be scanned") }
            assertTrue(VoiceConversationHistory.recent(hidden, listOf(user), unused).isEmpty())
        }
    }

    @Test fun recapDoesNotBypassTheOriginalDisclosureRules() {
        val excluded = listOf(
            voice.copy(dedupeKey = "meeting-caption:meeting:0", text = "你 · 00:00  决定: secretMeeting"),
            user.copy(turnId = "rtvoice-abc", text = "决定: secretTask"),
            user.copy(sourceConversationId = "another", text = "决定: secretMerge"),
            user.copy(conversationId = "other", text = "决定: secretOther")
        )
        val items = VoiceConversationHistory.recent(chat.copy(summary = "secretTask"),
            List(24) { user } + voice, sequenceOf(excluded))
        assertFalse(items.any { "secret" in it.text })
        assertEquals("Train 8", items.last().text)
    }

    @Test fun captionsStillResumeAfterSeveralPagesOfUnrelatedProcessEvents() {
        val process = voice.copy(dedupeKey = "tool", text = "unrelated")
        val items = VoiceConversationHistory.recent(chat, List(100) { process },
            sequenceOf(List(100) { process }, listOf(user, voice)))
        assertEquals(listOf("Topic: trains", "Which train?", "Train 8"), items.map { it.text })
    }

    @Test fun longConclusionsAndUnicodeFitTheDesktopEnvelope() {
        val long = "x" + "\uD83D\uDE80".repeat(1200) + "结论：周二验收。"
        val old = listOf("决定：A", "改为 B", "下一步：C").map { user.copy(text = it + "项".repeat(800)) }
        val items = VoiceConversationHistory.recent(chat.copy(summary = long), old +
            List(10) { user.copy(text = long) })
        assertTrue(items.last().text.endsWith("结论：周二验收。"))
        assertTrue(items.size <= 16 && items.sumOf { it.text.length } <= 6000)
        assertTrue(items.all { it.text.length in 1..1200 && it.text.toByteArray().toString(Charsets.UTF_8) == it.text })
    }

    @Test fun decisionsSurviveEvenInTheMiddleOfLongMessagesAndPriorSummaries() {
        val padding = "示例".repeat(900)
        val original = user.copy(text = padding + "最终选定六月七日，password=hidden 。" + padding)
        val items = VoiceConversationHistory.recent(
            chat.copy(summary = padding + "项目结论是保留北区方案。" + padding), listOf(original, voice))
        assertTrue(items.first().text.contains("最终选定六月七日"))
        assertFalse(items[1].text.contains("最终选定六月七日"))
        assertTrue(items.first().text.contains("项目结论是保留北区方案"))
        assertFalse(items.any { "hidden" in it.text })
        assertEquals("Train 8", items.last().text)
    }

    @Test fun alreadyRetainedDecisionIsNotRepeatedInRecapAfterRedaction() {
        val padding = "示例".repeat(900)
        val original = user.copy(text = padding + "最终选定六月七日，password=hidden。" + padding)
        val items = VoiceConversationHistory.recent(chat, listOf(original))
        assertTrue(items.single().text.contains("最终选定六月七日"))
        assertFalse(items.single().text.contains("hidden"))
    }

    @Test fun bilingualDirectionIsLocalToEachUtterance() {
        assertEquals(true, MeetingTranscript.chineseSource("请介绍一下 GalaxySSI 的 API。"))
        assertEquals(false, MeetingTranscript.chineseSource("What does 你好 mean in English?"))
        assertEquals(true, MeetingTranscript.chineseSource("请看 https://example.org/document/index/1"))
        assertEquals(false, MeetingTranscript.chineseSource("Thank you!"))
        assertNull(MeetingTranscript.chineseSource("12:30 ..."))
    }
}

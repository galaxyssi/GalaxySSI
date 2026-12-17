package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceResultSpeechTest {
    @Test fun codexAutoplayIsOncePerReplyNotOncePerAttachmentRefreshOrTap() {
        val states = mutableListOf<Pair<String, Boolean>>()
        val q = VoiceReadoutQueue { key, enabled -> states.add(key to enabled) }
        val parts = listOf("第一句", "第二句")
        assertTrue(q.addReply("r", parts, replay = false))
        assertFalse(q.addReply("r", parts, replay = false))
        assertEquals("第一句", q.segment())
        assertFalse(q.addReply("r", parts, replay = true))
        q.finishSegment(true)
        assertEquals("第二句", q.segment())
        q.finishSegment(true)
        assertTrue(q.empty)
        assertFalse(q.addReply("r", parts, replay = false))
        assertTrue(q.addReply("r", parts, replay = true))
        assertTrue(q.removeWaitingReply("r"))
        assertTrue(q.empty)
        assertEquals(listOf("r" to true, "r" to false, "r" to true, "r" to false), states)
    }

    @Test fun stoppingOneCodexReplyDropsItsTailWithoutCancellingTheNextReply() {
        val q = VoiceReadoutQueue()
        q.addReply("one", listOf("head", "tail"), replay = false)
        assertEquals("head", q.segment())
        q.addReply("two", listOf("independent"), replay = false)
        q.addReply("three", listOf("withdrawn"), replay = false)
        assertTrue(q.removeWaitingReply("three"))
        assertFalse(q.removeWaitingReply("one"))
        assertEquals("one", q.currentReply)
        q.finishSegment(false)
        assertEquals("independent", q.segment())
        q.finishSegment(true)
        assertTrue(q.empty)
        assertFalse(q.addReply("one", listOf("refresh"), replay = false))
    }

    @Test fun mutingNeverRestartsOldRepliesAndDoesNotConvertPrivatePromptsToOnlineSpeech() {
        val q = VoiceReadoutQueue()
        q.skipAutomatic("muted")
        assertFalse(q.addReply("muted", listOf("late"), replay = false))
        q.addReply("r", listOf("visible"), replay = false)
        q.add(listOf("offline"), urgent = true)
        assertNull(q.currentReply)
        assertEquals("offline", q.segment())
        q.finishSegment(true)
        assertEquals("r", q.currentReply)
        q.clear()
        assertFalse(q.addReply("r", listOf("late"), replay = false))
        assertTrue(q.addReply("muted", listOf("explicit"), replay = true))
    }

    @Test fun codexSpeechSkipsFormattingNotMeaningOrNaturalRepetitions() {
        val markdown = "**构建通过**\n- [项目报告](https://example.org/a/b)\n< / - 请继续。你好，你好"
        assertEquals("构建通过 项目报告 请继续。你好，你好", VoiceResultSpeech.codexText(markdown, "链接"))
        assertEquals("版本 0.20.57 已完成", VoiceResultSpeech.codexText("### 版本 0.20.57 <br/>已完成", "链接"))
        assertEquals("", VoiceResultSpeech.codexText("** < / - | # >", "链接"))
        assertEquals("甲 乙", VoiceResultSpeech.codexText("甲/乙", "链接"))
        assertTrue(markdown.startsWith("**"))
    }

    @Test fun matchMandarinAndEnglishLocaleVariantsWithoutSwitchingLanguages() {
        for (lang in listOf("zh", "cmn", "zho")) {
            assertTrue(VoiceResultSpeech.languageMatches("zh", lang))
            assertFalse(VoiceResultSpeech.languageMatches("en", lang))
        }
        for (lang in listOf("en", "eng")) {
            assertTrue(VoiceResultSpeech.languageMatches("en", lang))
            assertFalse(VoiceResultSpeech.languageMatches("zh", lang))
        }
        assertFalse(VoiceResultSpeech.languageMatches("zh", "yue"))
    }

    @Test fun rechecksAccessBetweenSegmentsWithoutInheritingItForOtherJobs() {
        val queue = VoiceReadoutQueue()
        var paired = true
        queue.add(listOf("start", "no longer authorized")) { paired }
        queue.add(listOf("timer finished"))
        assertTrue(queue.allowed())
        queue.finishSegment(completed = true)
        paired = false
        assertFalse(queue.allowed())
        queue.finishSegment(completed = false)
        assertTrue(queue.allowed())
        assertEquals("timer finished", queue.segment())
        queue.clear()
        assertFalse(queue.allowed())
    }

    @Test fun failedOrInterruptedResultDoesNotDropNextTaskOrReadItsOwnTail() {
        val queue = VoiceReadoutQueue()
        queue.add(listOf("first", "broken", "tail"))
        queue.add(listOf("timer finished"))
        assertEquals("first", queue.segment())
        queue.finishSegment(completed = true)
        assertEquals("broken", queue.segment())
        queue.finishSegment(completed = false)
        assertEquals("timer finished", queue.segment())
        queue.finishSegment(completed = true)
        assertTrue(queue.empty)
        queue.add(listOf("private"))
        queue.add(listOf("later"))
        queue.clear()
        assertTrue(queue.empty)
    }

    @Test fun expiryRetiresOnlyTheAutomaticReadingForThatTimer() {
        val queue = VoiceReadoutQueue()
        queue.add(listOf("mail"), automaticKey = "mail")
        queue.add(listOf("timer one started"), automaticKey = "one")
        queue.add(listOf("timer two started", "tail"), automaticKey = "two")
        queue.add(listOf("explicit replay"))
        assertEquals("mail", queue.segment())
        assertFalse(queue.removeAutomatic("one"))
        assertFalse(queue.removeAutomatic("absent"))
        queue.finishSegment(completed = true)
        assertEquals("timer two started", queue.segment())
        assertTrue(queue.removeAutomatic("two"))
        queue.finishSegment(completed = false)
        assertEquals("explicit replay", queue.segment())
        queue.finishSegment(completed = true)
        assertTrue(queue.empty)
    }

    @Test fun spokenLinksPreserveLabelsAndAdjacentSpeechButNotUrlsOrMailIds() {
        val link = "https://mail.google.com/mail/#all/abc123"
        val answer = "请看[客户回复]($link)。\n来源：$link，周五前确认。"
        assertEquals("请看客户回复。\n来源：屏幕上的链接，周五前确认。",
            VoiceResultSpeech.spokenText(answer, "屏幕上的链接"))
        assertEquals("See report and link on screen.", VoiceResultSpeech.spokenText(
            "See [report](https://example.org/item_(final)) and <$link>.", "link on screen"))
        assertEquals("link on screen", VoiceResultSpeech.spokenText(link, "link on screen"))
        assertEquals("你好，你好", VoiceResultSpeech.spokenText("你好，你好", "链接"))
    }

    @Test fun segmentsPreserveLongRepliesAndUnicode() {
        val text = "x".repeat(159) + "\uD83D\uDE00" + "中文".repeat(3200)
        val segments = VoiceResultSpeech.segments(text)
        assertEquals(text, segments.joinToString(""))
        assertTrue(segments.all { it.length <= 160 && !it.last().isHighSurrogate() })
    }

    @Test fun pausesAtSentenceBreaksAndIgnoresWhitespace() {
        val line = "开会".repeat(48) + "。"
        assertEquals(listOf(line, line), VoiceResultSpeech.segments(line + "\n" + line))
        assertTrue(VoiceResultSpeech.segments("   ").isEmpty())
    }
}

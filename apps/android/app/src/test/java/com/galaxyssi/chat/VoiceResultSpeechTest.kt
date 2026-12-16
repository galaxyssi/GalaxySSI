package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceResultSpeechTest {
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

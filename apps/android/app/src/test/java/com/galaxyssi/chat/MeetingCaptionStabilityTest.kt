package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class MeetingCaptionStabilityTest {
    @Test fun translationStaysReadableDuringGrowthButIsNotExportedForTheNewSource() {
        val transcript = MeetingTranscript()
        transcript.append("We have", 0, 100, "first")
        val line = transcript.lines.single()
        line.translation = "我们有"
        transcript.append(" an update", 120, 200, "second")
        assertNull(line.translation)
        assertEquals("我们有", line.displayTranslation)
        assertTrue(line.acceptTranslation("We have an update", "有一项更新"))
        assertEquals("有一项更新", line.translation)
        assertFalse(line.acceptTranslation("We have", "过时结果"))
        assertEquals("有一项更新", line.displayTranslation)
        transcript.append(". Next slide", 220, 310, "third")
        assertEquals(2, transcript.lines.size)
        assertNull(line.translation)
        assertEquals("有一项更新", line.displayTranslation)
        assertNull(transcript.lines.last().displayTranslation)
    }

    @Test fun overlappingEnglishPreviewsOnlyMoveForwardForTheSameChineseLine() {
        val line = MeetingTranscript.Line("00:04", "明天上午开会", 4000)
        assertTrue(line.acceptTranslation("明天", "Tomorrow"))
        assertTrue(line.acceptTranslation("明天上午", "Tomorrow morning"))
        assertFalse(line.acceptTranslation("明天", "Old result"))
        assertFalse(line.acceptTranslation("昨天", "Yesterday"))
        assertNull(line.translation)
        assertEquals("Tomorrow morning", line.displayTranslation)
        assertTrue(line.acceptTranslation(line.original, "We meet tomorrow morning."))
        assertEquals(line.translation, line.displayTranslation)
    }

    @Test fun languageChangesAndUntranslatedCopiesNeverRepeatTheSource() {
        val line = MeetingTranscript.Line("00:02", "OK", 2000, translation = "好的")
        line.original += " 现在开始"
        assertNull(line.displayTranslation)
        assertFalse(line.acceptTranslation("OK", "好"))
        line.translation = line.original
        assertNull(line.displayTranslation)
        line.original += "吧"
        assertNull(line.displayTranslation)
    }
}

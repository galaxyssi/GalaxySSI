package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class FloatingCaptionsTest {
    private val transcript = MeetingTranscript()
    private val captions = FloatingCaptions(transcript)

    @Test fun sentencesAndPausesFlowIntoOneBlock() {
        assertEquals(emptyList<Int>(), captions.recentIndices())
        transcript.append("Welcome", 0, 200, "1")
        assertEquals(listOf(0), captions.recentIndices())
        transcript.append(". Today", 210, 250, "2")
        assertEquals(listOf(0, 1), captions.recentIndices())
        val old = transcript.lines.first()
        val live = transcript.lines.last()
        live.translation = "今天"
        transcript.append(" we discuss", 300, 450, "3")
        assertTrue(old.acceptTranslation("Welcome.", "欢迎。"))
        assertEquals("今天", live.displayTranslation)
        assertNull(live.translation)
        assertEquals(listOf(0, 1), captions.recentIndices())
        transcript.append("Next slide", 1700, 2000, "4")
        assertEquals(listOf(0, 1, 2), captions.recentIndices())
        assertEquals("Welcome.\nToday we discuss\nNext slide", captions.block("", "").original)
    }

    @Test fun onlyLatestFourSentencesRemainAndLateTranslationDoesNotClearPreviousText() {
        transcript.append("One. Two. Three.", 0, 100, "first")
        transcript.lines.last().translation = "第一句。第二句。第三句。"
        captions.received(true, "first")
        transcript.append("Four!", 200, 300, "next")
        captions.received(true, "next")
        captions.delta("live", "Five?")
        val block = captions.block("idle", "translating")
        assertEquals("Two.\nThree.\nFour!\nFive?", block.original)
        assertEquals("第一句。\n第二句。\n第三句。", block.translated)
        transcript.lines.last().translation = "第四句！"
        captions.preview!!.translation = "第五句？"
        assertEquals("第二句。\n第三句。\n第四句！\n第五句？", captions.block("", "").translated)
        assertEquals("One. Two. Three.", transcript.lines.first().original)
    }

    @Test fun aPauseStartsAnotherLineEvenWithoutPunctuation() {
        transcript.append("It is 3.14", 0, 200, "a")
        transcript.append("Next point", 1500, 1650, "b")
        assertEquals("It is 3.14\nNext point", captions.block("", "").original)
    }

    @Test fun finalAndLiveAsrAreNotWrittenTwice() {
        transcript.append("Thank you.", 0, 10, "a")
        captions.received(true, "a")
        assertEquals(listOf(0), captions.recentIndices())
        captions.delta("b", "The")
        captions.delta("b", " results")
        val live = requireNotNull(captions.preview)
        assertEquals("The results", live.original)
        assertEquals(1, transcript.lines.size)
        transcript.append("The results are in.", 1100, 1400, "b")
        captions.received(true, "b")
        live.translation = "旧片段"
        assertNull(captions.preview)
        assertNull(transcript.lines.last().translation)
        assertEquals(listOf(0, 1), captions.recentIndices())
    }

    @Test fun changedPartialReplacesOnlyTheMatchingUnfinishedItem() {
        transcript.append("We plan", 0, 100, "a")
        transcript.append(" to fly", 110, 150, "b", partial = true)
        val line = transcript.lines.single()
        line.translation = "我们计划乘飞机"
        transcript.append(" to drive", 110, 165, "b", partial = true)
        assertNull(line.displayTranslation)
        assertTrue(transcript.append(" to drive home.", 110, 200, "b"))
        assertFalse(transcript.append(" to fly", 110, 201, "b", partial = true))
        assertEquals("We plan to drive home.", line.original)
    }

    @Test fun closelySpacedFinalAndProvisionalSentencesStaySeparate() {
        transcript.append("First", 0, 100, "one")
        captions.received(true, "one")
        captions.delta("one", "Late copy")
        assertNull(captions.preview)
        transcript.append("Second", 110, 140, "two", partial = true)
        captions.received(false, "two")
        assertEquals("First", transcript.lines.first().original)
        assertEquals(listOf(0, 1), captions.recentIndices())
        transcript.append("Second sentence.", 110, 330, "two")
        captions.received(true, "two")
        assertEquals(listOf(0, 1), captions.recentIndices())
        assertEquals("Second sentence.", transcript.lines.last().original)
    }

    @Test fun writtenMaterialAndEarlierModesNeverAppearAsCaptions() {
        transcript.append("旧模式", 0, 50, "x")
        transcript.addWritten("Private task results", 75, "Assistant")
        assertEquals(listOf(0), captions.recentIndices())
        captions.delta("y", "Partial")
        captions.newScene()
        transcript.newConnection()
        assertNull(captions.preview)
        assertEquals(emptyList<Int>(), captions.recentIndices())
        transcript.append("New session", 90, 110, "x")
        assertEquals(listOf(2), captions.recentIndices())
        transcript.boundary()
        assertEquals(listOf(2), captions.recentIndices())
    }

    @Test fun repeatedPhoneRecoveriesKeepTheCaptionTailAndTheWholeMinutesSource() {
        val watchdog = PhoneMeetingCaptionWatchdog()
        val originals = mutableListOf<String>()
        transcript.append("Earlier scene", 0, 100, "previous")
        captions.newScene()
        // Two simulated hours: one caption outage and one quiet period every ten minutes.
        repeat(12) { cycle ->
            transcript.newConnection()
            val start = cycle * 600_000L
            val recoveries = mutableListOf<Long>()
            for (ms in 0L until 600_000L step 40L) {
                val speaking = ms < 480_000
                if (speaking && ms !in 120_000L until 132_000L && ms % 2000 == 0L) {
                    val at = start + ms
                    val sentence = "New topic $at."
                    assertTrue(transcript.append(sentence, at, at + 400, "id-$ms"))
                    captions.received(true, "id-$ms")
                    watchdog.captionAdvanced()
                    val line = transcript.lines.last()
                    originals += line.time + "  " + sentence
                    line.translation = "Translated $at."
                    val block = captions.block("", "")
                    assertTrue(block.original.endsWith(sentence))
                    assertTrue(block.translated.endsWith("Translated $at."))
                    assertTrue(block.original.lines().size <= 4)
                }
                if (watchdog.shouldRecover(start + ms, speaking)) {
                    recoveries += ms
                    val before = captions.block("", "")
                    transcript.boundary()
                    transcript.newConnection()
                    watchdog.resetInput()
                    assertEquals(before, captions.block("", ""))
                }
            }
            assertEquals(listOf(123_000L), recoveries)
        }
        val selection = MeetingSelection(transcript.lines, captions.first)
        assertTrue(selection.minuteRanges().size > 1)
        assertEquals(originals, selection.minuteRanges().flatMap {
            requireNotNull(selection.selected(it.first, it.last)).lines()
        })
    }

    @Test fun phoneTabRespondsOnlyToDeliberateSwipesInTheRightDirection() {
        val drag = CaptionDrag(8, 36, phone = true)
        assertEquals(CaptionDrag.Action.NONE, drag.action(3f, 4f, false, true))
        assertEquals(CaptionDrag.Action.NONE, drag.action(32f, 1f, false, true))
        drag.reset()
        assertEquals(CaptionDrag.Action.NONE, drag.action(50f, 5f, false, false))
        assertEquals(CaptionDrag.Action.COLLAPSE, drag.action(50f, 5f, false, true))
        drag.reset()
        assertEquals(CaptionDrag.Action.NONE, drag.action(60f, 4f, true, true))
        drag.reset()
        assertEquals(CaptionDrag.Action.EXPAND, drag.action(-22f, -2f, true, true))
        drag.reset()
        assertEquals(CaptionDrag.Action.NONE, drag.action(-50f, 5f, false, true))
    }

    @Test fun verticalDragsAndOtherMeetingModesNeverDock() {
        val drag = CaptionDrag(8, 36, phone = true)
        assertEquals(CaptionDrag.Action.MOVE, drag.action(6f, 24f, false, false))
        assertEquals(CaptionDrag.Action.MOVE, drag.action(100f, 27f, false, true))
        drag.reset()
        assertEquals(CaptionDrag.Action.MOVE, drag.action(-14f, 32f, true, true))
        val other = CaptionDrag(8, 36, phone = false)
        assertEquals(CaptionDrag.Action.MOVE, other.action(94f, 3f, false, true))
    }

    @Test fun freePositionPersistsAcrossRotationAndDoesNotSnap() {
        val pos = CaptionPosition().moved(79, 120, 200, 800)
        assertEquals(79, pos.left(200))
        assertEquals(120, pos.top(800))
        assertEquals(316, pos.left(800))
        assertEquals(30, pos.top(200))
        assertEquals(pos, pos.moved(0, 0, 0, 0))
        for (x in listOf(-1, 500)) for (y in listOf(-7, 1000)) {
            val corner = pos.moved(x, y, 200, 800)
            assertEquals(x.coerceIn(0, 200), corner.left(200))
            assertEquals(y.coerceIn(0, 800), corner.top(800))
            assertEquals(pos, corner.moved(79, 120, 200, 800))
        }
    }
}

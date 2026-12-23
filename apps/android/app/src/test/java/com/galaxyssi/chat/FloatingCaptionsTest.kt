package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class FloatingCaptionsTest {
    private val transcript = MeetingTranscript()
    private val captions = FloatingCaptions(transcript)

    @Test fun newSentencePromotesOnlyItsImmediatePredecessor() {
        assertEquals(FloatingCaptions.Pairing(null, null), captions.slots())
        transcript.append("Welcome", 0, 200, "1")
        assertEquals(FloatingCaptions.Pairing(null, 0), captions.slots())
        transcript.append(". Today", 210, 250, "2")
        assertEquals(FloatingCaptions.Pairing(0, 1), captions.slots())
        val old = transcript.lines.first()
        val live = transcript.lines.last()
        live.translation = "今天"
        transcript.append(" we discuss", 300, 450, "3")
        assertTrue(old.acceptTranslation("Welcome.", "欢迎。"))
        assertEquals("今天", live.displayTranslation)
        assertNull(live.translation)
        assertEquals(FloatingCaptions.Pairing(0, 1), captions.slots())
        transcript.append("Next slide", 1700, 2000, "4")
        assertEquals(FloatingCaptions.Pairing(1, 2), captions.slots())
    }

    @Test fun finalAndLiveAsrAreNotWrittenTwice() {
        transcript.append("Thank you.", 0, 10, "a")
        captions.received(true, "a")
        assertEquals(FloatingCaptions.Pairing(0, null), captions.slots())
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
        assertEquals(FloatingCaptions.Pairing(1, null), captions.slots())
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
        assertEquals(FloatingCaptions.Pairing(0, 1), captions.slots())
        transcript.append("Second sentence.", 110, 330, "two")
        captions.received(true, "two")
        assertEquals(FloatingCaptions.Pairing(1, null), captions.slots())
        assertEquals("Second sentence.", transcript.lines.last().original)
    }

    @Test fun writtenMaterialAndEarlierModesNeverAppearAsCaptions() {
        transcript.append("旧模式", 0, 50, "x")
        transcript.addWritten("Private task results", 75, "Assistant")
        assertEquals(FloatingCaptions.Pairing(0, null), captions.slots())
        captions.delta("y", "Partial")
        captions.newScene()
        transcript.newConnection()
        assertNull(captions.preview)
        assertEquals(FloatingCaptions.Pairing(null, null), captions.slots())
        transcript.append("New session", 90, 110, "x")
        assertEquals(FloatingCaptions.Pairing(null, 2), captions.slots())
        transcript.boundary()
        assertEquals(FloatingCaptions.Pairing(2, null), captions.slots())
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

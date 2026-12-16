package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceWrittenTest {
    @Test fun onlyOriginalWrittenRowsFromThisConnectionAreEligible() {
        val call = MeetingTranscript()
        call.append("private meeting", 0, 100, "m")
        call.newConnection()
        call.append("spoken request", 101, 200, "u", "You")
        call.addWritten("list", 220, "GalaxySSI")
        call.addWritten("list", 230, "GalaxySSI")
        call.append("spoken response", 240, 300, "a", "GalaxySSI")
        call.addWritten("not selected", 310, "GalaxySSI")
        call.addWritten("sources", 320, "GalaxySSI")
        val choices = call.writtenChoices()
        assertEquals(3, choices.size)
        assertEquals("list\n\nsources", call.reviewedText(listOf(choices.last(), choices.first())))
        assertNull(call.reviewedText(emptyList()))
        assertNull(call.reviewedText(listOf(choices.first(), choices.first())))
        assertNull(call.reviewedText(listOf(MeetingTranscript.Written("00:00", "list"))))
        call.newConnection()
        call.addWritten("list", 400, "GalaxySSI")
        assertNull(call.reviewedText(listOf(choices.first())))
        assertEquals(1, call.writtenChoices().size)
        assertEquals("private meeting", call.lines.first().original)
    }

    @Test fun completeMultiPartListWithLinksHasNoImplicitLaterAdditions() {
        val call = MeetingTranscript()
        val blocks = (1..150).map { "$it. Synthetic meeting | https://example.invalid/$it" }
            .chunked(25).map { it.joinToString("\n") }
        blocks.forEachIndexed { i, s -> assertEquals(i, call.addWritten(s, 1000L * i, "GalaxySSI")) }
        val reviewed = call.writtenChoices()
        call.addWritten("unreviewed", 9000L, "GalaxySSI")
        assertEquals(blocks.joinToString("\n\n"), call.reviewedText(reviewed))
    }
}

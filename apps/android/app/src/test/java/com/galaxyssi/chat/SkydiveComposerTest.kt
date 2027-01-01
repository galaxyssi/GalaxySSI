package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class SkydiveComposerTest {
    private val composer = SkydiveComposer()

    @Test fun staleDraftOrChangedDestinationNeverInvokesTheButton() {
        val first = requireNotNull(composer.bind("thread", true))
        assertNull(composer.bind(null, true))
        assertNull(composer.bind("thread", false))
        assertNull(composer.click(first, composer.bind("dot", true)) { error("wrong thread") })
        composer.edited()
        assertNull(composer.click(first, first) { error("stale click") })
        assertNull(composer.click(first, composer.bind("thread", true)) { error("different input") })
    }

    @Test fun attachmentsAreBoundByIdentityAndNeverReadFromTheReplacement() {
        val files = mutableListOf("one")
        val before = requireNotNull(composer.bind("agent", false, files))
        files[0] = "two"
        val after = composer.bind("agent", false, files)
        assertNull(composer.click(before, after) { error("wrong file") })
        val crop = requireNotNull(composer.bind("agent", false, listOf("one" to false)))
        val original = composer.bind("agent", false, listOf("one" to true))
        assertNull(composer.click(crop, original) { error("wrong image variant") })
    }

    @Test fun oneAcceptedSubmissionPerEditIncludingSynchronousEditorClear() {
        val before = requireNotNull(composer.bind("agent", true))
        var calls = 0
        assertEquals(true, composer.click(before, before) {
            calls++
            assertNull(composer.click(before, before) { error("reentrant") })
            composer.accepted()
            true
        })
        assertNull(composer.click(before, before) { error("replay") })
        assertNull(composer.bind("agent", true))
        composer.edited()
        val fresh = requireNotNull(composer.bind("agent", true))
        assertEquals(true, composer.click(fresh, fresh) {
            calls++
            composer.edited()
            composer.accepted()
            true
        })
        assertEquals(2, calls)
    }

    @Test fun aHandledClickIsNotProofOfSubmission() {
        val before = requireNotNull(composer.bind("thread", true))
        assertEquals(false, composer.click(before, before) { true })
        assertEquals(before, composer.bind("thread", true))
    }
}

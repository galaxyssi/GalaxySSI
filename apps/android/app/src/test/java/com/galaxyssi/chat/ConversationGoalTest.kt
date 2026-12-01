package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class ConversationGoalTest {
    private val g = ConversationGoal("chat", "goal", GoalRoute("local-llm", "fixture", ""), rounds = 1, inFlight = true)
    @Test fun commandsAreExplicitAndDoNotStealRegularChat() {
        assertNull(GoalCommand.parse("/goals future"))
        assertNull(GoalCommand.parse("请解释 /goal"))
        assertEquals(GoalCommand.Status, GoalCommand.parse("/goal"))
        assertEquals(GoalCommand.Pause, GoalCommand.parse("/goal 暂停"))
        assertEquals(GoalCommand.Resume("第二段再短些"), GoalCommand.parse("/goal resume 第二段再短些"))
        assertEquals(GoalCommand.Start("写第一段\n再写第二段"), GoalCommand.parse("/goal 写第一段\n再写第二段"))
        assertEquals(GoalCommand.Help, GoalCommand.parse("/goal " + "x".repeat(4001)))
    }
    @Test fun actualWorkIsRequiredAndBudgetPausesWithoutLosingProgress() {
        val raw = """{"state":"continue","result":"提纲","next":"成稿"}"""
        val paused = g.copy(rounds = 6, allowance = 6).accept(raw)
        assertEquals(GoalPhase.PAUSED, paused.phase)
        assertEquals("提纲", paused.checkpoints.single())
        assertEquals(paused, ConversationGoal.decode(paused.json().toString()))
        assertEquals(GoalPhase.BLOCKED, g.copy(checkpoints = listOf("提纲")).accept(raw).phase)
        assertTrue(runCatching { g.accept("""{"state":"done","result":""}""") }.isFailure)
        assertTrue(runCatching { g.accept("not JSON") }.isFailure)
    }
    @Test fun unboundedGoalSurvivesRoundTripsAndStillRequiresFinalReview() {
        var goal = g
        repeat(64) { i ->
            val restored = ConversationGoal.decode(goal.json().toString())
            assertNull(restored.remainingRounds)
            goal = restored.copy(rounds = i + 1, inFlight = true).accept(
                """{"state":"continue","result":"Checked timetable row $i","next":"Check the next row"}""")
            assertEquals(GoalPhase.RUNNING, goal.phase)
        }
        assertEquals(16, goal.checkpoints.size)
        val review = goal.copy(rounds = 65, inFlight = true).accept("""{"state":"done","result":"Checked all rows"}""")
        val paused = ConversationGoal.decode(review.copy(phase = GoalPhase.PAUSED).json().toString())
        val resumed = paused.resume("Check the totals", bounded = false)
        assertNull(resumed.allowance)
        assertEquals(paused.id, resumed.id)
        assertEquals(paused.route, resumed.route)
        assertEquals(paused.rounds, resumed.rounds)
        assertEquals(paused.checkpoints, resumed.checkpoints)
        assertTrue(resumed.generation > paused.generation && resumed.review && !resumed.inFlight)
        assertFalse(resumed.terminal)
        val final = resumed.copy(inFlight = true, rounds = 66).accept("""{"state":"verified","result":"","next":""}""")
        assertEquals(GoalPhase.DONE, final.phase)
        assertTrue(runCatching { final.resume("", bounded = false) }.isFailure)
        assertTrue(runCatching { paused.copy(phase = GoalPhase.STOPPED).resume("", bounded = false) }.isFailure)
    }

    @Test fun existingFiniteGrantsAreNotSilentlyWidenedOrReplenished() {
        val legacy = ConversationGoal.decode(g.json().put("allowance", 6).toString())
        val blocked = legacy.copy(rounds = 3).accept("""{"state":"blocked","next":"Provide the timetable"}""")
        assertEquals(3, blocked.remainingRounds)
        assertEquals(6, blocked.resume("Timetable supplied", bounded = true).allowance)
        val paused = legacy.copy(rounds = 6).accept("""{"state":"done","result":"Totals"}""")
        assertEquals(GoalPhase.PAUSED, paused.phase)
        assertTrue(paused.review)
        val reopened = ConversationGoal.decode(paused.json().toString())
        assertEquals(0, reopened.remainingRounds)
        assertEquals(6, reopened.resume("", bounded = true).remainingRounds)
        assertNull(reopened.resume("", bounded = false).remainingRounds)
    }

    @Test fun missingOrMalformedBudgetIsNotUnboundedConsent() {
        assertTrue(runCatching { ConversationGoal.decode(g.json().apply { remove("allowance") }.toString()) }.isFailure)
        for (invalid in listOf(-1, "null", false, 1.5)) {
            assertTrue(runCatching { ConversationGoal.decode(g.json().put("allowance", invalid).toString()) }.isFailure)
        }
    }

    @Test fun restoredGrantControlsOnlyTheRemainingRoundsFieldInTheModelPrompt() {
        val review = g.copy(rounds = 60, review = true, checkpoints = listOf("Timetable checked"))
        fun prompt(allowance: Int?) = ConversationGoalRunner.checkpointPrompt(
            ConversationGoal.decode(review.copy(allowance = allowance).json().toString()))
        val unbounded = prompt(null)
        assertFalse(unbounded.has("remaining_rounds"))
        assertEquals("Timetable checked", unbounded.getJSONArray("checkpoints").getString(0))
        for ((limit, remaining) in listOf(63 to 3, 60 to 0)) {
            val bounded = prompt(limit)
            assertEquals(remaining, bounded.getInt("remaining_rounds"))
            bounded.remove("remaining_rounds")
            assertEquals(unbounded.keys().asSequence().toSet(), bounded.keys().asSequence().toSet())
            for (key in unbounded.keys()) assertEquals(unbounded.get(key).toString(), bounded.get(key).toString())
        }
    }
    @Test fun approvalCannotBeSubstitutedWithACompletedResult() {
        val waiting = g.accept("""{"state":"blocked","result":"","next":"请提供原文"}""")
        assertEquals(GoalPhase.BLOCKED, waiting.phase)
        assertEquals("请提供原文", waiting.next)
        assertFalse(waiting.terminal)
        val candidate = g.accept("""{"state":"done","result":"完整成果"}""")
        assertFalse(candidate.terminal); assertTrue(candidate.review)
        val verified = """{"state":"verified","result":"","next":""}"""
        assertTrue(runCatching { g.accept(verified) }.isFailure)
        assertTrue(candidate.copy(inFlight = true).accept(verified).terminal)
    }
}

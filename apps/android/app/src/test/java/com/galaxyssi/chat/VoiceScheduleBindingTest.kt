package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceScheduleBindingTest {
    private val pin = VoiceScheduleBinding("chat", "agent", "computer", "route", "codex", "a".repeat(64))
    private val request = VoiceProposal("proposal", "agent", "每天早上八点，汇总今天的科技新闻")
    private val task = AgentProactiveTask(name = "News", trigger = AgentProactiveTrigger(
        AgentProactiveTriggerKind.CRON, "0 8 * * *"), action = pin.bind(AgentProactiveAction(
        AgentProactiveActionKind.AGENT, targetId = "conversation", conversationId = "chat", prompt = "Public news")))

    @Test fun reviewedClockAndPromptAreExactlyWhatTheHostWillSave() {
        val command = requireNotNull(VoiceScheduleBinding.command(request))
        assertEquals("每天早上八点", command.scheduleText)
        assertEquals("0 8 * * *", command.trigger?.cron)
        assertEquals("汇总今天的科技新闻", command.prompt)
        assertTrue(command.createNew)
        assertTrue(pin.permits(command.prompt, null))
        val english = VoiceScheduleBinding.command(request.copy(goal = "daily 08:00, Review public AI news"))
        assertEquals(command.trigger, english?.trigger)
        assertEquals("Review public AI news", english?.prompt)
        assertEquals(english, VoiceScheduleBinding.command(request.copy(goal = "every day at 08:00, Review public AI news")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "every day at 8, review public news")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "daily 08:00 pm, news")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "daily 08:000, news")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "daily 81:00, news")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "daily 08:00, ")))
        assertNull(VoiceScheduleBinding.command(request.copy(goal = "daily 08:00, every 2 hours, news")))
        assertNull(VoiceScheduleBinding.command(request.copy(needsDisplay = true)))
        assertNull(VoiceScheduleBinding.command(request.copy(resultOf = "earlier")))
        assertFalse(VoiceDelegationLexicon.recurring.containsMatchIn("Check every email from yesterday"))
    }

    @Test fun anOrdinaryVoiceTurnDoesNotGrantRecurringWorkOrCarryPrivateAuthority() {
        for (target in listOf("desktop", "phone", "agent")) {
            val route = VoiceTaskRoute("computer", "route", target, "codex")
            assertFalse(route.allowsTool(AgentScheduleNativeTools.MANAGE))
            assertFalse(route.allowsTool(AgentScheduleNativeTools.LIST))
        }
        for (prompt in listOf("Read Gmail", "Read my WeChat messages", "Delete the file",
            "查我的订单", "Read an attachment", "帮我查项目目录", "Send the summary to a client")) {
            assertFalse(prompt, pin.permits(prompt, null))
        }
        assertFalse(pin.copy(target = "phone").permits("Review public news", null))
    }

    @Test fun anOmittedOrChangedCadenceCannotTurnIntoImmediateWork() {
        val admission = VoiceTaskAdmission()
        admission.spoken(100)
        admission.clockFinal("请帮我" + request.goal)
        for (proposed in listOf("查今天的新闻", "每天九点查询新闻")) {
            val item = request.copy(goal = proposed)
            assertEquals(request.goal, admission.schedule(item))
            assertEquals(VoiceTaskAdmission.Decision.REVIEW, admission.decide(item, 150, false, true))
        }
        admission.spoken(200)
        admission.clockFinal("查今天的新闻")
        assertNull(admission.schedule(request.copy(goal = "查今天的新闻")))
        for (text in listOf("每天早上八点汇总微信消息", "每天早上八点查今天的邮件", "每天早上八点查淘宝订单")) {
            assertFalse(VoiceScheduleBinding.eligiblePrompt(text))
            assertNull(VoiceScheduleBinding.command(request.copy(goal = text)))
        }
    }

    @Test fun staleRevisionOrAnotherConversationCannotReuseTheRoute() {
        assertEquals(pin, VoiceScheduleBinding.read(task))
        assertNotEquals(pin.copy(peer = "b".repeat(64)), VoiceScheduleBinding.read(task))
        assertTrue(runCatching {
            VoiceScheduleBinding.read(task.copy(action = task.action.copy(conversationId = "other")))
        }.isFailure)
        assertTrue(runCatching {
            VoiceScheduleBinding.read(task.copy(action = task.action.copy(argumentsJson = "{}")))
        }.isFailure)
        val run = AgentProactiveRun("run", task.taskId, 1000L, AgentProactiveRunStatus.RUNNING,
            causeJson = JSONObject().put("task_revision", task.revision).toString())
        assertTrue(VoiceScheduleBinding.matches(task, run))
        assertFalse(VoiceScheduleBinding.matches(task.copy(enabled = false), run))
        assertFalse(VoiceScheduleBinding.matches(task.copy(revision = 2), run))
        assertFalse(VoiceScheduleBinding.matches(task, run.copy(taskId = "different")))
        assertNotEquals(VoiceScheduleBinding.scope(run), VoiceScheduleBinding.scope(run.copy(runId = "next")))
    }

    @Test fun publicSourcesMustBeInTheRemoteReceiptNotJustTheModelAnswer() {
        val url = "https://example.org/paper"
        val raw = JSONObject().put("protocol", "galaxyssi.schedule-outcome.v1").put("outcome", "completed")
            .put("summary", "Study published").put("execution_device", "desktop").put("evidence", url)
        val trace = AgentResearchTrace(remote = true, sources = listOf(AgentResearchTrace.Source(url, "Paper")))
        fun result(evidence: AgentResearchTrace) = ConversationScheduleExecution.voiceOutcome(raw.toString(), true, evidence)
        assertEquals(AgentProactiveRunStatus.UNVERIFIED, result(AgentResearchTrace()).status)
        assertEquals(AgentProactiveRunStatus.UNVERIFIED, result(trace.copy(remote = false)).status)
        assertEquals(AgentProactiveRunStatus.COMPLETED, result(trace).status)
        assertTrue(result(trace).summary.endsWith(url))
        raw.put("summary", "See https://example.org/another")
        assertEquals(AgentProactiveRunStatus.UNVERIFIED, result(trace).status)
    }

    @Test fun onlyTheOriginatingLiveCallCanNarrateItsOwnReviewedRevision() {
        val live = VoiceTaskProgress("chat")
        val other = VoiceTaskProgress("chat")
        val unrelated = VoiceTaskProgress("elsewhere")
        val run = AgentProactiveRun("run", task.taskId, 123L, AgentProactiveRunStatus.COMPLETED,
            causeJson = JSONObject().put("task_revision", task.revision).toString())
        live.scheduled(task, "reviewed")
        unrelated.scheduled(task, "reviewed")
        for (call in listOf(live, other, unrelated)) call.scheduledResult(task, run, "Saved result")
        assertTrue(other.drain().isEmpty())
        assertTrue(unrelated.drain().isEmpty())
        val change = live.drain().single()
        assertEquals("reviewed", change.token)
        assertEquals("Saved result", change.text)
        assertNull(change.notice)
        val updated = task.copy(revision = 2)
        live.scheduledResult(updated, run.copy(causeJson = """{"task_revision":2}"""), "Different permission")
        assertFalse(live.hasPending)
        live.clear()
        live.scheduledResult(task, run, "After hangup")
        assertFalse(live.hasPending)
    }
}

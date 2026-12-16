package com.galaxyssi.chat

import com.galaxyssi.chat.VoiceTaskAdmission.Decision.*
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTaskAdmissionTest {
    private val gate = VoiceTaskAdmission()
    private val work = VoiceProposal("a".repeat(32), "agent", "整理今天的人工智能新闻", false)
    private fun offer(task: VoiceProposal = work, now: Long = 110L, draft: Boolean = false, focus: Boolean = true) =
        gate.decide(task, now, draft, focus)

    @Test fun correctionUsesFreshFinalSpeechOnceAndDoesNotStartAnotherTask() {
        gate.spoken(100)
        gate.clockFinal(work.goal)
        assertEquals(DIRECT, offer())
        assertEquals(null, gate.takeCorrection(111))
        gate.spoken(120)
        assertEquals(null, gate.takeCorrection(125))
        gate.clockFinal("只看昨天的，排除草拟版本。")
        gate.clockFinal("替换整个目标")
        assertEquals("只看昨天的，排除草拟版本。", gate.takeCorrection(130))
        assertEquals(null, gate.takeCorrection(131))
        assertEquals(REVIEW, offer(now = 132))
    }

    @Test fun staleOrDifferentScopeSpeechNeverAmendsTheDesktopTask() {
        for (text in listOf(" ", "删除原件", "把附件也发给他", "每天八点汇总", "启动三十秒的计时器", "a".repeat(481))) {
            gate.spoken(100)
            gate.clockFinal(text)
            assertEquals(text, null, gate.takeCorrection(110))
        }
        gate.spoken(100)
        gate.clockFinal("只看昨天的")
        assertEquals(null, gate.takeCorrection(15_101))
        gate.spoken(15_105)
        assertEquals(null, gate.takeCorrection(15_106))
    }

    @Test fun freshSpeechAdmitsIndependentTasksButNotReplayedProposals() {
        gate.spoken(100L)
        gate.clockFinal(work.goal)
        assertEquals(DIRECT, offer(draft = true))
        assertEquals(DUPLICATE, offer(work.copy(token = "b".repeat(32))))
        gate.clockFinal("整理今天的人工智能新闻，另外查找上周的报价单，发送到我的手机。")
        assertEquals(DIRECT, offer(work.copy(target = "desktop", goal = "查找上周的报价单，发送到我的手机")))
        assertEquals(REVIEW, offer(work.copy(target = "phone", goal = "设置30秒倒计时")))
        gate.spoken(120L)
        gate.clockFinal(work.goal)
        assertEquals(DIRECT, offer(now = 130L))
    }

    @Test fun timerProposalRequiresMatchingActionAndDurationAndOneFinalPerUtterance() {
        val timer = work.copy(target = "phone", goal = "设置30秒倒计时")
        gate.spoken(100L)
        assertEquals(REVIEW, offer(timer))
        gate.clockFinal("启动三十秒的计时器。")
        assertEquals(REVIEW, offer(timer.copy(goal = "设置三分钟倒计时")))
        assertEquals(REVIEW, offer(timer.copy(goal = "取消倒计时")))
        assertEquals(DIRECT, offer(timer))
        assertEquals(DUPLICATE, offer(timer.copy(goal = "启动一个30秒的计时器", token = "b".repeat(32))))
        gate.spoken(101L)
        gate.clockFinal("取消计时器")
        gate.clockFinal(timer.goal)
        assertEquals(REVIEW, offer(timer))
        assertEquals(DIRECT, offer(timer.copy(goal = "停止倒计时")))
        gate.spoken(102L)
        gate.clockFinal(timer.goal)
        assertEquals(DIRECT, offer(timer))
    }

    @Test fun controlShorthandCanOnlyRestoreAnOriginalDurationOnce() {
        val original = "取消30秒的倒计时"
        val request = work.copy(target = "phone", goal = "Cancel my timer")
        gate.spoken(100L)
        gate.clockFinal(original)
        val restored = gate.bindTimerControl(request, 110L)
        assertEquals(original, restored.goal)
        assertEquals(DIRECT, offer(restored))
        assertEquals(DUPLICATE, offer(request.copy(goal = "cancel my 30-second timer")))
        assertEquals(request, gate.bindTimerControl(request, 45_101L))
        for (goal in listOf("取消两分钟的倒计时", "暂停倒计时", "取消正在跑的计时器", "取消所有计时器")) {
            val changed = request.copy(goal = goal)
            assertEquals(changed, gate.bindTimerControl(changed, 110L))
            assertEquals(REVIEW, offer(changed))
        }
        for (changed in listOf(request.copy(needsDisplay = true), request.copy(target = "agent"),
            request.copy(resultOf = "previous"))) assertEquals(changed, gate.bindTimerControl(changed, 110L))
        gate.spoken(150L)
        assertEquals(request, gate.bindTimerControl(request, 151L))
    }

    @Test fun repeatedDurationsCannotBypassTheTimerGateAsGenericPhoneTasks() {
        val original = "设置30秒三十秒倒计时"
        gate.spoken(100L)
        gate.clockFinal(original)
        assertEquals(REVIEW, offer(work.copy(target = "phone", goal = original)))
        assertEquals(REVIEW, offer(work.copy(target = "phone", goal = "设置60秒倒计时")))
        assertEquals(null, AgentDeviceIntent.exactTimerSeconds(original))
        assertEquals(null, AgentDeviceIntent.followup("改成30秒三十秒"))
    }

    @Test fun computerGoalsDoNotRequireAnAppSpecificParserOrAuthorizePhoneTools() {
        for (goal in listOf("发送给电脑读取今天的邮件", "按客户要求比对两个版本", "Check an unfamiliar service")) {
            gate.spoken(100L)
            val item = work.copy(target = "desktop", goal = goal)
            assertEquals(REVIEW, offer(item))
            gate.clockFinal(goal)
            assertEquals(DIRECT, offer(item))
            assertEquals(DUPLICATE, offer(item.copy(token = "b".repeat(32), target = "agent")))
            assertEquals(REVIEW, offer(item.copy(target = "phone", goal = "设置30秒倒计时")))
        }
    }

    @Test fun nativeCallerCaptionCanDelegateOneOrdinaryTaskWithoutProjectOrPhoneAuthority() {
        val task = work.copy(target = "desktop", goal = "查一下今天的邮件")
        gate.desktopCaption(task.goal)
        assertEquals(REVIEW, offer(task))
        gate.spoken(100)
        gate.desktopCaption("发送给电脑读取今天的邮件")
        assertEquals(REVIEW, offer(task, focus = false))
        assertEquals(REVIEW, offer(task.copy(target = "phone", goal = "设置30秒倒计时")))
        assertEquals(REVIEW, offer(task.copy(needsDisplay = true)))
        assertEquals(REVIEW, offer(task.copy(resultOf = "c".repeat(32))))
        assertEquals(REVIEW, offer(task.copy(goal = "删除邮件")))
        assertEquals(REVIEW, offer(task.copy(goal = "继续修复代码")))
        assertEquals(REVIEW, offer(task.copy(goal = "每天早上查邮件")))
        assertEquals(REVIEW, offer(task.copy(goal = "读取附件")))
        assertEquals(null, gate.takeCorrection(130))
        assertEquals(DIRECT, offer(task, now = 3500))
        assertEquals(DUPLICATE, offer(task.copy(token = "c".repeat(32), goal = "查询邮件"), now = 3600))
        gate.clockFinal("把查邮件的任务交给电脑")
        assertEquals(DUPLICATE, offer(task, now = 3700))
        assertEquals(DUPLICATE, offer(task.copy(goal = "重新检查一下今天的邮件"), now = 3800))
    }

    @Test fun pairedTransportIsNotAnExternalRecipientAndDoesNotChangeTheGoal() {
        for (request in listOf("把这个任务发到电脑，查一下今天的邮件", "请发送到我的电脑上核对报价",
            "帮我把任务发给电脑，整理昨天的消息", "Send this task to my computer: compare the two versions")) {
            gate.spoken(100)
            gate.desktopCaption(request)
            assertEquals(request, DIRECT, offer(work.copy(target = "desktop", goal = request), now = 16_100))
        }
        for (request in listOf("发到电脑，再发给客户", "发送给电脑，删除报告", "请将文件发到客户电脑",
            "Send this task to my computer: share it with the client", "发到电脑，运行测试")) {
            gate.spoken(100)
            gate.desktopCaption(request)
            assertEquals(request, REVIEW, offer())
            gate.spoken(100)
            gate.desktopCaption(work.goal)
            assertEquals(request, REVIEW, offer(work.copy(goal = request)))
        }
    }

    @Test fun laterTaskWaitsForTheMatchingCaptionInsteadOfUsingTheFirstUtterance() {
        gate.spoken(100)
        gate.clockFinal("查询今天的邮件")
        assertEquals(DIRECT, offer(now = 200))
        val second = work.copy(token = "b".repeat(32), goal = "把今天已发送的邮件内容转发回来实时对话里")
        assertEquals(VoiceTaskAdmission.DesktopBlock.EXPIRED, gate.desktopBlock(second, 105_000))
        assertEquals(true, gate.pendingInput("2", 105_100))
        assertEquals(VoiceTaskAdmission.DesktopBlock.NO_INPUT, gate.desktopBlock(second, 105_120))
        gate.clockFinal("之前的迟到字幕")
        assertEquals(REVIEW, offer(second, 105_150))
        assertEquals(true, gate.spoken(105_800, "2"))
        assertEquals(REVIEW, offer(second, 105_820))
        gate.desktopCaption(second.goal)
        assertEquals(DIRECT, offer(second, 105_840))
        assertEquals(DUPLICATE, offer(second.copy(token = "c".repeat(32)), 105_860))
    }

    @Test fun anIntervalAloneCannotRenewSpeechOrReleaseAnotherTurnsWait() {
        gate.spoken(100)
        gate.desktopCaption(work.goal)
        assertEquals(false, gate.pendingInput("2", 250))
        assertEquals(DIRECT, offer(now = 300))
        assertEquals(true, gate.pendingInput("3", 500))
        assertEquals(false, gate.pendingInput("3", 600))
        assertEquals(REVIEW, offer(now = 650))
        assertEquals(false, gate.spoken(700, "4"))
        assertEquals(REVIEW, offer(now = 710))
        gate.clear()
        assertEquals(true, gate.pendingInput("5", 900))
        assertEquals(false, gate.spoken(8_901, "5"))
        assertEquals(REVIEW, offer(now = 8902))
        gate.clear()
        assertEquals(false, gate.pendingInput("", 10_000))
        assertEquals(false, gate.pendingInput("not-a-segment", 10_000))
    }

    @Test fun returningContentToTheCurrentCallIsNotAnExternalForward() {
        for (text in listOf("把今天已发送的邮件内容转发回来实时对话里", "把昨天发送的报价单发回当前对话",
            "把今天的发送的邮件内容转发回来实时对话里", "Forward it back to this call")) {
            gate.spoken(100)
            gate.desktopCaption(text)
            assertEquals(text, DIRECT, offer(work.copy(target = "desktop", goal = text)))
        }
        for (text in listOf("转发给客户", "转发到客户的对话里", "群发到我的手机", "转发回当前通话，再发给客户",
            "转发到当前对话群", "转发到实时对话的客户群", "群发到当前对话", "Send to this chat group",
            "转发到当前对话并删除原件", "Forward it to the group", "Send it back to this call and share with Alice")) {
            gate.spoken(100)
            gate.desktopCaption(text)
            assertEquals(text, REVIEW, offer())
            gate.spoken(100)
            gate.desktopCaption("把结果发回当前对话")
            assertEquals(text, REVIEW, offer(work.copy(goal = text)))
        }
    }

    @Test fun nativeCaptionUpdatesDoNotRestartTheEvidenceWindow() {
        assertEquals(VoiceTaskAdmission.DesktopBlock.NO_INPUT, gate.desktopBlock(work, 100))
        gate.spoken(100)
        assertEquals(VoiceTaskAdmission.DesktopBlock.INCOMPLETE, gate.desktopBlock(work, 101))
        gate.desktopCaption("发送")
        assertEquals(VoiceTaskAdmission.DesktopBlock.SCOPE, gate.desktopBlock(work, 500))
        gate.desktopCaption("发送到电脑，查询今天的邮件")
        assertEquals(null, gate.desktopBlock(work, 12_100))
        gate.desktopCaption("")
        assertEquals(REVIEW, offer(now = 12_300))
        gate.desktopCaption("发送到电脑，查询今天的邮件")
        assertEquals(DIRECT, offer(now = 45_100))
        assertEquals(VoiceTaskAdmission.DesktopBlock.EXPIRED, gate.desktopBlock(work, 45_101))
    }

    @Test fun captionDoesNotSurviveMuteNextUtteranceExpiryOrRiskyScope() {
        for (text in listOf("运行测试", "每天早上整理新闻", "分享给客户", "请删除文档", "参考草稿")) {
            gate.spoken(100)
            gate.desktopCaption(text)
            assertEquals(REVIEW, offer())
        }
        gate.spoken(100)
        gate.desktopCaption(work.goal)
        assertEquals(REVIEW, offer(now = 45_101))
        gate.spoken(500)
        assertEquals(REVIEW, offer(now = 510))
        gate.desktopCaption(work.goal)
        gate.clear()
        assertEquals(REVIEW, offer(now = 520))
        gate.spoken(600)
        gate.desktopCaption(work.goal)
        gate.clockFinal("每天早上整理新闻")
        assertEquals(REVIEW, offer(now = 620))
    }

    @Test fun aLocalTimerCanRunIndependentlyOfAnyDesktopGoal() {
        gate.spoken(100L)
        gate.clockFinal("整理文档，另外设置30秒倒计时")
        assertEquals(DIRECT, offer(work.copy(goal = "整理文档")))
        assertEquals(DIRECT, offer(work.copy(target = "phone", goal = "设置30秒倒计时")))
    }

    @Test fun noDirectAdmissionFromPlaybackBackgroundMuteOrExpiredInput() {
        assertEquals(REVIEW, offer())
        gate.spoken(100L)
        gate.clockFinal(work.goal)
        assertEquals(REVIEW, offer(focus = false))
        assertEquals(REVIEW, offer(now = 99L))
        assertEquals(REVIEW, offer(now = 45101L))
        gate.clear()
        assertEquals(REVIEW, offer())
    }

    @Test fun selectionsAndSensitiveActionsAreNotBlanketApprovals() {
        gate.spoken(100L)
        gate.clockFinal(work.goal)
        assertEquals(REVIEW, offer(work.copy(needsDisplay = true)))
        assertEquals(REVIEW, offer(work.copy(resultOf = "b".repeat(32))))
        assertEquals(REVIEW, offer(work.copy(goal = "对比两个附件"), draft = true))
        listOf("发给客户", "删除记录", "付款", "把结果发送到我的手机，然后发给张三", "清空回收站",
            "Send it to the customer", "Delete the draft", "Pay the invoice").forEach {
            assertEquals(it, REVIEW, offer(work.copy(target = "phone", goal = it)))
        }
    }
}

package com.galaxyssi.chat

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real activity, focused call dialog and native invocation. No peer, audio capture, TTS or mail provider. */
class VoiceMailReviewDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val turn = "rtvoice-" + UUID.randomUUID()
    private val destination = InboxDestination("offline-pc", "fixture-route", "fixture-fingerprint")
    private val offers = mutableListOf<String>()
    private val stopped = mutableListOf<Pair<String, VoiceMailReview.Issue>>()
    private val client = object : VoiceTaskClient {
        override val directCodex = true
        override val desktopExecutorGranted = true
        override val label = "Offline"
        override val inboxDestination = destination
        override val draft = emptyList<AgentInputAttachment>()
        override fun current() = true
        override fun taskStatus(token: String, status: String) = Unit
        override fun mailStopped(token: String, status: String, issue: VoiceMailReview.Issue) {
            if (token == "a".repeat(32)) stopped.add(status to issue)
        }
        override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                            cancelled: () -> Boolean, admitted: (String) -> Unit) {
            check(files.isEmpty() && written == null && !cancelled())
            admitted(turn)
        }
    }

    private fun invocation(chat: String) = AgentNativeToolInvocation(
        AgentNativeToolDescriptor(AgentDesktopRemoteNativeTools.CONNECTED_INBOX, "1.0.0",
            "Fixture", "Fixture", AgentNativeToolLocation.PHONE, AgentNativeJsonSchema.objectSchema(),
            AgentNativeJsonSchema.objectSchema(), AgentNativeToolRisk.LOW),
        mapOf("period" to "today", "detail" to "previews"),
        AgentNativeToolInvocationContext(conversationId = chat, turnId = turn),
        System.currentTimeMillis() + 45_000, null, AgentNativeToolCancellationToken.NONE,
        AgentNativeClock.SYSTEM, progressReporter = { _, _ -> })

    // Bind an unstarted call only in the test process. Never replace a live peer.
    private fun bind(owner: Any, name: String, value: Any?) {
        val field = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        if (value != null && name != "connected") check(field.get(owner) == null)
        field.set(owner, value)
    }

    @Test fun todaysInboxIsAskedOnceByVoiceAndOnlyAfterPlaybackCanTheUserDecline() =
        exerciseInbox(recovered = false)

    @Test fun supersededRecoveryNoticeDoesNotConsumeTheLiveQuestion() = exerciseInbox(recovered = true)

    private fun exerciseInbox(recovered: Boolean) {
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        // Match the visible tab and its ID, otherwise a normal navigation refresh ends
        // the synthetic peer while the worker is waiting. No transcript entries are saved.
        inst.runOnMainSync { host.showMainTab(PAGE_AGENT) }
        val conversation = host.agentTranscriptStore.activeConversation().id
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        var bound: AgentVoiceConversation? = null
        val proposalId = "a".repeat(32)
        fun status(detailed: Boolean, token: String = proposalId): String? {
            val id = UUID.randomUUID().toString().replace("-", "")
            var state: String? = null
            handoff.control(JSONObject().put("proposal_id", token).put("control_id", id)
                .put("operation", "status").apply { if (detailed) put("mail_status_v1", true) }) { key, value ->
                if (key == id) state = value
            }
            return state
        }
        val observed = mutableListOf<String?>()
        val readout = object : VoiceTaskReadout {
            override fun offer(token: String, body: String, replay: Boolean, review: VoiceTurnQuestion?,
                               stillAllowed: () -> Boolean): Boolean {
                if (review == null) return false
                if (!stillAllowed()) return false
                offers.add(body)
                observed.add(status(detailed = true))
                observed.add(status(detailed = false))
                observed.add(status(detailed = true, token = "b".repeat(32)))
                fun speak(id: String, words: String) = handoff.mailAnswer(JSONArray().put(id).put(words).toString())
                speak(review.id, "同意查询")
                if (!review.played(SystemClock.elapsedRealtime())) return false
                speak(review.id, "同意查询")
                review.listenerReady(SystemClock.elapsedRealtime())
                speak("stale", "同意查询")
                speak(review.id, "取消")
                return true
            }
            override fun releaseReview(review: VoiceTurnQuestion) = Unit
        }
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, conversation, dialog, client, readout)
                val voice = requireNotNull(host.agentVoiceConversation)
                val call = CodexRealtimeCall(host, conversation, dialog) {}
                bind(call, "connected", true)
                bind(call, "handoff", handoff)
                bind(voice, "realtime", call)
                bound = voice
                bind(voice, "meeting", dialog)
            }
            inst.awaitVoiceFocus { dialog }
            inst.runOnMainSync {
                assertSame(host, AppForegroundTracker.singleAgentHost())
                assertTrue(host.agentVoiceConversation?.inRealtimeChat() == true)
                assertTrue(!dialog.microphoneOff && !dialog.repliesMuted && dialog.replyGain > 0)
                handoff.spokenInput()
                handoff.offer(JSONObject().put("proposal_id", proposalId)
                    .put("target", "desktop").put("goal", "读取今天的邮件"))
                handoff.projectFinal("发送给电脑读取今天的邮件")
                assertNull(handoff.review)
                handoff.phase(turn, AgentPhase.PLANNING)
                if (recovered) {
                    handoff.entries(listOf(AgentTranscriptEntry("temporary", AgentTranscriptRole.ASSISTANT,
                        "Connection interrupted", 1, dedupeKey = "agent-recovery:planner", taskId = "planner",
                        turnId = turn, conversationId = conversation)))
                }
                handoff.phase(turn, AgentPhase.EXECUTING)
            }
            fun ask(chat: String) = AgentWindowReview.voiceMail(host, invocation(chat), destination,
                VoiceMailReview.Scope.PREVIEWS, VoiceMailReview.Timing(SystemClock::elapsedRealtime))
            assertEquals(VoiceMailReview.Decision.CALL_CHANGED, ask("unrelated"))
            assertTrue(offers.isEmpty())
            assertEquals(VoiceMailReview.Decision.DECLINE, ask(conversation))
            assertTrue(offers.single().contains(host.getString(R.string.voice_mail_yes_previews)))
            assertEquals(listOf("mail_confirming", "approval", "unknown"), observed)
            VoiceDesktopProgress.mailIssue("unrelated", turn, VoiceMailReview.Issue.LOGIN)
            VoiceDesktopProgress.mailIssue(conversation, turn, VoiceMailReview.Issue.DECLINED)
            inst.runOnMainSync {
                handoff.phase(turn, AgentPhase.FAILED)
                assertEquals(listOf("stopped" to VoiceMailReview.Issue.DECLINED), stopped)
                assertEquals("mail_declined", status(detailed = true))
                assertEquals("failed", status(detailed = false))
                assertNull(handoff.review)
                assertNull(handoff.controlReview)
                assertTrue(dialog.window!!.decorView.hasWindowFocus())
            }
        } finally {
            inst.runOnMainSync {
                bound?.let {
                    bind(it, "realtime", null)
                    if (it.meeting === dialog) bind(it, "meeting", null)
                }
                handoff.close()
                dialog.dismiss()
                host.finish()
            }
        }
    }
}

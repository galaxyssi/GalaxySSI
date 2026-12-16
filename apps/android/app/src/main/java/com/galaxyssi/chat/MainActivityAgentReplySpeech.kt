package com.galaxyssi.chat

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import com.galaxyssi.chat.ui.AgentReplySpeechButton
import com.galaxyssi.chat.ui.ParagraphSelectingTextView
import com.galaxyssi.chat.voice.tts.TtsCancelReason
import com.galaxyssi.chat.voice.tts.TtsChunkSchedulerCallbacks
import java.util.WeakHashMap

internal interface AgentReplySpeechRow {
    val replySpeechEntryId: String
    fun refreshReplySpeechFooter()
}

private object AgentReplySpeechRuntime {
    private val controllers = WeakHashMap<MainActivity, AgentReplySpeechController>()

    @Synchronized
    fun controller(activity: MainActivity): AgentReplySpeechController =
        controllers.getOrPut(activity) { AgentReplySpeechController() }
}

internal fun MainActivity.observeAgentReplySpeech(
    entries: List<AgentTranscriptEntry>
): Set<String> {
    VoiceReplyPlayback.watch(this)
    agentVoiceConversation?.onEntries(entries.filterNot { it.id.startsWith("agent-stream-preview-") })
    return applyAgentReplySpeechCommand(
        AgentReplySpeechRuntime.controller(this).observe(
            AgentReplySpeechPresentationPolicy.latestTarget(entries)
        )
    )
}

internal fun MainActivity.decorateAgentReplySpeech(
    entry: AgentTranscriptEntry,
    content: View
): View {
    if (AgentReplySpeechPresentationPolicy.target(entry) == null) return content
    val activity = this
    return object : LinearLayout(activity), AgentReplySpeechRow {
        private var footer: View? = null
        override val replySpeechEntryId: String get() = entry.id

        init {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(content)
            refreshReplySpeechFooter()
        }

        override fun refreshReplySpeechFooter() {
            val next = activity.agentReplySpeechFooter(entry, footer, content)
            if (next !== footer) {
                footer?.let(::removeView)
                next?.let(::addView)
                footer = next
            }
        }
    }
}

internal fun MainActivity.agentReplySpeechFooter(
    entry: AgentTranscriptEntry, existing: View? = null, content: View? = null
): View? {
    val target = AgentReplySpeechPresentationPolicy.target(entry) ?: return null
    val controller = AgentReplySpeechRuntime.controller(this)
    val latest = AgentReplySpeechPresentationPolicy.latestTarget(renderedAgentTranscriptSourceEntries)
    if (latest?.responseId != target.responseId && !controller.isActive(target) &&
        VoiceReplyPlayback.state.selection?.entryId != entry.id) return null

    val existingContainer = existing as? LinearLayout
    val existingButton = existingContainer?.getChildAt(0) as? AgentReplySpeechButton
    val button = (existingButton ?: AgentReplySpeechButton(this)).apply {
        tag = "agent-reply-speech:${target.responseId}"
        setPlaying(controller.isEnabled(target) || isBackgroundReplyPlaying(entry))
        setOnClickListener {
            if (target.complete) {
                if (isBackgroundReplyPlaying(entry)) VoiceReplyPlayback.stop()
                else if (controller.isEnabled(target)) {
                    notifyAgentReplySpeechRows(applyAgentReplySpeechCommand(controller.stop()))
                }
                else startBackgroundReply(VoiceReplySelection(entry.conversationId, entry.id))
                setPlaying(controller.isEnabled(target) || isBackgroundReplyPlaying(entry))
                return@setOnClickListener
            }
            VoiceReplyPlayback.stop()
            val visibleText = ConversationScheduleCardPresentation.visibleSpeechText(content)
            val command = controller.toggle(if (visibleText == null) target else target.copy(text = visibleText))
            setPlaying(controller.isEnabled(target))
            notifyAgentReplySpeechRows(command.changedEntryIds - entry.id)
            val changed = applyAgentReplySpeechCommand(command)
            setPlaying(controller.isEnabled(target))
            notifyAgentReplySpeechRows(changed - entry.id)
        }
    }
    if (existingButton != null) return existingContainer
    return LinearLayout(this).apply {
        gravity = Gravity.END
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(1) }
        addView(
            button,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        )
    }
}

internal fun MainActivity.attachAgentReplyParagraphSpeech(
    textView: android.widget.TextView,
    entry: AgentTranscriptEntry
) {
    val paragraphView = textView as? ParagraphSelectingTextView ?: return
    paragraphView.exclusiveParagraphDoubleTap = true
    paragraphView.setOnParagraphDoubleTapListener { selection ->
        val target = AgentReplySpeechPresentationPolicy.target(entry) ?: return@setOnParagraphDoubleTapListener
        if (target.complete) {
            VoiceReplySelection.fromParagraph(entry, selection.sourceText, selection.startOffset)?.let(::startBackgroundReply)
                ?: Toast.makeText(this, R.string.agent_reply_speech_failed, Toast.LENGTH_SHORT).show()
            return@setOnParagraphDoubleTapListener
        }
        VoiceReplyPlayback.stop()
        val command = AgentReplySpeechRuntime.controller(this).readFromParagraph(
            target = target,
            paragraph = selection.paragraph,
            sourceText = selection.sourceText,
            startOffset = selection.startOffset
        )
        notifyAgentReplySpeechRows(command.changedEntryIds)
        notifyAgentReplySpeechRows(applyAgentReplySpeechCommand(command))
    }
}

internal fun MainActivity.attachAgentReplySpeechStopGesture() {
    VoiceReplyPlayback.watch(this)
    agentOutputList.addOnItemTouchListener(AgentReplySpeechTouchTarget.blankTapListener(agentOutputList) {
        stopAgentReplySpeechFromOutput()
    })
}

private fun MainActivity.stopAgentReplySpeechFromOutput(): Boolean {
    if (VoiceReplyPlayback.state.playing) return VoiceReplyPlayback.stop()
    val controller = AgentReplySpeechRuntime.controller(this)
    if (!controller.isPlaying()) return false
    val command = controller.stop()
    notifyAgentReplySpeechRows(command.changedEntryIds)
    notifyAgentReplySpeechRows(applyAgentReplySpeechCommand(command))
    return true
}

private fun isBackgroundReplyPlaying(entry: AgentTranscriptEntry): Boolean = VoiceReplyPlayback.state.let {
    it.playing && it.selection?.entryId == entry.id && it.selection.conversationId == entry.conversationId
}

private fun MainActivity.startBackgroundReply(selection: VoiceReplySelection) {
    if (agentVoiceConversation?.inRealtimeChat() == true) {
        Toast.makeText(this, R.string.voice_live_return, Toast.LENGTH_SHORT).show()
        return
    }
    agentVoiceConversation?.end(preserveNews = true)
    notifyAgentReplySpeechRows(applyAgentReplySpeechCommand(AgentReplySpeechRuntime.controller(this).stop()))
    AgentRichPlaybackCoordinator.pauseAudioVideo()
    if (!VoiceReplyPlayback.start(this, selection)) {
        Toast.makeText(this, R.string.agent_reply_speech_failed, Toast.LENGTH_SHORT).show()
    }
}

internal fun MainActivity.notifyAgentReplySpeechRows(entryIds: Collection<String>) {
    if (!isAgentTranscriptAdapterInitialized()) return
    val changed = entryIds.toSet()
    if (changed.isEmpty()) return
    for (index in 0 until agentOutputList.childCount) {
        refreshAgentReplySpeechViews(agentOutputList.getChildAt(index), changed)
    }
}

internal fun MainActivity.refreshAgentReplySpeechViews(view: View, entryIds: Set<String>? = null) {
    if (view is AgentReplySpeechRow) {
        if (entryIds == null || view.replySpeechEntryId in entryIds) view.refreshReplySpeechFooter()
        return
    }
    if (view is ViewGroup) for (index in 0 until view.childCount) {
        refreshAgentReplySpeechViews(view.getChildAt(index), entryIds)
    }
}

internal fun MainActivity.applyAgentReplySpeechCommand(
    command: AgentReplySpeechCommand,
    controller: AgentReplySpeechController = AgentReplySpeechRuntime.controller(this),
    traceId: String = "",
    callbacks: TtsChunkSchedulerCallbacks? = null
): Set<String> {
    if (command.cancelSessionId.isNotBlank() &&
        progressiveTtsScheduler.snapshot().sessionId == command.cancelSessionId
    ) {
        progressiveTtsScheduler.cancel(command.cancelSessionId, TtsCancelReason.USER_STOP)
    }
    if (command.beginSessionId.isNotBlank()) {
        val sessionId = command.beginSessionId
        progressiveTtsScheduler.begin(
            sessionId,
            TtsChunkSchedulerCallbacks(
                onPlaybackStarted = { chunk ->
                    runOnUiThread {
                        if (activeProgressiveSpeechSessionId == sessionId) {
                            voiceAssistantSpeaking = true
                            callbacks?.onPlaybackStarted?.invoke(chunk)
                        }
                    }
                },
                onUnderrun = { count ->
                    runOnUiThread {
                        if (activeProgressiveSpeechSessionId == sessionId) callbacks?.onUnderrun?.invoke(count)
                    }
                },
                onFinished = { success, errorCode ->
                    runOnUiThread {
                        agentReplySpeechFeeder.clear(sessionId)
                        val ownsPlayback = activeProgressiveSpeechSessionId == sessionId
                        if (ownsPlayback) {
                            activeProgressiveSpeechSessionId = ""
                            activeProgressiveSpeechTraceId = ""
                            activeProgressiveSpeechProvider = ""
                            voiceAssistantSpeaking = false
                            releaseVoicePlaybackAudioFocus()
                        }
                        val changed = controller.disable(sessionId)
                        notifyAgentReplySpeechRows(changed)
                        if (ownsPlayback && callbacks != null) callbacks.onFinished(success, errorCode)
                        if (ownsPlayback && !success && callbacks == null) {
                            Toast.makeText(
                                this,
                                R.string.agent_reply_speech_failed,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                onCancelled = { reason ->
                    runOnUiThread {
                        agentReplySpeechFeeder.clear(sessionId)
                        val ownsPlayback = activeProgressiveSpeechSessionId == sessionId
                        if (ownsPlayback) {
                            activeProgressiveSpeechSessionId = ""
                            activeProgressiveSpeechTraceId = ""
                            activeProgressiveSpeechProvider = ""
                            voiceAssistantSpeaking = false
                            releaseVoicePlaybackAudioFocus()
                        }
                        val changed = controller.disable(sessionId)
                        notifyAgentReplySpeechRows(changed)
                        if (ownsPlayback) callbacks?.onCancelled?.invoke(reason)
                    }
                },
                onCapacityAvailable = {
                    runOnUiThread {
                        if (activeProgressiveSpeechSessionId == sessionId) {
                            agentReplySpeechFeeder.onCapacityAvailable(sessionId)
                        }
                    }
                }
            )
        )
        activeProgressiveSpeechSessionId = sessionId
        activeProgressiveSpeechTraceId = traceId
        activeProgressiveSpeechProvider = VoiceAssistantSettings.get(this).ttsProvider
        agentReplySpeechFeeder.begin(sessionId)
    }
    if (command.chunks.isNotEmpty()) {
        agentReplySpeechFeeder.offer(command.chunks.first().requestId, command.chunks)
    }
    if (command.finishSessionId.isNotBlank()) {
        agentReplySpeechFeeder.finish(command.finishSessionId)
    }
    if (command.scheduleCommitSessionId.isNotBlank()) {
        val sessionId = command.scheduleCommitSessionId
        handler.postDelayed(
            {
                val due = controller.commitDue(sessionId)
                applyAgentReplySpeechCommand(due, controller, traceId, callbacks)
            },
            AGENT_REPLY_SPEECH_COMMIT_DELAY_MILLIS
        )
    }
    return command.changedEntryIds
}

private const val AGENT_REPLY_SPEECH_COMMIT_DELAY_MILLIS = 525L

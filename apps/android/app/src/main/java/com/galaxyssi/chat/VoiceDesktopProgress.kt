package com.galaxyssi.chat

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** Per invocation. A transport queue entry never implies a Desktop acknowledgement. */
internal class VoiceDesktopProgress(private val chat: String, private val turn: String,
                                    private val onStage: ((Stage) -> Unit)? = null) {
    enum class Stage(val event: DesktopStepReceipt.Event) {
        QUEUED(DesktopStepReceipt.Event.QUEUED),
        SENT(DesktopStepReceipt.Event.SENT),
        RECEIVED(DesktopStepReceipt.Event.RECEIVED),
        EXECUTING(DesktopStepReceipt.Event.EXECUTING),
        VERIFYING(DesktopStepReceipt.Event.VERIFYING),
        UNKNOWN(DesktopStepReceipt.Event.UNKNOWN);

        val label: Int get() = if (this == QUEUED) R.string.voice_desktop_waiting else event.label
    }

    private var latest: Stage? = null
    private var lastWaitRevision = -1L
    private var tracked: String? = null
    private var closed = false
    private var transportFinished = false
    @Volatile var clock: DesktopStepClock? = null

    @Synchronized fun track(messageId: String) {
        if (closed || transportFinished || tracked != null || messageId.isBlank()) return
        if (byMessage.putIfAbsent(messageId, this) == null) tracked = messageId
    }

    @Synchronized fun close() {
        closed = true
        finishTransport()
    }

    @Synchronized fun finishTransport() {
        transportFinished = true
        tracked?.let { byMessage.remove(it, this) }
    }

    @Synchronized fun advance(stage: Stage) {
        if (transportFinished && stage <= Stage.EXECUTING) return
        if (closed || (onStage == null && !VoiceTaskRoute.owns(turn)) || stage.ordinal <= (latest?.ordinal ?: -1)) return
        latest = stage
        if (onStage != null) onStage.invoke(stage) else notify(chat, turn, stage.label)
    }

    @Synchronized fun waitingForProject(reason: String = "", revision: Long = 0L) {
        if (closed || revision <= lastWaitRevision || transportFinished || latest?.let { it > Stage.RECEIVED } == true) return
        lastWaitRevision = revision
        advance(Stage.RECEIVED)
        notify(chat, turn, when (reason) {
            "ahead" -> R.string.voice_project_queued
            "active" -> R.string.voice_project_active
            "occupied" -> R.string.voice_project_occupied
            else -> R.string.voice_project_waiting
        })
    }

    companion object {
        private val byMessage = ConcurrentHashMap<String, VoiceDesktopProgress>()

        fun publishing(messageId: String) {
            byMessage[messageId]?.clock?.publishing(android.os.SystemClock.elapsedRealtime())
        }

        fun brokerAccepted(messageId: String) {
            val progress = byMessage.remove(messageId) ?: return
            progress.clock?.acknowledged(android.os.SystemClock.elapsedRealtime())
            progress.advance(Stage.SENT)
        }

        fun queuedDirect(chat: String, turn: String, messageId: String) {
            if (listeners.isEmpty() || !VoiceTaskRoute.isDirect(turn)) return
            val progress = VoiceDesktopProgress(chat, turn)
            progress.track(messageId)
            progress.advance(Stage.QUEUED)
        }

        fun releaseDirect(chat: String, turn: String) {
            if (VoiceTaskRoute.isDirect(turn)) byMessage.values.filter {
                it.chat == chat && it.turn == turn
            }.forEach { it.close() }
        }

        val failureListeners = CopyOnWriteArraySet<(String, String, String) -> Unit>()
        fun failure(chat: String, turn: String, reason: String) {
            if (reason.isBlank() || !VoiceTaskRoute.isDirect(turn) || failureListeners.isEmpty()) return
            val safe = AgentObservationRedaction.redact(reason)
            main.post { failureListeners.forEach { it(chat, turn, safe) } }
        }

        val listeners = CopyOnWriteArraySet<(String, String, Int) -> Unit>()
        val mailListeners = CopyOnWriteArraySet<(String, String, VoiceMailReview.Issue) -> Unit>()
        val storageListeners = CopyOnWriteArraySet<(AgentTranscriptEntry) -> Unit>()
        val artifactListeners = CopyOnWriteArraySet<(String, String) -> Unit>()
        val terminalListeners = CopyOnWriteArraySet<(String, String, AgentPhase) -> Unit>()
        private val main by lazy { Handler(Looper.getMainLooper()) }
        // Signal the durable key, never broadcast a result body to other calls.
        fun terminal(chat: String, turn: String, phase: AgentPhase) {
            if (terminalListeners.isEmpty() || !VoiceTaskRoute.owns(turn) || turn.startsWith(VoiceProjectTask.PREFIX)) return
            when (phase) {
                AgentPhase.COMPLETED, AgentPhase.BLOCKED, AgentPhase.CANCELLED, AgentPhase.FAILED ->
                    main.post { terminalListeners.forEach { it(chat, turn, phase) } }
                else -> Unit
            }
        }

        fun mailIssue(chat: String, turn: String, issue: VoiceMailReview.Issue) {
            main.post { mailListeners.forEach { it(chat, turn, issue) } }
        }

        fun stored(entry: AgentTranscriptEntry) {
            main.post { storageListeners.forEach { it(entry) } }
        }

        fun notify(chat: String, turn: String, label: Int) {
            main.post { listeners.forEach { it(chat, turn, label) } }
        }
    }
}

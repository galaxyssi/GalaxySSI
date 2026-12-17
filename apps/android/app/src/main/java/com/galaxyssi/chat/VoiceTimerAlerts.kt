package com.galaxyssi.chat

import android.app.Notification
import android.content.Context
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The elapsed clock only rules out an early alert. It can never prove that a timer fired. */
internal object VoiceTimerAlerts {
    private data class Watch(val operation: AgentDeviceOperation, val earliest: Long)
    private val watches = ConcurrentHashMap<Pair<String, Int>, Watch>()
    private val checking = ConcurrentHashMap.newKeySet<String>()
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val listeners = CopyOnWriteArraySet<(AgentDeviceOperation, String, Long) -> Unit>()

    fun boot(context: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    fun observe(operation: AgentDeviceOperation, remaining: Int) {
        if (operation.status != "running" || !operation.durationVerified || !operation.dispatched ||
            !VoiceTaskRoute.owns(operation.sourceTurnId) || remaining !in 1..operation.seconds) {
            remove(operation)
            return
        }
        watches[operation.conversationId to operation.timerSlot] = Watch(operation.copy(goal = "", completionJson = ""),
            operation.timerEarliestElapsed.takeIf { it > 0 } ?: (SystemClock.elapsedRealtime() + (remaining - 1) * 1000L))
    }

    fun remove(operation: AgentDeviceOperation) {
        val key = operation.conversationId to operation.timerSlot
        val watch = watches[key] ?: return
        if (watch.operation.id == operation.id) watches.remove(key, watch)
    }

    fun notification(app: Context, posted: StatusBarNotification) {
        if (posted.packageName != AgentTimerObservation.PACKAGE ||
            posted.user != android.os.Process.myUserHandle()) return
        val note = posted.notification
        if (note.category != Notification.CATEGORY_ALARM) return
        val labels = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
            .mapNotNull { note.extras?.getCharSequence(it)?.toString() }
        val label = VoiceTimerSignal.notification(posted.packageName, note.channelId, labels) ?: return
        deliver(app, label)
    }

    fun screen(app: Context, snapshot: AccessibilityScreenSnapshot) {
        val label = VoiceTimerSignal.screen(snapshot) ?: return
        deliver(app, label)
    }

    private fun deliver(app: Context, label: String) {
        val observedAt = SystemClock.elapsedRealtime()
        if (!checking.add(label)) return
        worker.launch {
            try {
                val operation = runCatching { AgentDeviceOperationStore(app).alertTimer(label) }.getOrNull()
                    ?: return@launch
                val chat = operation.conversationId
                val key = chat to operation.timerSlot
                val watch = watches[key]
                val sameProcess = watch != null && watch.operation.id == operation.id &&
                    watch.operation.sourceTurnId == operation.sourceTurnId && watch.earliest == operation.timerEarliestElapsed
                if (!VoiceTimerSignal.eligible(operation, label, observedAt, boot(app), sameProcess)) return@launch
                val text = app.getString(R.string.voice_timer_finished, operation.seconds)
                val saved = runCatching {
                    if (!AgentTimerExecutor.finishTimer(app, operation)) return@launch
                    if (watch != null) watches.remove(key, watch)
                    val transcript = AgentTranscriptStore(app)
                    transcript.conversation(chat)?.status == AgentConversationStatus.ACTIVE &&
                        transcript.append(AgentTranscriptRole.ASSISTANT, text,
                            dedupeKey = "voice-timer-finished:" + operation.id, conversationId = chat,
                            turnId = operation.sourceTurnId, taskId = operation.sourceTurnId)
                }.getOrDefault(false)
                if (saved) withContext(Dispatchers.Main) {
                    AppForegroundTracker.singleAgentHost()?.requestAgentTranscriptWindowRefresh(chat)
                    listeners.forEach { listener -> runCatching { listener(operation, text, observedAt) } }
                }
            } finally {
                checking.remove(label)
            }
        }
    }
}

internal object VoiceTimerSignal {
    private val label = Regex("GalaxySSI-[0-9a-f]{8}")

    // A new call may announce a newly observed firing, never read an earlier phone result.
    fun canResumeAlert(row: org.json.JSONObject, destination: InboxDestination, connectedAt: Long,
                       observedAt: Long): Boolean {
        val binding = row.optJSONObject("voice_route") ?: return false
        return connectedAt > 0 && observedAt >= connectedAt && row.opt("voice_timer_alert_v1") == true &&
            row.opt("voice_input") == true && row.optLong("sent") > 0 && binding.opt("target") == "phone" &&
            binding.opt("answer_only") == false && destination.desktop.isNotBlank() && destination.route.isNotBlank() &&
            binding.opt("desktop") == destination.desktop && binding.opt("route") == destination.route &&
            binding.has("peer_digest") && VoiceTaskRoute.samePeer(binding, destination.fingerprint)
    }

    fun eligible(operation: AgentDeviceOperation, actual: String, observedAt: Long, boot: Int,
                 sameProcess: Boolean): Boolean {
        if (!label.matches(actual) || operation.label != actual || operation.kind != "timer" ||
            operation.status != "running" || !operation.durationVerified || !operation.dispatched ||
            !VoiceTaskRoute.owns(operation.sourceTurnId) || VoiceTaskRoute.isQuestion(operation.sourceTurnId) ||
            operation.timerEarliestElapsed !in 1L..observedAt) return false
        return if (boot < 0 || operation.timerBoot < 0) sameProcess else boot == operation.timerBoot
    }

    private fun singleLabel(titles: List<String>) =
        titles.map(String::trim).filter(label::matches).distinct().singleOrNull()

    fun notification(packageName: String, channel: String?, titles: List<String>): String? {
        if (packageName != AgentTimerObservation.PACKAGE ||
            channel != "notification_channel_firing_alarm_and_timer_in_dex") return null
        return singleLabel(titles)
    }

    fun screen(snapshot: AccessibilityScreenSnapshot): String? {
        if (snapshot.packageName != AgentTimerObservation.PACKAGE) return null
        val controls = snapshot.clickableElements.filter {
            it.enabled && it.viewId.startsWith(snapshot.packageName + ":id/") && "timer" in it.viewId
        }
        if (controls.any { it.viewId.endsWith("timer_pause_button") || it.viewId.endsWith("timer_resume_button") })
            return null
        val actions = controls.map { it.label.trim().lowercase() }
        if (actions.none { it in setOf("停止", "关闭", "解除", "dismiss", "stop") } ||
            actions.none { it in setOf("重新开始", "重新启动", "重启", "restart") }) return null
        return singleLabel(snapshot.visibleTexts)
    }
}

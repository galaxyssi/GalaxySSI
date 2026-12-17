package com.galaxyssi.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Called inside the same durable effect claim as a phone countdown. */
internal object VoiceClockExecutor {
    const val CHANNEL = "voice-one-time-reminders"

    fun original(app: Context, chat: String, turn: String, created: Long, zone: ZoneId): VoiceClockIntent? {
        if (chat.isBlank() || !VoiceTaskRoute.owns(turn) || VoiceTaskRoute.isQuestion(turn)) return null
        val store = AgentTranscriptStore(app)
        if (store.conversation(chat)?.let { VoicePriorTask.allowed(it) } != true) return null
        val input = store.entriesForTurn(turn).singleOrNull {
            it.role == AgentTranscriptRole.USER && it.conversationId == chat && it.sourceConversationId.isBlank()
        } ?: return null
        return VoiceClockIntent.parse("phone", input.text, false, created, zone)
    }

    fun execute(context: Context, action: AgentAction): AgentActionResult {
        val app = AppLanguage.wrap(context.applicationContext)
        fun result(status: AgentGoalEvidenceStatus, message: String) =
            AgentGoalEvidence.result(action, status, message, extra = mapOf("voice_clock" to "true"))
        fun blocked() = result(AgentGoalEvidenceStatus.BLOCKED, app.getString(R.string.voice_clock_not_set))
        val chat = action.parameters[INTERNAL_CONVERSATION_ID] ?: return blocked()
        val turn = action.parameters[INTERNAL_TURN_ID] ?: return blocked()
        val created = action.parameters["created"]?.toLongOrNull() ?: return blocked()
        val zone = ZoneId.systemDefault()
        val request = original(app, chat, turn, created, zone) ?: return blocked()
        val binding = AgentTurnReceipt.fileRow(app, chat, turn).optJSONObject("voice_route") ?: return blocked()
        if (binding.opt("target") != "phone" || binding.opt("answer_only") != false ||
            request.action().parameters.any { (key, value) -> action.parameters[key] != value } ||
            PhoneAssistantTaskControl.isReadOnly(turn)) return blocked()
        val now = System.currentTimeMillis()
        if (now - created !in 0L..30_000L || request.due - now < 10_000L) return blocked()
        val local = Instant.ofEpochMilli(request.due).atZone(zone)
        val time = DateTimeFormatter.ofPattern("HH:mm").format(local)
        if (request.alarm) {
            val alarm = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, local.hour)
                putExtra(AlarmClock.EXTRA_MINUTES, local.minute)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                putExtra(AlarmClock.EXTRA_MESSAGE, "GalaxySSI Alarm " + AgentNativeJsonCodec.sha256(turn).take(8))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // An intent does not establish that the clock stored, enabled or rang the alarm.
            return try {
                app.startActivity(alarm)
                result(AgentGoalEvidenceStatus.DISPATCHED, app.getString(R.string.voice_clock_dispatched, time))
            } catch (_: Exception) { blocked() }
        }
        val notifications = app.getSystemService(NotificationManager::class.java) ?: return blocked()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,
            app.getString(R.string.voice_once_reminders), NotificationManager.IMPORTANCE_DEFAULT))
        if (!notifications.areNotificationsEnabled() ||
            notifications.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            return result(AgentGoalEvidenceStatus.BLOCKED, app.getString(R.string.voice_once_disabled))
        // The worker has no plaintext reminder. Removal of the originating entry invalidates delivery.
        val work = OneTimeWorkRequestBuilder<VoiceOnceReminderWorker>()
            .setInputData(workDataOf("chat" to chat, "turn" to turn, "created" to created,
                "due" to request.due, "zone" to request.zone,
                "digest" to AgentNativeJsonCodec.sha256(requireNotNull(request.reminder))))
            .setInitialDelay(request.due - now, TimeUnit.MILLISECONDS).build()
        val saved = runCatching {
            val manager = WorkManager.getInstance(app)
            manager.enqueueUniqueWork("voice-once-$turn", ExistingWorkPolicy.KEEP, work)
                .result.get(5, TimeUnit.SECONDS)
            manager.getWorkInfoById(work.id).get(5, TimeUnit.SECONDS)?.state == WorkInfo.State.ENQUEUED
        }.getOrDefault(false)
        return if (saved) result(AgentGoalEvidenceStatus.VERIFIED, app.getString(R.string.voice_once_saved, time))
        else result(AgentGoalEvidenceStatus.UNKNOWN, app.getString(R.string.voice_once_unknown))
    }
}

class VoiceOnceReminderWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val chat = inputData.getString("chat") ?: return Result.failure()
        val turn = inputData.getString("turn") ?: return Result.failure()
        val created = inputData.getLong("created", 0L)
        val due = inputData.getLong("due", 0L)
        val zone = inputData.getString("zone")?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: return Result.failure()
        val now = System.currentTimeMillis()
        if (now < due) return Result.retry()
        if (due - created !in 60_000L..86_400_000L || now - due > 86_400_000L) return Result.failure()
        val app = AppLanguage.wrap(applicationContext)
        val original = VoiceClockExecutor.original(app, chat, turn, created, zone) ?: return Result.success()
        val body = original.reminder ?: return Result.failure()
        if (original.due != due || AgentNativeJsonCodec.sha256(body) != inputData.getString("digest"))
            return Result.failure()
        val text = app.getString(R.string.voice_once_due, body)
        val fresh = AgentTranscriptStore(app).append(AgentTranscriptRole.PROCESS, text,
            dedupeKey = "voice-once:$turn", conversationId = chat, turnId = turn, taskId = turn)
        if (!fresh) return Result.success()
        AppForegroundTracker.singleAgentHost()?.requestAgentTranscriptWindowRefresh(chat)
        val manager = app.getSystemService(NotificationManager::class.java) ?: return Result.success()
        if (!manager.areNotificationsEnabled()) return Result.success()
        val intent = Intent(app, MainActivity::class.java).apply {
            action = "com.galaxyssi.chat.REMINDER.$turn"
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AgentConversationWindows.CONVERSATION, chat)
        }
        val notice = Notification.Builder(app, VoiceClockExecutor.CHANNEL)
            .setContentIntent(PendingIntent.getActivity(app, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setSmallIcon(R.drawable.ic_tab_chat_filled)
            .setContentTitle(app.getString(R.string.voice_once_reminders)).setContentText(text)
            .setVisibility(Notification.VISIBILITY_SECRET).setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true).setOnlyAlertOnce(true).build()
        manager.notify("voice-once:$turn", 1, notice)
        return Result.success()
    }
}

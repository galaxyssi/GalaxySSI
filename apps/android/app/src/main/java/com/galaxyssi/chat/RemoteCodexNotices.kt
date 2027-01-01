package com.galaxyssi.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject

/** Only encrypted, authenticated Desktop events reach this receiver. No open browser is required. */
internal object RemoteCodexNotices {
    private const val CHANNEL = "codex_threads_v1"
    private const val PEER = "codex_notice_peer"
    private const val THREAD = "codex_notice_thread"
    private const val TTL_MS = 15 * 60_000L
    private val threadId = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private val eventId = Regex("[a-f0-9]{32}")

    data class Event(
        val id: String, val thread: String, val state: String, val at: Long, val title: String,
        val task: String, val detail: String, val unread: Int
    ) {
        fun compact(fallback: String) = detail.ifBlank { task.ifBlank { fallback } }

        fun expanded(taskLine: String, detailLine: String, fallback: String) =
            listOfNotNull(taskLine.takeIf { task.isNotBlank() && task != detail },
                detailLine.takeIf { detail.isNotBlank() }).joinToString("\n").ifBlank { fallback }
    }
    data class Destination(val peer: String, val thread: String) {
        fun matches(target: CodexVoiceLink.Companion.PairedTarget) = target.fullExecutor && peer == key(target)
    }

    private fun key(target: CodexVoiceLink.Companion.PairedTarget) =
        AgentNativeJsonCodec.sha256(listOf(target.desktop, target.route, target.fingerprint).joinToString("\u0000"))

    fun destination(intent: Intent): Destination? {
        val peer = intent.getStringExtra(PEER) ?: return null
        val thread = intent.getStringExtra(THREAD) ?: return null
        return Destination(peer, thread).takeIf { thread == DOT || threadId.matches(thread) }
    }

    fun parse(payload: JSONObject, now: Long): Event? {
        val thread = payload.opt("thread") as? String ?: return null
        val id = payload.opt("event_id") as? String ?: return null
        val state = payload.opt("state") as? String ?: return null
        val at = payload.optLong("issued_ms", 0)
        if (!eventId.matches(id) || thread != DOT && !threadId.matches(thread) ||
            at !in (now - TTL_MS)..(now + 120_000L) ||
            state !in setOf("input", "approval", "completed", "clear", "message") ||
            state == "message" && thread != DOT) return null
        fun field(key: String, max: Int): String {
            val raw = payload.opt(key) as? String ?: return ""
            val slice = raw.take(max * 2).dropLastWhile { it.isHighSurrogate() }
            val separator = if (key == "title") "" else " "
            val prefix = slice.replace(Regex("[\\r\\n\\t\\p{Zl}\\p{Zp}]+"), separator)
                .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()
            val end = prefix.offsetByCodePoints(0, minOf(max, prefix.codePointCount(0, prefix.length)))
            val clipped = end < prefix.length || slice.length < raw.length
            return prefix.substring(0, end).trimEnd() + if (clipped) "…" else ""
        }
        val unread = if (thread == DOT) payload.optInt("dot_unread").coerceIn(0, 9_999_999) else 0
        return Event(id, thread, state, at, field("title", 96), field("task", 160), field("detail", 480), unread)
    }

    // One slot per conversation. A delayed retry cannot replace a newer answer with an old question.
    fun accept(event: Event, last: Long) = event.at > last

    fun receive(context: Context, target: CodexVoiceLink.Companion.PairedTarget, payload: JSONObject): String? {
        val now = System.currentTimeMillis()
        val event = parse(payload, now) ?: return null
        val peer = key(target)
        val tag = AgentNativeJsonCodec.sha256(peer + ":" + event.thread)
        val seen = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        if (!accept(event, seen.getLong(tag, 0))) return event.id
        val localized = AppLanguage.wrap(context)
        val manager = localized.getSystemService(NotificationManager::class.java)
        if (event.state == "clear") {
            manager.cancel(tag, 1)
        } else if (manager.areNotificationsEnabled()) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                localized.getString(R.string.remote_codex_notifications), NotificationManager.IMPORTANCE_DEFAULT))
            val state = localized.getString(when (event.state) {
                "input" -> R.string.remote_codex_wait_input
                "approval" -> R.string.remote_codex_approval
                "completed" -> R.string.remote_codex_completed
                else -> R.string.remote_codex_new_message
            })
            val label = if (event.thread == DOT) localized.getString(R.string.remote_codex_dot_title)
                else event.title.ifBlank { localized.getString(R.string.remote_codex_untitled) }
            val fallback = if (event.unread > 0) localized.getString(R.string.remote_codex_notice_dot_unread, event.unread)
                else state
            val detailLine = when (event.state) {
                "input" -> localized.getString(R.string.remote_codex_notice_question, event.detail)
                "approval" -> localized.getString(R.string.remote_codex_notice_approval, event.detail)
                "completed" -> localized.getString(R.string.remote_codex_notice_result, event.detail)
                else -> event.detail
            }
            val expanded = event.expanded(localized.getString(R.string.remote_codex_notice_task, event.task),
                detailLine, fallback)
            val intent = Intent(context, RemoteCodexActivity::class.java)
                .setData(Uri.parse("galaxyssi://codex-notice/$tag"))
                .putExtra(PEER, peer).putExtra(THREAD, event.thread)
            val tap = PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val basic = Notification.Builder(localized, CHANNEL).setSmallIcon(R.drawable.ic_tab_chat_filled)
                .setContentTitle("Codex").setContentText(state).build()
            val notice = Notification.Builder(localized, CHANNEL).setSmallIcon(R.drawable.ic_tab_chat_filled)
                .setContentTitle("$label · $state").setContentText(event.compact(fallback))
                .setSubText("Codex · " + target.label)
                .setStyle(Notification.BigTextStyle().bigText(expanded))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(basic)
                .setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true).setContentIntent(tap)
                .setWhen(event.at).build()
            manager.notify(tag, 1, notice)
        }
        val edit = seen.edit().putLong(tag, event.at)
        seen.all.forEach { (k, value) -> if (k != tag && value is Long && value < now - TTL_MS) edit.remove(k) }
        return event.id.takeIf { edit.commit() }
    }
}

package com.galaxyssi.chat

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Only these local messages may be spoken, never model text or contents of another app. */
internal enum class SkydiveNotice(val stringId: Int) {
    IMPORTANT(R.string.skydive_notice_important),
    REPLACE(R.string.skydive_notice_replace),
    ACCESS(R.string.skydive_notice_access),
    DATA(R.string.skydive_notice_data)
}

/** Private, local notifications only. Do not cover the foreground app with a review window. */
internal class SkydivePrompt {
    class TimedOut(val notice: SkydiveNotice) : Exception()
    class Unavailable : Exception()
    private var pending: CompletableDeferred<Boolean>? = null
    var announce: ((SkydiveNotice) -> (() -> Unit)?)? = null
    val active get() = pending != null

    fun dismiss() { pending?.complete(false) }

    suspend fun confirm(context: Context, detail: String, notice: SkydiveNotice = SkydiveNotice.DATA): Boolean {
        val app = context.applicationContext
        if (active) throw Unavailable()
        val manager = app.getSystemService(NotificationManager::class.java) ?: throw Unavailable()
        if (!manager.areNotificationsEnabled()) throw Unavailable()
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            app.getString(R.string.skydive_approval_channel), NotificationManager.IMPORTANCE_LOW))
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            throw Unavailable()

        val token = UUID.randomUUID().toString()
        val action = app.packageName + ".skydive." + token
        val answer = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action || pending !== answer) return
                val unlocked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
                answer.complete(unlocked && intent.getBooleanExtra("allow", false))
            }
        }
        fun reply(allow: Boolean) = PendingIntent.getBroadcast(app, if (allow) 1 else 0,
            Intent(action).setPackage(app.packageName).putExtra("allow", allow),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val allow = reply(true)
        val deny = reply(false)
        val global = notice == SkydiveNotice.ACCESS
        val approve = Notification.Action.Builder(null,
            app.getString(if (global) R.string.skydive_enable else R.string.skydive_allow_once), allow)
        if (Build.VERSION.SDK_INT >= 31) approve.setAuthenticationRequired(true)
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_voice_call_wave)
            .setContentTitle(app.getString(if (global) R.string.skydive_global else notice.stringId))
            .setContentText(detail).setStyle(Notification.BigTextStyle().bigText(detail))
            .setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true).setOnlyAlertOnce(true)
            // The coroutine owns the timeout. System cleanup is only a fallback after process death.
            .setTimeoutAfter(TIMEOUT + 5_000L).setDeleteIntent(deny)
            .addAction(Notification.Action.Builder(null,
                app.getString(if (global) R.string.skydive_local else android.R.string.cancel), deny).build())
            .addAction(approve.build()).build()
        var release: (() -> Unit)? = null
        pending = answer
        try {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            manager.notify(token, ID, notification)
            release = announce?.invoke(notice)
            return withTimeoutOrNull(TIMEOUT) { answer.await() } ?: throw TimedOut(notice)
        } catch (_: SecurityException) {
            throw Unavailable()
        } finally {
            pending = null
            runCatching { app.unregisterReceiver(receiver) }
            allow.cancel()
            deny.cancel()
            manager.cancel(token, ID)
            release?.invoke()
        }
    }

    private companion object {
        const val CHANNEL = "skydive_approval"
        const val ID = 74830
        const val TIMEOUT = 40_000L
    }
}

package com.galaxyssi.chat

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread only. Neither the notification nor the activity carries a number or a pending call. */
class SkydiveCallPermissionActivity : Activity() {
    private fun current() = pending?.takeIf { it.token == intent.getStringExtra("request") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = current()
        if (request == null || !CodexVoiceLink.skydiveActive) return finish()
        if (savedInstanceState == null) requestPermissions(request.permissions, REQUEST)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code != REQUEST) return
        current()?.answer?.complete(grants.isNotEmpty() && grants.all { it == PackageManager.PERMISSION_GRANTED })
        finish()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) current()?.answer?.complete(false)
        super.onDestroy()
    }

    private class Request(val permissions: Array<String>) {
        val token = UUID.randomUUID().toString()
        val answer = CompletableDeferred<Boolean>()
    }

    companion object {
        private const val REQUEST = 6172
        private const val CHANNEL = "skydive_phone_access"
        private var pending: Request? = null
        internal val asking get() = pending != null

        internal suspend fun ask(host: Activity, foreground: Activity?, missing: List<String>): Boolean {
            if (pending != null || missing.isEmpty() || !CodexVoiceLink.skydiveActive) return false
            val request = Request(missing.toTypedArray())
            val intent = Intent(host, SkydiveCallPermissionActivity::class.java).putExtra("request", request.token)
            val manager = host.getSystemService(NotificationManager::class.java)
            var tap: PendingIntent? = null
            pending = request
            try {
                if (foreground?.hasWindowFocus() == true && !foreground.isFinishing) {
                    foreground.startActivity(intent)
                } else {
                    if (!manager.areNotificationsEnabled()) throw SkydivePrompt.Unavailable()
                    manager.createNotificationChannel(NotificationChannel(CHANNEL,
                        host.getString(R.string.skydive_approval_channel), NotificationManager.IMPORTANCE_HIGH))
                    if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
                        throw SkydivePrompt.Unavailable()
                    tap = PendingIntent.getActivity(host, REQUEST, intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT)
                    manager.notify(request.token, REQUEST, Notification.Builder(host, CHANNEL)
                        .setSmallIcon(R.drawable.ic_voice_call_wave).setContentTitle(host.getString(R.string.skydive))
                        .setContentText(host.getString(R.string.skydive_phone_permission)).setContentIntent(tap)
                        .setVisibility(Notification.VISIBILITY_SECRET).setLocalOnly(true)
                        .setAutoCancel(true).setTimeoutAfter(35_000).build())
                }
                return withTimeoutOrNull(35_000) { request.answer.await() } == true &&
                    missing.all { host.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
            } finally {
                pending = null
                tap?.cancel()
                if (tap != null) manager.cancel(request.token, REQUEST)
            }
        }
    }
}

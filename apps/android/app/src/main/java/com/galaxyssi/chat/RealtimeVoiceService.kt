package com.galaxyssi.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import java.util.UUID

/** Only an explicitly started live chat owns this service. Never resume recording on process restart. */
class RealtimeVoiceService : Service() {
    companion object {
        private const val CHANNEL = "realtime_voice"
        private const val ID = 74829
        private const val TOKEN = "galaxyssi_live_call"
        private const val STOP = "com.galaxyssi.chat.STOP_LIVE_CALL"
        private var owner: Lease? = null

        internal fun acquire(host: MainActivity, ready: () -> Unit, stop: () -> Unit): Boolean {
            if (owner != null) return false
            val lease = Lease(UUID.randomUUID().toString(), host.javaClass, ready, stop)
            owner = lease
            return try {
                checkNotNull(host.startForegroundService(Intent(host, RealtimeVoiceService::class.java)
                    .putExtra(TOKEN, lease.token)))
                true
            } catch (_: RuntimeException) {
                owner = null
                false
            }
        }

        internal fun release(context: Context) {
            owner = null
            context.stopService(Intent(context, RealtimeVoiceService::class.java))
        }

        internal fun consumeReturn(intent: Intent?): Boolean {
            val token = intent?.getStringExtra(TOKEN) ?: return false
            intent.removeExtra(TOKEN)
            return owner?.token == token
        }
    }

    private class Lease(val token: String, val screen: Class<out MainActivity>, var ready: (() -> Unit)?, val stop: () -> Unit)
    private var current: Lease? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val lease = owner
        if (lease == null || intent?.getStringExtra(TOKEN) != lease.token) {
            if (lease == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) {
            lease.stop()
            return START_NOT_STICKY
        }
        current = lease
        try {
            val title = getString(R.string.meeting_chat)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
            val options = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
            val open = PendingIntent.getActivity(this, ID, Intent(this, lease.screen)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(TOKEN, lease.token), options)
            val stop = PendingIntent.getService(this, ID, Intent(this, RealtimeVoiceService::class.java)
                .setAction(STOP).putExtra(TOKEN, lease.token), options)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_voice_call_wave).setContentTitle(title)
                .setContentText(getString(R.string.voice_live_return)).setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
                .addAction(Notification.Action.Builder(null, getString(R.string.meeting_stop), stop).build())
                .build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, notification)
        } catch (_: RuntimeException) {
            lease.stop()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val ready = lease.ready
        lease.ready = null
        ready?.invoke()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === owner) current?.stop?.invoke()
        current = null
        super.onDestroy()
    }
}

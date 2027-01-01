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

/** Live chat and explicitly started speakerphone captions. Never restart capture after process death. */
class RealtimeVoiceService : Service() {
    companion object {
        private const val CHANNEL = "realtime_voice"
        private const val ID = 74829
        private const val TOKEN = "galaxyssi_live_call"
        private const val STOP = "com.galaxyssi.chat.STOP_LIVE_CALL"
        private var owner: Lease? = null
        private val connected = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        internal val conversation: kotlinx.coroutines.flow.StateFlow<String?> get() = connected

        internal fun markConnected(id: String) {
            if (owner != null) connected.value = id
        }

        internal fun skydiveVideoStatus(host: MainActivity, message: Int) {
            val text = host.getText(message)
            host.agentVoiceConversation?.skydiveStatus(text)
            owner?.updateVideoStatus?.invoke(text)
        }

        internal fun acquire(host: MainActivity, ready: () -> Unit, phone: Boolean,
                             title: Int = if (phone) R.string.meeting_phone else R.string.meeting_chat,
                             stop: () -> Unit): Boolean {
            if (owner != null) return false
            val lease = Lease(UUID.randomUUID().toString(), host.javaClass, ready, phone, title, stop)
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
            connected.value = null
            owner = null
            context.stopService(Intent(context, RealtimeVoiceService::class.java))
        }

        internal fun consumeReturn(intent: Intent?): Boolean {
            val token = intent?.getStringExtra(TOKEN) ?: return false
            intent.removeExtra(TOKEN)
            return owner?.token == token
        }

        internal fun returnToMeeting(host: MainActivity): Boolean {
            val lease = owner ?: return false
            if (lease.screen != host.javaClass) return false
            return runCatching { host.startActivity(lease.returnIntent(host)) }.isSuccess
        }
    }

    private class Lease(val token: String, val screen: Class<out MainActivity>, var ready: (() -> Unit)?,
                        val phone: Boolean, val title: Int, val stop: () -> Unit) {
        var updateVideoStatus: ((CharSequence) -> Unit)? = null
        fun returnIntent(context: Context) = Intent(context, screen)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(TOKEN, token)
    }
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
            val title = getString(lease.title)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.meeting_chat), NotificationManager.IMPORTANCE_LOW))
            val options = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
            val open = PendingIntent.getActivity(this, ID, lease.returnIntent(this), options)
            val stop = PendingIntent.getService(this, ID, Intent(this, RealtimeVoiceService::class.java)
                .setAction(STOP).putExtra(TOKEN, lease.token), options)
            val builder = Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_voice_call_wave).setContentTitle(title)
                .setContentText(getString(if (lease.title == R.string.meeting_chat)
                    R.string.voice_live_return else R.string.meeting_phone_return))
                .setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_CALL)
                .setUsesChronometer(true)
            if (Build.VERSION.SDK_INT >= 31) {
                val caller = android.app.Person.Builder().setName(getString(R.string.app_name) + " · " + title)
                    .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.galaxyssi_mark))
                    .setBot(true).build()
                builder.setStyle(Notification.CallStyle.forOngoingCall(caller, stop))
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            } else {
                builder.addAction(Notification.Action.Builder(null, getString(R.string.meeting_stop), stop).build())
            }
            val notification = builder.build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification,
                if (lease.phone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(ID, notification)
            lease.updateVideoStatus = { text ->
                if (owner === lease && current === lease) runCatching {
                    getSystemService(NotificationManager::class.java)
                        .notify(ID, builder.setContentText(text).setWhen(notification.`when`).build())
                }
            }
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
        current?.updateVideoStatus = null
        if (current === owner) current?.stop?.invoke()
        current = null
        super.onDestroy()
    }
}

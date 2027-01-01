package com.galaxyssi.chat

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import java.io.ByteArrayOutputStream

/** Separate from screen OCR and recordings: no shared listeners, cache, gallery or file writes. */
class SkydiveProjectionService : Service() {
    private val worker = HandlerThread("SkydiveScreen")
    private val main = Handler(Looper.getMainLooper())
    private lateinit var capture: Handler
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var boundFrames: SkydiveFrames? = null
    private var pixels: Bitmap? = null
    private var owner: SkydiveVideo? = null
    private var indicator: Notification.Builder? = null
    private var nextIndicator = 0L
    @Volatile private var stopped = false
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = finish()
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            owner?.visibility(isVisible)
        }
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (!stopped && width > 0 && height > 0) runCatching { resize(width, height) }.onFailure { finish() }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        worker.start()
        capture = Handler(worker.looper)
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra("request", -1) ?: -1
        if (intent?.action == "stop") {
            if (owner == null || owner?.request == id) finish()
            return START_NOT_STICKY
        }
        val stream = SkydiveVideo.owner(id)
        if (stream == null || owner != null) {
            if (owner == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        owner = stream
        runCatching {
            val consent = requireNotNull(intent?.getParcelableExtra<Intent>("consent"))
            val channel = "galaxyssi_skydive_screen"
            val title = getString(if (stream.contextEnabled) R.string.skydive_video_context
                else R.string.skydive_video_sharing)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, title, NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, id,
                Intent(this, SkydiveProjectionService::class.java).setAction("stop").putExtra("request", id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val notification = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_tab_chat_filled)
                .setContentTitle(title).setOngoing(true).setShowWhen(false).setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(R.drawable.ic_scan, getString(R.string.skydive_video_stop), stop).build())
                .also { indicator = it }.build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(43012, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(43012, notification)
            val session = requireNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, consent))
            projection = session
            session.registerCallback(callback, capture)
            val size = if (Build.VERSION.SDK_INT >= 30)
                getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let { it.width() to it.height() }
            else resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            capture.post {
                if (!stopped) runCatching {
                    resize(size.first, size.second)
                    pump.run()
                }.onFailure { finish() }
            }
        }.onFailure { finish() }
        return START_NOT_STICKY
    }

    private fun resize(width: Int, height: Int, replace: Boolean = false) {
        val (w, h) = SkydiveFrames.size(width, height)
        val previous = reader
        if (!replace && previous?.width == w && previous.height == h) return
        val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val dpi = resources.displayMetrics.densityDpi
        reader = next
        try {
            val existing = display
            boundFrames = owner?.frames
            boundFrames?.live?.reset()
            val surface = if (boundFrames != null) next.surface else null
            if (existing == null) {
                display = requireNotNull(projection).createVirtualDisplay("GalaxySSI-Skydive", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, capture)
            } else {
                existing.resize(w, h, dpi)
                existing.surface = surface
            }
        } finally {
            previous?.close()
        }
    }

    // Pull only the latest available frame. The WebView acknowledges decoding before another encode.
    private val pump = object : Runnable {
        override fun run() {
            val stream = owner ?: return
            if (stopped || SkydiveVideo.owner(stream.request) !== stream ||
                !getSystemService(PowerManager::class.java).isInteractive ||
                getSystemService(KeyguardManager::class.java).isKeyguardLocked) return finish()
            val now = SystemClock.elapsedRealtime()
            if (now >= nextIndicator) {
                nextIndicator = now + 3000
                main.post {
                    if (!stopped && owner === stream) indicator?.let { notice ->
                        val status = stream.diagnostics()
                        runCatching { getSystemService(NotificationManager::class.java)
                            .notify(43012, notice.setContentText(status).build()) }
                    }
                }
            }
            var wait = 32L
            try {
                val queue = stream.frames
                if (queue !== boundFrames) {
                    // Never deliver a buffer captured during a gap to a replacement peer.
                    if (queue == null) {
                        display?.surface = null
                        boundFrames = null
                    } else reader?.let { resize(it.width, it.height, replace = true) }
                } else if (queue != null && stream.visible && queue.ready() && queue.live.needsRefresh(now)) {
                    reader?.let { resize(it.width, it.height, replace = true) }
                } else if (queue != null && stream.visible && queue.ready() && queue.live.due(now))
                    reader?.acquireLatestImage()?.use { image ->
                    val plane = image.planes.first()
                    // Account for a buffered projection image acquired after a tool call began.
                    val ageNs = System.nanoTime() - image.timestamp
                    val captured = if (ageNs in 0L..500_000_000L) now - ageNs / 1_000_000L else -1L
                    val buffer = plane.buffer
                    var signature = 1
                    for (y in 0 until image.height step maxOf(1, image.height / 32)) {
                        for (x in 0 until image.width step maxOf(1, image.width / 20)) {
                            signature = 31 * signature + buffer.getInt(y * plane.rowStride + x * plane.pixelStride)
                        }
                    }
                    queue.live.sampled(now, signature)
                    val stride = plane.rowStride / plane.pixelStride
                    val padded = pixels?.takeIf { it.width == stride && it.height == image.height } ?: run {
                        pixels?.recycle()
                        Bitmap.createBitmap(stride, image.height, Bitmap.Config.ARGB_8888).also { pixels = it }
                    }
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val frame = if (stride == image.width) padded else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                    try {
                        val bytes = ByteArrayOutputStream()
                        if (frame.compress(Bitmap.CompressFormat.JPEG, 80, bytes) && !stopped)
                            stream.deliver(queue, bytes.toByteArray(), captured)
                        wait = (67L - (SystemClock.elapsedRealtime() - now)).coerceAtLeast(1L)
                    } finally {
                        if (frame !== padded) frame.recycle()
                    }
                }
            } catch (_: Exception) {
                return finish()
            }
            if (!stopped) capture.postDelayed(this, wait)
        }
    }

    private fun finish() {
        stopped = true
        main.post {
            owner?.close(notify = true)
            stopSelf()
        }
    }

    override fun onDestroy() {
        stopped = true
        owner?.close(notify = true)
        capture.post {
            projection?.unregisterCallback(callback)
            display?.release()
            reader?.close()
            pixels?.recycle()
            projection?.stop()
            worker.quitSafely()
        }
        super.onDestroy()
    }
}

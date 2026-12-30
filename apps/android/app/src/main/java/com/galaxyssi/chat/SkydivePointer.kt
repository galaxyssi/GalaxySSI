package com.galaxyssi.chat

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import com.galaxyssi.chat.SkydiveGesture.Area
import com.galaxyssi.chat.SkydiveGesture.Point
import com.galaxyssi.chat.SkydiveGesture.Track
import kotlinx.coroutines.delay

internal fun View.skydiveBounds(): Area? {
    val rect = Rect()
    if (!getLocalVisibleRect(rect)) return null
    val pos = IntArray(2)
    getLocationOnScreen(pos)
    rect.offset(pos[0], pos[1])
    return Area(rect.left, rect.top, rect.right, rect.bottom)
}

/** A non-interactive overlay. Its tip follows the same screen coordinates as the gesture. */
internal class SkydivePointer(private val host: MainActivity) {
    private var layer: View? = null
    private var manager: WindowManager? = null
    private var animation: ValueAnimator? = null
    private var gesture: SkydiveGesture? = null
    private var elapsed = 0L
    var tip: Point? = null
        private set
    val visible get() = layer?.isShown == true && !cursor.bounds.isEmpty
    private val origin = IntArray(2)
    private val density = host.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val arrow = Path().apply {
        moveTo(0f, 0f); lineTo(2f, 19f); lineTo(7f, 14f); lineTo(12f, 23f)
        lineTo(16f, 21f); lineTo(11f, 12f); lineTo(19f, 11f); close()
    }
    private val cursor = object : Drawable() {
        override fun draw(canvas: Canvas) {
            layer?.getLocationOnScreen(origin) ?: return
            val point = tip ?: return
            val motion = gesture
            drawTip(canvas, point, true)
            if (motion != null && motion.paths.size == 2 && elapsed < motion.hold + motion.duration) {
                drawTip(canvas, motion.paths[1].at(progress(motion)), false)
            }
        }

        private fun drawTip(canvas: Canvas, point: Point, primary: Boolean) {
            canvas.save()
            canvas.translate(point.x - origin[0], point.y - origin[1])
            canvas.scale(density, density)
            paint.style = Paint.Style.FILL
            paint.color = 0x5023C8B5
            canvas.drawCircle(0f, 0f, 11f, paint)
            gesture?.let {
                val fade = ((elapsed - it.duration - it.hold) / 330f).coerceIn(0f, 1f)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f
                paint.color = Color.argb(((1 - fade) * 230).toInt(), 0, 184, 160)
                canvas.drawCircle(0f, 0f, 13f + 14f * fade, paint)
            }
            // Point inward near an edge so the tip remains exact and the arrow stays visible.
            if (primary) canvas.scale(
                if (point.x - origin[0] + 22 * density >= bounds.width()) -1f else 1f,
                if (point.y - origin[1] + 26 * density >= bounds.height()) -1f else 1f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = Color.WHITE
            if (primary) canvas.drawPath(arrow, paint) else canvas.drawCircle(0f, 0f, 5f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 107, 101)
            if (primary) canvas.drawPath(arrow, paint) else canvas.drawCircle(0f, 0f, 5f, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: android.graphics.ColorFilter?) = Unit
        @Deprecated("Deprecated in Android")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private val layout = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> resize(view) }

    private fun resize(view: View) {
        if (view.width == 0 || view.height == 0) return
        view.getLocationOnScreen(origin)
        val area = Area(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        if (tip?.let(area::contains) != true) tip = area.point(725, 540)
        if (cursor.bounds.isEmpty) view.overlay.add(cursor)
        cursor.setBounds(0, 0, view.width, view.height)
        cursor.invalidateSelf()
    }

    fun attach(view: View) {
        if (layer === view) return
        clear()
        layer = view
        view.addOnLayoutChangeListener(layout)
        resize(view)
    }

    fun global(service: GalaxySSIAccessibilityService) {
        if (manager != null && layer?.context === service && layer?.isAttachedToWindow == true) return
        clear()
        val wm = service.getSystemService(WindowManager::class.java) ?: return
        val view = View(service).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val params = SkydiveFloat.overlayParams(-1, -1).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (runCatching { wm.addView(view, params) }.isFailure) return
        attach(view)
        manager = wm
    }

    fun clear() {
        animation?.cancel()
        animation = null
        gesture = null
        val view = layer ?: return
        view.removeOnLayoutChangeListener(layout)
        view.overlay.remove(cursor)
        cursor.setBounds(0, 0, 0, 0)
        layer = null
        runCatching { manager?.removeViewImmediate(view) }
        manager = null
    }

    suspend fun moveTo(destination: Point): Boolean {
        val view = layer ?: return false
        if (!visible) return false
        animation?.cancel()
        gesture = null
        val path = Track(tip ?: return false, destination)
        val started = SystemClock.uptimeMillis()
        do {
            if (layer !== view || !visible) return false
            val t = if (path.start == destination) 1f else ((SystemClock.uptimeMillis() - started) / 140f).coerceAtMost(1f)
            tip = if (t == 1f) destination else path.at(t * (2 - t))
            cursor.invalidateSelf()
            delay(16)
        } while (t < 1f)
        return layer === view && visible && tip == destination
    }

    private fun progress(motion: SkydiveGesture) =
        ((elapsed - motion.hold).toFloat() / motion.duration).coerceIn(0f, 1f)

    fun show(motion: SkydiveGesture) {
        if (!visible) return
        animation?.cancel()
        gesture = motion
        elapsed = 0L
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = motion.hold + motion.duration + 330
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsed = (duration * it.animatedFraction).toLong()
                tip = motion.paths.first().at(progress(motion))
                if (it.animatedFraction >= 1f) gesture = null
                cursor.invalidateSelf()
            }
            start()
        }
    }
}

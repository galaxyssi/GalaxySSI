package com.galaxyssi.chat

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import com.galaxyssi.chat.SkydiveGesture.Area
import kotlin.math.abs
import kotlinx.coroutines.delay

/** One stop button. Outside GalaxySSI the service owns a button-sized, non-focusable window. */
internal class SkydiveFloat(private val host: MainActivity, stop: () -> Unit) {
    private val side = host.dp(48)
    private var relativeX: Float? = null
    private var relativeY: Float? = null
    private var dragging = false
    private var startX = 0f
    private var startY = 0f
    private var originX = 0f
    private var originY = 0f
    private val slop = ViewConfiguration.get(host).scaledTouchSlop
    private val button = ImageButton(host).apply {
        id = R.id.skydiveFloat
        setImageResource(R.drawable.skydive_running)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setPadding(host.dp(8), host.dp(8), host.dp(8), host.dp(8))
        setBackgroundColor(Color.TRANSPARENT)
        elevation = host.dp(12).toFloat()
        contentDescription = context.getString(R.string.skydive_stop)
        setOnClickListener { stop() }
    }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
    private var owner: GalaxySSIAccessibilityService? = null
    private var bubble: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var globalRight = 0
    private var globalBottom = 0
    @Volatile private var touchSequence = 0L
    @Volatile private var held = false

    // Never hide or disable the stop button. Move its small touchable window out of the
    // gesture path and check the actual laid-out position, not just requested coordinates.
    suspend fun makeRoom(motion: SkydiveGesture, window: Area): (() -> Boolean)? {
        val view = bubble ?: return null
        val service = owner ?: return null
        val sequence = touchSequence
        fun valid() = !held && sequence == touchSequence
        if (!valid() || !view.isShown || view.width == 0 || view.height == 0) return null
        fun actual(): Area {
            val pos = IntArray(2)
            view.getLocationOnScreen(pos)
            return Area(pos[0], pos[1], pos[0] + view.width, pos[1] + view.height)
        }
        val box = actual()
        if (!SkydiveScene.obstructs(box, motion)) return ::valid
        val inset = host.dp(8)
        val safe = Area(window.left + inset, window.top + host.dp(60), window.right - inset, window.bottom - host.dp(60))
        val free = SkydiveScene.parkingSpot(box, safe, motion) ?: return null
        val p = params ?: return null
        moveGlobal(service, (p.x + free.left - box.left).toFloat(), (p.y + free.top - box.top).toFloat())
        repeat(8) {
            delay(16)
            if (!valid() || view !== bubble || !view.isShown) return null
            if (!SkydiveScene.obstructs(actual(), motion)) return ::valid
        }
        return null
    }

    fun global(service: GalaxySSIAccessibilityService, connected: Boolean, onAttached: Runnable): Boolean {
        if (owner !== service || bubble?.isAttachedToWindow != true) {
            attach(null, false)
            val root = FrameLayout(service)
            val window = overlayParams(side, side)
            owner = service
            bubble = root
            params = window
            attach(root, connected)
            moveGlobal(service, null, null, initial = true)
            try {
                requireNotNull(service.getSystemService(WindowManager::class.java)).addView(root, window)
                // addView returns before the first traversal. Don't wait for the next 250 ms poll.
                if (!root.isAttachedToWindow) root.post {
                    if (bubble === root && root.isAttachedToWindow) onAttached.run()
                }
            } catch (_: RuntimeException) {
                attach(null, false)
                return false
            }
        } else {
            attach(bubble, connected)
            moveGlobal(service, null, null)
        }
        return bubble?.isAttachedToWindow == true
    }

    private fun moveGlobal(service: GalaxySSIAccessibilityService, x: Float?, y: Float?, initial: Boolean = false) {
        val p = params ?: return
        val root = bubble ?: return
        val wm = requireNotNull(service.getSystemService(WindowManager::class.java))
        val display = service.resources.displayMetrics
        val area = if (android.os.Build.VERSION.SDK_INT >= 30) wm.currentWindowMetrics.bounds
            else Rect(0, 0, display.widthPixels, display.heightPixels)
        val right = (area.width() - side).coerceAtLeast(1)
        val bottom = (area.height() - side).coerceAtLeast(1)
        if (!initial && x == null && globalRight == right && globalBottom == bottom) return
        globalRight = right
        globalBottom = bottom
        if (x != null && y != null) {
            relativeX = (x / right).coerceIn(0f, 1f)
            relativeY = (y / bottom).coerceIn(0f, 1f)
        }
        p.x = (relativeX?.let { it * right }?.toInt() ?: (right - host.dp(8))).coerceIn(0, right)
        p.y = (relativeY?.let { it * bottom }?.toInt() ?: host.dp(66)).coerceIn(0, bottom)
        if (!initial && root.isAttachedToWindow) runCatching { wm.updateViewLayout(root, p) }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach(root: FrameLayout?, connected: Boolean) {
        if (bubble != null && root !== bubble) {
            touchSequence++
            held = false
            val previous = bubble
            runCatching { owner?.getSystemService(WindowManager::class.java)?.removeViewImmediate(previous) }
            bubble = null
            params = null
            owner = null
        }
        if (button.isSelected != connected || button.parent == null) {
            button.isSelected = connected
            button.colorFilter = if (connected) null else android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply { setSaturation(0f) })
            button.alpha = if (connected) 1f else 0.65f
        }
        if (button.parent === root) return
        (button.parent as? ViewGroup)?.let {
            it.removeOnLayoutChangeListener(layout)
            it.removeView(button)
        }
        if (root == null) return
        // In an accessibility window the window itself moves, not the child.
        button.translationX = 0f
        button.translationY = 0f
        button.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                held = true
                touchSequence++
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                held = false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    originX = params?.x?.toFloat() ?: button.x
                    originY = params?.y?.toFloat() ?: button.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) place(originX + dx, originY + dy)
                    else if (event.actionMasked == MotionEvent.ACTION_UP) button.performClick()
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> dragging = true
            }
            true
        }
        root.addView(button, FrameLayout.LayoutParams(side, side, Gravity.TOP or Gravity.LEFT))
        root.addOnLayoutChangeListener(layout)
        place()
    }

    private fun place(x: Float? = null, y: Float? = null) {
        owner?.let { return moveGlobal(it, x, y) }
        val root = button.parent as? FrameLayout ?: return
        if (root.width < side || root.height < side) return
        val visible = Rect()
        root.getWindowVisibleDisplayFrame(visible)
        val offset = IntArray(2)
        root.getLocationOnScreen(offset)
        val top = maxOf(0, visible.top - offset[1])
        val bottom = maxOf(top, minOf(visible.bottom - offset[1], root.height) - side)
        val right = root.width - side
        if (x != null && y != null) {
            relativeX = (x / maxOf(right, 1)).coerceIn(0f, 1f)
            relativeY = ((y - top) / maxOf(bottom - top, 1)).coerceIn(0f, 1f)
        }
        val anchor = host.agentSettingsButton
        val point = IntArray(2)
        val anchored = anchor.isShown && anchor.rootView === root && anchor.width > 0
        if (anchored) anchor.getLocationOnScreen(point)
        val left = if (anchored) point[0] - offset[0] + (anchor.width - side) / 2 else right - host.dp(8)
        val below = if (anchored) point[1] - offset[1] + anchor.height else top + host.dp(52)
        button.x = relativeX?.let { it * right } ?: left.coerceIn(0, right).toFloat()
        button.y = relativeY?.let { top + it * (bottom - top) } ?: below.coerceIn(top, bottom).toFloat()
    }

    companion object {
        fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(width, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
            }
    }
}

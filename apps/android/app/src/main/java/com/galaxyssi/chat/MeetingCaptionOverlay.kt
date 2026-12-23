package com.galaxyssi.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Layout
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only the subtitle rectangle belongs to us; the player keeps focus and all other touches. */
internal class MeetingCaptionOverlay(
    host: Context,
    private val restore: () -> Unit,
    private val onLost: () -> Unit,
    private val phone: Boolean = false
) {
    private val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private val context = if (Build.VERSION.SDK_INT >= 30) host.createWindowContext(type, null)
        else host.applicationContext
    private val manager = context.getSystemService(WindowManager::class.java)
    private val prefs = host.getSharedPreferences("galaxyssi_voice_conversation", Context.MODE_PRIVATE)
    private var position = CaptionPosition(prefs.getFloat("caption_x", .5f), prefs.getFloat("caption_y", 1f))
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private val params = WindowManager.LayoutParams(
        0, 0, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            (if (phone) 0 else WindowManager.LayoutParams.FLAG_SECURE),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setFitInsetsIgnoringVisibility(true)
        }
    }
    private var spaceY = 0
    private var available = Point()
    private var attached = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val drag = CaptionDrag(slop, dp(36), phone)
    private var collapsed = false
    private var originX = 0f
    private var originY = 0f
    private var startY = 0
    private var cancelled = false

    private val panel = object : LinearLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post { if (attached) resize() }
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                originX = event.rawX
                originY = event.rawY
                startY = params.y
                drag.reset()
                cancelled = false
            }
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) cancelled = true
            return cancelled || event.actionMasked == MotionEvent.ACTION_MOVE &&
                (abs(event.rawX - originX) > slop || abs(event.rawY - originY) > slop)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) cancelled = true
            val released = event.actionMasked == MotionEvent.ACTION_UP
            if (cancelled || !released && event.actionMasked != MotionEvent.ACTION_MOVE) return true
            val dy = event.rawY - originY
            when (drag.action(event.rawX - originX, dy, collapsed, released)) {
                CaptionDrag.Action.COLLAPSE -> dock(true)
                CaptionDrag.Action.EXPAND -> dock(false)
                CaptionDrag.Action.MOVE -> {
                    position = position.moved(0, startY + dy.roundToInt(), 0, spaceY)
                    place()
                    if (released) prefs.edit().putFloat("caption_y", position.y).apply()
                }
                CaptionDrag.Action.NONE -> Unit
            }
            return true
        }
    }

    private fun label(size: Int, color: Int) = object : TextView(context) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val textHeight = layout?.height ?: return
            val visible = height - compoundPaddingTop - compoundPaddingBottom
            scrollTo(0, (textHeight - visible).coerceAtLeast(0))
        }
    }.apply {
        setTextColor(color)
        textSize = size.toFloat()
        setSingleLine(false)
        ellipsize = null
        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        includeFontPadding = false
        // Keep the newest wrapped lines in view as the speaker continues.
        gravity = Gravity.START or Gravity.BOTTOM
    }

    private val original = label(13, 0xffdbe7e6.toInt())
    private val translation = label(16, Color.WHITE).apply { setTypeface(Typeface.DEFAULT, Typeface.BOLD) }
    private val restoringLabel = label(12, 0xff6fe3c4.toInt()).apply {
        setText(R.string.meeting_phone_reconnecting)
        visibility = View.GONE
    }
    private val expanded = LinearLayout(context)
    private val handle = FrameLayout(context).apply {
        visibility = View.GONE
        contentDescription = context.getString(R.string.meeting_float_reveal)
        background = GradientDrawable().apply {
            setColor(0xe6101919.toInt())
            val r = dp(6).toFloat()
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        addView(View(context).apply {
            background = GradientDrawable().apply {
                setColor(0xff6fe3c4.toInt())
                cornerRadius = dp(2).toFloat()
            }
        }, FrameLayout.LayoutParams(dp(3), dp(24), Gravity.CENTER))
        setOnClickListener { dock(false) }
        if (Build.VERSION.SDK_INT >= 29) {
            // Only the narrow tab, not the subtitle window, competes with edge Back.
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
            }
        }
    }

    private fun bind(label: TextView, text: String, baseSize: Int): Boolean {
        if (label.tag != null && label.text.toString() == text) return false
        val size = if (MeetingTranscript.chineseSource(text) == true) 18 else baseSize
        if (label.tag != size) {
            label.textSize = size.toFloat()
            label.tag = size
        }
        label.text = text
        label.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        return true
    }

    init {
        val expand = ImageButton(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setImageResource(R.drawable.ic_screen_assistant_expand)
            setColorFilter(Color.WHITE)
            if (phone) setPadding(dp(12), dp(7), dp(12), dp(7))
            else setPadding(dp(13), dp(12), dp(13), dp(12))
            contentDescription = context.getString(R.string.meeting_float_return)
            setOnClickListener { restore() }
        }
        val captions = LinearLayout(context).apply {
            setPadding(dp(11), if (phone) 0 else dp(9), if (phone) dp(12) else 0, dp(9))
            gravity = Gravity.CENTER_VERTICAL
            addView(View(context).apply { setBackgroundColor(0xff6fe3c4.toInt()) }, dp(2), -1)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), 0, 0, 0)
                if (!phone) addView(restoringLabel, -1, -2)
                addView(original, -1, -2)
                addView(translation, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (!phone) addView(expand, dp(46), dp(48))
        }
        expanded.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xdf101919.toInt())
                cornerRadius = dp(12).toFloat()
            }
            if (phone) addView(FrameLayout(context).apply {
                addView(restoringLabel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply {
                    leftMargin = dp(12)
                    rightMargin = dp(44)
                })
                addView(expand, FrameLayout.LayoutParams(dp(44), dp(34), Gravity.RIGHT or Gravity.TOP))
            }, -1, -2)
            addView(captions, -1, -2)
        }
        panel.addView(expanded, -1, -2)
        if (phone) panel.addView(handle, -1, dp(58))
    }

    private fun dock(hide: Boolean) {
        if (!phone || collapsed == hide) return
        collapsed = hide
        expanded.visibility = if (hide) View.GONE else View.VISIBLE
        handle.visibility = if (hide) View.VISIBLE else View.GONE
        if (attached) reflow()
    }

    fun update(block: FloatingCaptions.Block, restoring: Boolean = false) {
        val showStatus = restoring && block.original.isNotBlank()
        val statusChanged = showStatus != (restoringLabel.visibility == View.VISIBLE)
        if (statusChanged) restoringLabel.visibility = if (showStatus) View.VISIBLE else View.GONE
        val sourceChanged = bind(original, block.original, 13)
        val translationChanged = bind(translation, block.translated, 16)
        if (attached && !collapsed && (sourceChanged || translationChanged || statusChanged)) reflow()
    }

    internal fun measurePanel(width: Int, height: Int): View {
        val panelWidth = if (collapsed) minOf(width, dp(18)) else width
        val widthSpec = View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY)
        val wrap = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        var limit = if (width > height) 2 else 4
        while (true) {
            if (original.maxLines != limit) original.maxLines = limit
            if (translation.maxLines != limit) translation.maxLines = limit
            panel.measure(widthSpec, wrap)
            if (panel.measuredHeight <= height || limit == 1) return panel
            limit--
        }
    }

    private fun resize() {
        available = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            Point(metrics.bounds.width() - bars.left - bars.right, metrics.bounds.height() - bars.top - bars.bottom)
        } else Point().also { manager.defaultDisplay.getSize(it) }
        reflow()
    }

    private fun reflow() {
        val measured = measurePanel(available.x, available.y)
        val height = measured.measuredHeight.coerceAtMost(available.y)
        if (attached && params.width == measured.measuredWidth && params.height == height &&
            params.x == available.x - measured.measuredWidth &&
            spaceY == available.y - height) return
        params.width = measured.measuredWidth
        params.height = height
        spaceY = available.y - height
        place()
    }

    private fun place() {
        params.x = available.x - params.width
        params.y = position.top(spaceY)
        if (!attached) return
        try {
            manager.updateViewLayout(panel, params)
        } catch (_: RuntimeException) {
            close()
            onLost()
        }
    }

    fun show() {
        resize()
        manager.addView(panel, params)
        attached = true
    }

    fun close() {
        if (!attached) return
        attached = false
        runCatching { manager.removeViewImmediate(panel) }
    }
}

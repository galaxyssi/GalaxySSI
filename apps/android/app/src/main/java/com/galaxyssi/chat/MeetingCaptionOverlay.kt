package com.galaxyssi.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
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
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only the subtitle rectangle belongs to us; the player keeps focus and all other touches. */
internal class MeetingCaptionOverlay(
    host: Context,
    private val restore: () -> Unit,
    private val onLost: () -> Unit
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
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setFitInsetsIgnoringVisibility(true)
        }
    }
    private var spaceX = 0
    private var spaceY = 0
    private var available = Point()
    private var attached = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var originX = 0f
    private var originY = 0f
    private var startX = 0
    private var startY = 0
    private var moving = false

    private val panel = object : LinearLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post { if (attached) resize() }
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                originX = event.rawX
                originY = event.rawY
                startX = params.x
                startY = params.y
                moving = false
            }
            return event.actionMasked == MotionEvent.ACTION_MOVE && dragged(event)
        }

        private fun dragged(event: MotionEvent) = moving ||
            abs(event.rawX - originX) > slop || abs(event.rawY - originY) > slop

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (dragged(event)) {
                    moving = true
                    position = position.moved(startX + (event.rawX - originX).roundToInt(),
                        startY + (event.rawY - originY).roundToInt(), spaceX, spaceY)
                    place()
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        prefs.edit().putFloat("caption_x", position.x).putFloat("caption_y", position.y).apply()
                    }
                }
            }
            return true
        }
    }

    private fun label(size: Int, color: Int) = TextView(context).apply {
        setTextColor(color)
        textSize = size.toFloat()
        setSingleLine(false)
        ellipsize = null
        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        includeFontPadding = false
        // Keep the newest wrapped lines in view as the speaker continues.
        gravity = Gravity.START or Gravity.BOTTOM
    }

    private inner class Row(live: Boolean) {
        val original = label(13, if (live) 0xffdbe7e6.toInt() else 0xffbdcac9.toInt())
        val translation = label(16, if (live) Color.WHITE else 0xffe1e9e8.toInt()).apply {
            if (live) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), 0, 0, 0)
            addView(original, -1, -2)
            addView(translation, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }

        fun limitLines(limit: Int) {
            if (original.maxLines != limit) original.maxLines = limit
            if (translation.maxLines != limit) translation.maxLines = limit
        }

        fun bind(line: MeetingTranscript.Line?, status: String, placeholder: String): Boolean {
            val text = line?.original.orEmpty()
            val translated = line?.displayTranslation ?: when {
                line == null -> status
                line.translation != null || MeetingTranscript.chineseSource(text) == null -> ""
                else -> placeholder
            }
            val sourceChanged = original.text.toString() != text
            val translationChanged = translation.text.toString() != translated
            if (sourceChanged) original.text = text
            if (translationChanged) translation.text = translated
            original.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            return sourceChanged || translationChanged
        }
    }

    private val previous = Row(false)
    private val current = Row(true)
    private val history = row(previous, 0x55ffffff)
    private fun row(line: Row, color: Int) = LinearLayout(context).apply {
        addView(View(context).apply { setBackgroundColor(color) }, dp(2), -1)
        addView(line.view, LinearLayout.LayoutParams(0, -2, 1f))
    }

    init {
        panel.apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xdf101919.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(11), dp(9), 0, dp(9))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(history, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                addView(row(current, 0xff6fe3c4.toInt()), -1, -2)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ImageButton(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                setImageResource(R.drawable.ic_screen_assistant_expand)
                setColorFilter(Color.WHITE)
                setPadding(dp(13), dp(12), dp(13), dp(12))
                contentDescription = context.getString(R.string.meeting_float_return)
                setOnClickListener { restore() }
            }, dp(46), dp(48))
        }
    }

    fun update(last: MeetingTranscript.Line?, live: MeetingTranscript.Line?, status: String, placeholder: String) {
        val visibility = if (last == null) View.GONE else View.VISIBLE
        val changed = history.visibility != visibility
        history.visibility = visibility
        val previousChanged = previous.bind(last, "", placeholder)
        val currentChanged = current.bind(live, status, placeholder)
        if (attached && (changed || previousChanged || currentChanged)) reflow()
    }

    internal fun measurePanel(width: Int, height: Int): View {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val wrap = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        var liveLimit = if (width > height) 2 else 4
        var previousLimit = liveLimit
        while (true) {
            previous.limitLines(previousLimit)
            current.limitLines(liveLimit)
            panel.measure(widthSpec, wrap)
            if (panel.measuredHeight <= height) break
            // On short displays with enlarged fonts, make room for the live pair first.
            if (history.visibility == View.VISIBLE && previousLimit > 1) previousLimit--
            else if (liveLimit > 1) liveLimit--
            else break
        }
        return panel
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
        val height = measurePanel(available.x, available.y).measuredHeight.coerceAtMost(available.y)
        if (attached && params.width == available.x && params.height == height &&
            spaceY == available.y - height) return
        params.width = available.x
        params.height = height
        spaceY = available.y - height
        place()
    }

    private fun place() {
        params.x = position.left(spaceX)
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

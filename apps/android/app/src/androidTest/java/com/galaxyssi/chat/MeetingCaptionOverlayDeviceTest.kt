package com.galaxyssi.chat

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** Measures the actual floating view without opening a call or requesting overlay access. */
class MeetingCaptionOverlayDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val display = app.createDisplayContext(
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
    private fun dp(value: Int) = (value * display.resources.displayMetrics.density).roundToInt()

    private fun labels(view: View): List<TextView> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun layout(overlay: MeetingCaptionOverlay, w: Int, h: Int, expectedWidth: Int = w): View {
        val panel = overlay.measurePanel(dp(w), dp(h))
        assertEquals(dp(expectedWidth), panel.measuredWidth)
        assertTrue(panel.measuredHeight <= dp(h))
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        labels(panel).forEach { it.viewTreeObserver.dispatchOnPreDraw() }
        return panel
    }

    private fun swipe(view: View, dx: Int) {
        val start = android.os.SystemClock.uptimeMillis()
        fun send(action: Int, dt: Long, distance: Float) {
            val event = MotionEvent.obtain(start, start + dt, action,
                view.width / 2f + distance, view.height / 2f, 0)
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0L, 0f)
        send(MotionEvent.ACTION_MOVE, 50L, dp(dx) / 2f)
        send(MotionEvent.ACTION_MOVE, 80L, dp(dx).toFloat())
        send(MotionEvent.ACTION_UP, 100L, dp(dx).toFloat())
    }

    @Test fun phoneExpandButtonAboveBothLinesAndHandlePreservesLiveUpdates() = inst.runOnMainSync {
        var restores = 0
        val overlay = MeetingCaptionOverlay(display, { restores++ }, {}, phone = true)
        overlay.update(FloatingCaptions.Block("First caption.", "第一句。"))
        val panel = layout(overlay, 390, 844) as ViewGroup
        val controls = ArrayList<View>()
        panel.findViewsWithText(controls, app.getString(R.string.meeting_float_return),
            View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        val button = controls.single()
        fun bounds(view: View) = Rect(0, 0, view.width, view.height).also {
            panel.offsetDescendantRectToMyCoords(view, it)
        }
        val top = bounds(button)
        assertEquals(panel.width, top.right)
        assertEquals(2, labels(panel).size)
        for (text in labels(panel)) {
            val area = bounds(text)
            assertTrue(area.top >= top.bottom)
            assertTrue(area.right > top.left)
        }
        swipe(panel, 80)
        layout(overlay, 390, 844, 18)
        assertEquals(dp(58), panel.height)
        assertTrue(labels(panel).isEmpty())
        val next = FloatingCaptions.Block("Newest caption.", "最新一句。")
        overlay.update(next)
        layout(overlay, 844, 390, 18)
        assertTrue(labels(panel).isEmpty())
        swipe(panel, -60)
        layout(overlay, 844, 390)
        assertEquals(listOf(next.original, next.translated), labels(panel).map { it.text.toString() })
        assertEquals(0, restores)
        button.performClick()
        assertEquals(1, restores)
    }

    @Test fun nonPhoneCaptionsStayExpandedOnHorizontalSwipe() = inst.runOnMainSync {
        val overlay = MeetingCaptionOverlay(display, {}, {})
        overlay.update(FloatingCaptions.Block("Other meeting.", "其他会议。"))
        swipe(layout(overlay, 390, 844), 80)
        assertEquals(2, labels(layout(overlay, 390, 844)).size)
    }

    @Test fun oneBilingualBlockWrapsAndFollowsNewestWordsAcrossRotation() = inst.runOnMainSync {
        val overlay = MeetingCaptionOverlay(display, {}, {})
        val source = "The lake mirrors the peak and the sky above. ".repeat(12)
        val translation = "湖面映照着山峰和天空。".repeat(28)
        overlay.update(FloatingCaptions.Block(source, translation))
        for ((width, height, limit) in listOf(Triple(390, 844, 4), Triple(844, 390, 2), Triple(390, 844, 4))) {
            val views = labels(layout(overlay, width, height))
            assertEquals(listOf(source, translation),
                views.map { it.text.toString() })
            assertTrue(views.last().textSize > views.first().textSize)
            for (label in views) {
                assertEquals(limit, label.maxLines)
                assertTrue(label.lineCount > limit)
                assertEquals(label.layout.getLineTop(limit), label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
                assertEquals(label.layout.height, label.scrollY + label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
            }
        }
    }

    @Test fun growsForDelayedTranslationThenShrinksForShortText() = inst.runOnMainSync {
        val overlay = MeetingCaptionOverlay(display, {}, {})
        val source = "Good morning.\nLook at the lake."
        overlay.update(FloatingCaptions.Block(source, "早上好。"))
        val short = layout(overlay, 360, 780).height
        overlay.update(FloatingCaptions.Block(source, "看看这片湖面。".repeat(40)))
        val tall = layout(overlay, 360, 780).height
        assertTrue(tall > short)
        assertEquals(listOf(2, 4), labels(layout(overlay, 360, 780)).map { minOf(it.maxLines, it.lineCount) })
        overlay.update(FloatingCaptions.Block(source, "早上好。\n看那片湖。"))
        val panel = layout(overlay, 360, 780)
        assertTrue(panel.height < tall)
        assertEquals(listOf(2, 2), labels(panel).map { it.lineCount })
        assertTrue(labels(panel).all { it.scrollY == 0 })
    }

    @Test fun recoveryKeepsTheLastPairAndClearsOnlyItsStatus() = inst.runOnMainSync {
        val overlay = MeetingCaptionOverlay(display, {}, {})
        val block = FloatingCaptions.Block("Hello.", "你好。")
        overlay.update(block, restoring = true)
        val status = display.getString(R.string.meeting_phone_reconnecting)
        assertEquals(listOf(status, block.original, block.translated),
            labels(layout(overlay, 390, 844)).map { it.text.toString() })
        overlay.update(block)
        assertEquals(listOf(block.original, block.translated),
            labels(layout(overlay, 390, 844)).map { it.text.toString() })
    }
}

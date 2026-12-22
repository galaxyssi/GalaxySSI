package com.galaxyssi.chat

import android.hardware.display.DisplayManager
import android.view.Display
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

    private fun layout(overlay: MeetingCaptionOverlay, w: Int, h: Int): View {
        val panel = overlay.measurePanel(dp(w), dp(h))
        assertEquals(dp(w), panel.measuredWidth)
        assertTrue(panel.measuredHeight <= dp(h))
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
        labels(panel).forEach { it.viewTreeObserver.dispatchOnPreDraw() }
        return panel
    }

    @Test fun bothBilingualPairsWrapAndFollowNewestWordsAcrossRotation() = inst.runOnMainSync {
        val overlay = MeetingCaptionOverlay(display, {}, {})
        val source = "The lake mirrors the peak and the sky above. ".repeat(12)
        val translation = "湖面映照着山峰和天空。".repeat(28)
        val last = MeetingTranscript.Line("", source + "One", 0, translation = translation + "一")
        val live = MeetingTranscript.Line("", source + "Two", 1, translation = translation + "二")
        overlay.update(last, live, "", "")
        for ((width, height, limit) in listOf(Triple(390, 844, 4), Triple(844, 390, 2), Triple(390, 844, 4))) {
            val views = labels(layout(overlay, width, height))
            assertEquals(listOf(last.original, last.translation, live.original, live.translation),
                views.map { it.text.toString() })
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
        val last = MeetingTranscript.Line("", "Good morning.", 0, translation = "早上好。")
        val live = MeetingTranscript.Line("", "Look at the lake.", 1)
        val placeholder = app.getString(R.string.meeting_float_translating)
        overlay.update(last, live, "", placeholder)
        val short = layout(overlay, 360, 780).height
        live.translation = "看看这片湖面。".repeat(40)
        overlay.update(last, live, "", placeholder)
        val tall = layout(overlay, 360, 780).height
        assertTrue(tall > short)
        assertEquals(listOf(1, 1, 1, 4), labels(layout(overlay, 360, 780)).map { minOf(it.maxLines, it.lineCount) })
        live.translation = "看那片湖。"
        overlay.update(last, live, "", placeholder)
        val panel = layout(overlay, 360, 780)
        // The placeholder and the final translation can use fonts with different line heights.
        assertTrue(panel.height < tall)
        assertEquals(listOf(1, 1, 1, 1), labels(panel).map { it.lineCount })
        assertTrue(labels(panel).all { it.scrollY == 0 })
    }
}

package com.galaxyssi.chat

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.SeekBar
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class MeetingCaptionsDeviceTest {
    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup) {
        (0 until childCount).flatMap { getChildAt(it).tree() }
    } else emptyList()

    @Test fun meetingControlsAndRetryKeepHistoryAndProtectComposer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var list: RecyclerView
        var toggles = 0
        var starts = 0
        var stops = 0
        fun visible() = dialog.window!!.decorView.tree().filter { it.isShown }
        fun label(res: Int) = visible().filterIsInstance<TextView>().first { it.text == host.getString(res) }
        fun control(res: Int) = visible().first { it.contentDescription == host.getString(res) }
        fun tap(res: Int) = assertTrue(label(res).performClick())
        fun onMain(block: () -> Unit) {
            inst.runOnMainSync { block() }
            inst.waitForIdleSync()
        }
        try {
            onMain {
                dialog = MeetingCaptionsDialog(host, { starts++; dialog.connecting() }, { toggles++ },
                    { stops++; dialog.disconnected(0) }, {})
                dialog.show()
                assertEquals(0, starts)
                tap(R.string.meeting_start)
                assertEquals(1, starts)
                assertFalse(label(R.string.meeting_pause).isEnabled)
                dialog.disconnected(R.string.codex_voice_offline)
                assertTrue(label(R.string.codex_voice_offline).isShown)
                tap(R.string.meeting_start)
                dialog.connected()
                assertFalse(label(R.string.meeting_onsite).isEnabled)
                tap(R.string.meeting_pause)
                dialog.caption("""["忽略",0,50,"skip"]""")
                tap(R.string.meeting_resume)
                assertEquals(2, toggles)
                for (i in 1..32) {
                    dialog.caption("""["模拟会议第${i}段",${i * 2000},${i * 2000 + 500},"id$i"]""")
                }
                list = visible().filterIsInstance<RecyclerView>().single()
                assertEquals(32, list.adapter!!.itemCount)
            }
            onMain {
                assertTrue(visible().filterIsInstance<TextView>().any { it.text == "模拟会议第32段" })
                tap(R.string.meeting_zh)
                assertTrue(label(R.string.meeting_zh).isSelected)
                assertTrue(control(R.string.meeting_size).performClick())
                visible().filterIsInstance<SeekBar>().single().progress = 18
            }
            onMain {
                val latest = visible().filterIsInstance<TextView>().first { it.text == "模拟会议第32段" }
                assertTrue(latest.textSize >= 35 * host.resources.displayMetrics.scaledDensity)
                list.smoothScrollToPosition(0)
            }
            for (i in 0..60) {
                var top = false
                inst.runOnMainSync { top = !list.canScrollVertically(-1) && list.scrollState == RecyclerView.SCROLL_STATE_IDLE }
                if (top) break
                Thread.sleep(100)
            }
            onMain {
                assertFalse(list.canScrollVertically(-1))
                dialog.caption("""["新增内容",68000,69000,"more"]""")
            }
            onMain {
                assertFalse("New caption interrupted history", list.canScrollVertically(-1))
                assertTrue(control(R.string.meeting_stop).performClick())
                assertEquals(1, stops)
                dialog.caption("""["忽略",71000,72000,"late"]""")
                tap(R.string.meeting_resume)
                assertEquals(3, starts)
                dialog.connected()
                dialog.caption("""["重连成功",100,200,"again"]""")
                assertEquals(34, list.adapter!!.itemCount)
                dialog.onBackPressed()
                assertTrue(dialog.isShowing)
                assertEquals(2, stops)
                val composer = host.agentGoalInput
                val empty = composer.text.isNullOrEmpty()
                val id = host.agentTranscriptStore.activeConversation().id
                try {
                    if (empty) composer.setText("Synthetic unsent draft")
                    tap(R.string.meeting_minutes)
                    assertTrue(dialog.isShowing)
                    if (empty) assertEquals("Synthetic unsent draft", composer.text.toString())
                    assertEquals(id, host.agentTranscriptStore.activeConversation().id)
                } finally {
                    if (empty) composer.setText("")
                }
            }
        } finally {
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
        }
    }

    @Test fun meetingVocabularyIsContextual() {
        assertEquals("Feedback from the pilot project.", MeetingTranscript.translationInput("Feedback from the pilot."))
        assertEquals("Flight crew and pilot", MeetingTranscript.translationInput("Flight crew and pilot"))
        assertEquals("Enable subtitles", MeetingTranscript.translationInput("Enable captions"))
        assertEquals("Photo captions", MeetingTranscript.translationInput("Photo captions"))
    }

    @Test fun punctuationAndPausedSpeechStayInSeparateRows() {
        val transcript = MeetingTranscript()
        assertTrue(transcript.append("First", 1000, 1200, "a"))
        assertFalse(transcript.append("First", 1000, 1200, "a"))
        transcript.append(" result", 1250, 1600, "b")
        transcript.append(". Next", 4000, 4200, "c")
        transcript.boundary()
        transcript.append(" 继续", 4300, 4500, "d")
        assertEquals(listOf("First result.", "Next", "继续"), transcript.lines.map { it.original })
        assertEquals("00:04", transcript.lines.last().time)
    }

    @Test fun meetingCaptionsTranslatePauseAndKeepOriginal() {
        org.junit.Assume.assumeTrue(kotlinx.coroutines.runBlocking {
            AttentionMlKitTranslator().isReady()
        })
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        fun shown() = dialog.window!!.decorView.tree().filterIsInstance<TextView>().filter { it.isShown }
        fun tap(res: Int) = assertTrue(shown().first { it.text == host.getString(res) }.performClick())
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, {}, {}, {}, {})
                dialog.show()
                dialog.connecting()
                dialog.connected()
                dialog.caption("""["Hello everyone",100,400,"a"]""")
                tap(R.string.meeting_pause)
                dialog.caption("""["Ignored",500,600,"b"]""")
                tap(R.string.meeting_resume)
                dialog.caption("""["Next meeting",700,800,"c"]""")
            }
            var translated = false
            for (i in 1..100) {
                Thread.sleep(150)
                inst.runOnMainSync {
                    translated = shown().count { it.text.any { c -> c in '一'..'龥' } && it.textSize >=
                        23 * host.resources.displayMetrics.scaledDensity } >= 2
                }
                if (translated) break
            }
            inst.runOnMainSync {
                assertTrue("Expected two translations with the installed language pack", translated)
                tap(R.string.meeting_zh)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertFalse(shown().any { it.text == "Hello everyone" || it.text == "Next meeting" })
                tap(R.string.meeting_both)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertTrue(shown().any { it.text == "Hello everyone" })
                tap(R.string.meeting_source)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val labels = shown().map { it.text.toString() }
                assertTrue(labels.containsAll(listOf("Hello everyone", "Next meeting")))
                assertFalse(labels.any { "Ignored" in it })
                dialog.disconnected(0)
                assertTrue(shown().any { it.text == host.getString(R.string.meeting_minutes) })
            }
        } finally {
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
        }
    }
}

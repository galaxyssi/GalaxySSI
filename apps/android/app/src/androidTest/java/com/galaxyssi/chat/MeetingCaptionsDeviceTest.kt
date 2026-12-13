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
    @Test fun isolatedComposerShowsLiveCaptionsAndBackKeepsThemVisible() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedMeetingUi") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        var id = ""
        fun awaitUi(description: String, check: () -> Boolean) {
            repeat(100) {
                var ready = false
                inst.runOnMainSync { ready = check() }
                if (ready) return
                Thread.sleep(150)
            }
            fail(description)
        }
        try {
            inst.waitForIdleSync()
            inst.runOnMainSync {
                host.showMainTab(PAGE_AGENT)
                host.createAgentConversation()
                id = host.agentTranscriptStore.activeConversation().id
            }
            awaitUi("Agent not ready") { host.agentRenderedConversationId == id }
            inst.runOnMainSync {
                val voice = requireNotNull(host.agentVoiceConversation)
                voice.entry.performClick()
                requireNotNull(voice.modePicker).listView.performItemClick(null, 1, 1L)
                dialog = requireNotNull(voice.meeting)
                dialog.connecting()
                dialog.connected()
                dialog.caption("""["第一段会议字幕",1000,1200,"first"]""")
            }
            awaitUi("Live Agent history missing") {
                dialog.isShowing && host.renderedAgentTranscriptSourceEntries.any {
                    it.isMeetingCaption && it.text.contains("第一段会议字幕")
                }
            }
            inst.runOnMainSync {
                dialog.caption("""["最后一段",4200,4500,"last"]""")
                dialog.onBackPressed()
            }
            awaitUi("Final text missing from Agent page after back") {
                !dialog.isShowing && host.agentOutputList.tree().filterIsInstance<TextView>().any {
                    it.isShown && it.text.contains("第一段会议字幕") && it.text.contains("最后一段")
                }
            }
            assertEquals(id, host.agentTranscriptStore.activeConversation().id)
            assertEquals(1, host.agentTranscriptStore.page(id).entries.count { it.isMeetingCaption })
        } finally {
            inst.runOnMainSync { host.finish() }
        }
    }

    @Test fun liveMeetingWritesToItsOwnConversationAndLateTranslationKeepsPosition() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val key = "meeting-test-" + java.util.UUID.randomUUID()
        val store = AgentTranscriptStore(inst.targetContext, key)
        val first = store.createConversation(privateMode = true)
        val saved = java.util.concurrent.CountDownLatch(1)
        val journal = MeetingAgentJournal(store, first.id, "Meeting captions") { saved.countDown() }
        var other: String? = null
        try {
            inst.runOnMainSync {
                repeat(7) { i ->
                    journal.transcript.append("Source $i", i * 2000L, i * 2000L + 500, "id$i")
                    journal.changed(i)
                }
            }
            assertTrue("Live write before exit", saved.await(12, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, store.page(first.id).entries.size)
            val second = store.createConversation(key, privateMode = true)
            other = second.id
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) {
                journal.transcript.lines[0].translation = "译文"
                journal.changed(0)
                assertTrue(journal.flush())
            }
            val restored = AgentTranscriptStore(inst.targetContext, key)
            val entries = restored.page(first.id).entries
            assertEquals(2, entries.size)
            assertTrue(entries.all { it.isMeetingCaption })
            assertTrue(entries.first().text.contains("Source 0\n译文"))
            assertTrue(entries.last().text.endsWith("Source 6"))
            assertTrue(restored.page(second.id).entries.isEmpty())
            val user = AgentTranscriptEntry("u", AgentTranscriptRole.USER, "Question", 1,
                conversationId = first.id, turnId = "unrelated")
            assertEquals(listOf(user) + entries,
                AgentTranscriptPresentationPolicy.collapseProcessGroups(listOf(user) + entries))
        } finally {
            other?.let { store.deleteConversation(it) }
            store.deleteConversation(first.id)
        }
    }

    private fun View.tree(): List<View> = listOf(this) + if (this is ViewGroup) {
        (0 until childCount).flatMap { getChildAt(it).tree() }
    } else emptyList()

    @Test fun meetingControlsAndRetryKeepHistoryAndProtectComposer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val preferences = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
        val originalSize = preferences.getInt("meeting_text_sp", -1)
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
                    { stops++; dialog.disconnected(0) }, null, {})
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
                visible().filterIsInstance<SeekBar>().single().progress = 24
            }
            onMain {
                val latest = visible().filterIsInstance<TextView>().first { it.text == "模拟会议第32段" }
                assertTrue(latest.textSize >= 35 * host.resources.displayMetrics.scaledDensity)
                visible().filterIsInstance<SeekBar>().single().progress = 0
            }
            onMain {
                val latest = visible().filterIsInstance<TextView>().first { it.text == "模拟会议第32段" }
                val expected = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    12f, host.resources.displayMetrics)
                assertEquals(expected, latest.textSize, 0.5f)
                assertEquals(12, MeetingCaptionRows(host, MeetingTranscript()).size)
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
                assertTrue(control(R.string.meeting_stop).performClick())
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
                dialog.onBackPressed()
                assertFalse(dialog.isShowing)
            }
        } finally {
            preferences.edit().apply {
                if (originalSize == -1) remove("meeting_text_sp") else putInt("meeting_text_sp", originalSize)
            }.apply()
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
                dialog = MeetingCaptionsDialog(host, {}, {}, {}, null, {})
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
                    // Pending rows also display the original, but only translated rows show both lines.
                    val list = dialog.window!!.decorView.tree().filterIsInstance<RecyclerView>()
                        .single { it.adapter is MeetingCaptionRows }
                    translated = listOf("Hello everyone", "Next meeting").withIndex().all { (i, original) ->
                        val row = list.findViewHolderForAdapterPosition(i) as? MeetingCaptionRows.Row
                        row != null && row.sub.isShown && row.sub.text.toString() == original &&
                            row.main.isShown && row.main.text.any { it in '\u4e00'..'\u9fff' }
                    }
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

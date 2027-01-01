package com.galaxyssi.chat

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.SeekBar
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

// The main looper can be idle while WindowManager still owns a focus transfer.
internal fun android.app.Instrumentation.awaitVoiceFocus(target: () -> android.app.Dialog?) {
    val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
    var focused = false
    while (!focused && android.os.SystemClock.elapsedRealtime() < deadline) {
        runOnMainSync { focused = target()?.window?.decorView?.hasWindowFocus() == true }
        if (!focused) android.os.SystemClock.sleep(50)
    }
    assertTrue("Voice window never received foreground focus", focused)
}

class MeetingCaptionsDeviceTest {
    @Test fun reopeningAnImageOnlyTurnUsesTheVerifiedCopyWhenTheComposerFileIsGone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = AgentTranscriptStore(context, "voice-image-" + java.util.UUID.randomUUID())
        val id = store.createConversation(privateMode = false).id
        val turn = java.util.UUID.randomUUID().toString()
        val source = java.io.File.createTempFile("history", ".png",
            java.io.File(context.filesDir, "composer-attachments-v1").apply { mkdirs() })
        try {
            val bitmap = android.graphics.Bitmap.createBitmap(20, 15, android.graphics.Bitmap.Config.ARGB_8888)
            source.outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            val photo = AgentInputAttachment("uploaded", LocalAttachmentUris.forFile(context, source),
                "test.png", "image/png", source.length())
            val files = listOf(photo)
            val evidence = AgentUntrustedEvidenceBoundary.wrapText("attachment_manifest", turn, "test.png")
            assertTrue(AgentVisualTurnPolicy.imageOnly("", files))
            val goal = AgentVisualTurnPolicy.goalWithAttachmentEvidence("", files, evidence)
            assertEquals(AgentVisualTurnPolicy.ATTACHED_INPUT_HEADER + "\n" + evidence, goal)
            assertEquals("", AgentUntrustedEvidenceBoundary.trustedInstructionPrefix(goal))
            assertFalse(AgentVisualTurnPolicy.imageOnly("Describe", files))
            assertEquals(1, AgentAttachmentWorkspaceStager.stage(context, id, turn, files).size)
            assertTrue(store.append(AgentTranscriptRole.USER, "请结合当前对话，分析我选择的附件。",
                timestampMillis = System.currentTimeMillis() - 5000, conversationId = id, turnId = turn,
                richOutputJson = AgentRichContentCodec.encode(listOf(photo.richBlock()))))
            fun reopen(): AgentRichBlock {
                val journal = MeetingAgentJournal(store, id, "History") {}
                val row = kotlinx.coroutines.runBlocking { journal.history(null, context) }.rows.single()
                assertTrue(row.text.isEmpty() && journal.transcript.lines.isEmpty())
                return row.blocks.single()
            }
            assertEquals(photo.uri.toString(), reopen().uri)
            assertTrue(source.delete())
            val copy = reopen()
            assertEquals(AgentRichBlockType.IMAGE, copy.type)
            assertNotEquals(photo.uri.toString(), copy.uri)
            context.contentResolver.openInputStream(android.net.Uri.parse(copy.uri)).use {
                assertEquals(20, requireNotNull(android.graphics.BitmapFactory.decodeStream(it)).width)
            }
        } finally {
            source.delete()
            store.deleteConversation(id)
        }
    }

    @Test fun displayHistoryLoadsFullPagesAndKeepsLiveRowsOutOfThePast() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val store = AgentTranscriptStore(inst.targetContext, "history-" + java.util.UUID.randomUUID())
        val id = store.createConversation(privateMode = false).id
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            val full = "Synthetic reply ".repeat(5000) + "END"
            val table = "| Day | Count |\n| --- | --- |\n| Mon | 15 |"
            val chart = AgentRichBlock("chart", AgentRichBlockType.CHART, columns = listOf("Day", "Count"),
                rows = listOf(listOf("Mon", "15"), listOf("Tue", "20")))
            val now = System.currentTimeMillis() - 10000
            repeat(23) {
                store.upsert(AgentTranscriptRole.USER, "Question $it", "q:$it", now + it, id)
            }
            store.upsert(AgentTranscriptRole.ASSISTANT, full, "full", now + 23, id)
            store.upsert(AgentTranscriptRole.ASSISTANT, table, "table", now + 24, id)
            store.upsert(AgentTranscriptRole.ASSISTANT, "Trend", "chart", now + 25, id,
                richOutputJson = AgentRichContentCodec.encode(listOf(chart)))
            val journal = MeetingAgentJournal(store, id, "History") {}
            val recent = kotlinx.coroutines.runBlocking { journal.history(null, host.applicationContext) }
            val older = kotlinx.coroutines.runBlocking { journal.history(requireNotNull(recent.before), host.applicationContext) }
            assertEquals(listOf("Question 0", "Question 1"), older.rows.map { it.text })
            assertNull(older.before)
            assertEquals(full, recent.rows[21].text)
            assertTrue(journal.transcript.lines.isEmpty())
            inst.runOnMainSync {
                val rows = MeetingCaptionRows(host, journal.transcript)
                val holder = rows.onCreateViewHolder(RecyclerView(host), 0)
                rows.prepend(recent.rows)
                assertTrue(journal.transcript.append("New question", 0, 100, "1", "You"))
                rows.task("first", "Codex", "New reply", emptyList(), desktopReply = true) {}
                rows.prepend(older.rows)
                assertEquals(26, rows.captionPosition(0))
                assertEquals(28, rows.itemCount)
                rows.onBindViewHolder(holder, 24)
                assertTrue(holder.files.tree().any { it is android.widget.HorizontalScrollView })
                rows.onBindViewHolder(holder, 25)
                assertTrue(holder.files.tree().any { it is AgentRichChartView })
                assertEquals(View.GONE, holder.replay.visibility)
                rows.onBindViewHolder(holder, 27)
                assertEquals("New reply", holder.main.text.toString())
                assertEquals(0, holder.files.childCount)
                rows.clearHistory()
                assertEquals(0, rows.captionPosition(0))
                assertEquals(2, rows.itemCount)

                // A private attachment stays on the timeline, not in the transcript used for minutes.
                val file = AgentInputAttachment("pdf", android.net.Uri.parse("content://example/report.pdf"),
                    "report.pdf", "application/pdf", 256)
                val target = rows.request("private", "00:01", "Summarize", listOf(file.richBlock()))
                assertEquals(2, target)
                assertTrue(journal.transcript.append("After", 200, 300, "2", "You"))
                assertEquals(3, rows.captionPosition(1))
                rows.onBindViewHolder(holder, target)
                assertEquals("Summarize", holder.main.text.toString())
                assertEquals(View.VISIBLE, holder.main.visibility)
                assertTrue(holder.files.childCount > 0)
                assertTrue(holder.time.text.startsWith(host.getString(R.string.meeting_you)))
                rows.onBindViewHolder(holder, 3)
                assertEquals(0, holder.files.childCount)
                val answer = AgentTranscriptEntry("answer", AgentTranscriptRole.ASSISTANT, "81 + 29 = **110**",
                    now + 30, conversationId = id, turnId = "private")
                assertNull(rows.result("private", "00:03", answer.copy(turnId = "other"), 0))
                assertEquals(4, rows.result("private", "00:03", answer, 0))
                assertNull(rows.result("private", "00:04", answer, 0))
                assertEquals(5, rows.request("next", "00:05", "Next question", emptyList()))
                assertEquals(6, rows.result("next", "00:06", answer.copy(text = "Second", turnId = "next"), 0))
                rows.onBindViewHolder(holder, 6)
                assertEquals("Second", holder.main.text.toString())
                rows.onBindViewHolder(holder, 4)
                assertTrue(holder.time.text.startsWith(host.getString(R.string.app_name)))
                assertFalse((holder.time.parent as View).isClickable)
                assertTrue(holder.files.tree().filterIsInstance<TextView>().any { "81 + 29 = 110" in it.text })
                rows.onBindViewHolder(holder, target)
                assertFalse(holder.time.text.contains(host.getString(R.string.meeting_private_busy)))
                assertTrue(holder.files.childCount > 0)
                assertEquals(7, rows.request("failed", "00:07", "Try", emptyList()))
                assertNull(rows.result("failed", "00:08", null, R.string.agent_status_failed))
                rows.onBindViewHolder(holder, 7)
                assertTrue(holder.time.text.contains(host.getString(R.string.agent_status_failed)))
                assertEquals(8, rows.itemCount)
                assertEquals(listOf("New question", "After"), journal.transcript.lines.map { it.original })
            }
        } finally {
            inst.runOnMainSync { host.finish() }
            store.deleteConversation(id)
        }
    }

    @Test fun stoppedPhoneMeetingShowsMinutesInPlaceAndBackRestoresCaptions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        fun visible() = dialog.window!!.decorView.tree().filter { it.isShown }
        fun text(id: Int) = visible().filterIsInstance<TextView>().first { it.text == host.getString(id) }
        inst.runOnMainSync {
            dialog = MeetingCaptionsDialog(host, {}, {}, {}, null) {}
            dialog.open(MeetingScene.PHONE)
            dialog.connecting()
            dialog.connected()
            dialog.caption("""["Check the timetable.",0,100,"sample",true]""")
            dialog.disconnected(0)
        }
        try {
            inst.awaitVoiceFocus { dialog }
            repeat(2) {
                inst.runOnMainSync { assertTrue(text(R.string.meeting_minutes).performClick()) }
                inst.waitForIdleSync()
                inst.runOnMainSync {
                    assertTrue(dialog.window!!.decorView.hasWindowFocus())
                    assertTrue(visible().any { it.contentDescription == host.getString(R.string.meeting_back_captions) })
                    assertTrue(text(R.string.meeting_not_paired).isShown)
                    dialog.onBackPressed()
                    assertTrue(dialog.isShowing)
                    assertTrue(text(R.string.meeting_minutes).isClickable)
                }
            }
        } finally {
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
        }
    }

    @Test fun growingBilingualCaptionKeepsItsLastLineAboveControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val store = AgentTranscriptStore(inst.targetContext, "caption-layout-" + java.util.UUID.randomUUID())
        val id = store.createConversation(privateMode = true).id
        var active: MeetingCaptionsDialog? = null
        fun layout(action: () -> Unit) {
            inst.runOnMainSync { action() }
            inst.waitForIdleSync()
        }
        try {
            for (scene in listOf(MeetingScene.CHAT, MeetingScene.ONSITE, MeetingScene.EXTERNAL, MeetingScene.PHONE)) {
                val journal = MeetingAgentJournal(store, id, "Synthetic captions") {}
                val speaker = if (scene == MeetingScene.CHAT) "Codex" else ""
                repeat(12) {
                    journal.transcript.lines.add(MeetingTranscript.Line("00:0$it", "Next slide", 0L,
                        speaker, "下一张幻灯片"))
                }
                val line = journal.transcript.lines.last()
                lateinit var dialog: MeetingCaptionsDialog
                lateinit var list: RecyclerView
                lateinit var rows: MeetingCaptionRows
                layout {
                    dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() },
                        {}, { dialog.disconnected(0) }, journal) {}
                    active = dialog
                    dialog.open(scene)
                    if (scene == MeetingScene.PHONE) { dialog.connecting(); dialog.connected() }
                    list = dialog.window!!.decorView.tree().filterIsInstance<RecyclerView>().single()
                    rows = list.adapter as MeetingCaptionRows
                    list.scrollToPosition(rows.itemCount - 1)
                }
                inst.awaitVoiceFocus { dialog }
                fun verify() {
                    val visible = Rect()
                    assertTrue("No visible transcript: $scene", list.getGlobalVisibleRect(visible) && visible.height() > 0)
                    val captionBottom = visible.bottom
                    val stop = if (scene == MeetingScene.CHAT) R.string.meeting_chat_stop else R.string.meeting_stop
                    val controls = dialog.window!!.decorView.tree().filter { it.isShown }
                    for (control in listOf(dialog.messages.inputBar,
                        controls.first { it.contentDescription == host.getString(R.string.meeting_mic_disable) },
                        controls.first { it.contentDescription == host.getString(stop) })) {
                        assertTrue("Missing call control: $scene", control.getGlobalVisibleRect(visible))
                        assertEquals("Clipped call control: $scene", control.height, visible.height())
                        assertTrue("Call controls overlap captions: $scene", visible.top >= captionBottom)
                    }
                    val row = list.findViewHolderForAdapterPosition(rows.itemCount - 1) as MeetingCaptionRows.Row
                    val margin = (row.itemView.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
                    assertEquals(line.original, row.sub.text.toString())
                    assertEquals(line.displayTranslation, row.main.text.toString())
                    assertTrue("Clipped final line: $scene", row.itemView.bottom + margin <= list.height - list.paddingBottom)
                    assertFalse("Still scrollable: $scene", list.canScrollVertically(1))
                }
                layout {
                    verify()
                    line.original += " shows our main results."
                    rows.textChanged(journal.transcript.lines.lastIndex)
                }
                layout {
                    verify()
                    line.translation = "下一张幻灯片展示了我们的主要研究结果，以及各组之间的差异。"
                    rows.textChanged(journal.transcript.lines.lastIndex)
                }
                layout {
                    verify()
                    line.translation = "这一段用于验证多行字幕，最后一行应完整可见。".repeat(36) + "最后一行。"
                    rows.textChanged(journal.transcript.lines.lastIndex)
                }
                layout { verify(); dialog.dismiss(); active = null }
            }
        } finally {
            layout { active?.dismiss(); host.finish() }
            store.deleteConversation(id)
        }
    }

    @Test fun chatBackKeepsPeerAndPrivateTranscriptUntilStop() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val store = AgentTranscriptStore(inst.targetContext, "chat-minimize-" + java.util.UUID.randomUUID())
        val id = store.createConversation(privateMode = true).id
        val journal = MeetingAgentJournal(store, id, host.getString(R.string.meeting_chat)) {}
        lateinit var dialog: MeetingCaptionsDialog
        var starts = 0
        var stops = 0
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, {
                    starts++
                    dialog.connecting()
                    dialog.connected()
                }, {}, { stops++ }, journal) {}
                dialog.open(MeetingScene.CHAT)
                dialog.caption("""["Before",10,20,"a"]""")
                dialog.onBackPressed()
                assertTrue(dialog.minimized)
                assertEquals(0, stops)
                dialog.displayText("While hidden") { fail("Hidden content should not receive a display receipt") }
                dialog.caption("""["After",500,600,"b"]""", reply = true)
                dialog.restore()
                assertTrue(dialog.isShowing)
                assertFalse(dialog.minimized)
                assertEquals(1, starts)
                assertEquals(listOf("Before", "While hidden", "After"), journal.transcript.lines.map { it.original })
                dialog.onBackPressed()
                dialog.dismiss()
                assertEquals(1, stops)
            }
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { assertTrue(journal.flush()) }
            assertTrue(store.page(id).entries.single().text.contains("While hidden"))
        } finally {
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
            store.deleteConversation(id)
        }
    }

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
                dialog = requireNotNull(voice.meeting)
                // Stop the real lookup on the same main-loop turn, before a WebView can open.
                assertTrue(voice.closeCodex())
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

    private fun choose(dialog: MeetingCaptionsDialog, current: Int, next: Int, phoneEnabled: Boolean? = null) {
        val labels = dialog.window!!.decorView.tree().filterIsInstance<TextView>().filter { it.isShown }
        val trigger = labels.single { it.text == dialog.context.getString(current) }
        assertTrue(trigger.performClick())
        val popup = requireNotNull(dialog.picker)
        assertTrue(popup.isShowing)
        val menu = popup.contentView as ViewGroup
        assertEquals(if (current in MeetingScene.entries.map { it.title }) 4 else 3, menu.childCount)
        val items = (0 until menu.childCount).map(menu::getChildAt)
        fun item(res: Int) = items.single { row ->
            row.tree().filterIsInstance<TextView>().any { it.text == dialog.context.getString(res) }
        }
        assertEquals(item(current), items.single { it.isSelected })
        if (phoneEnabled != null) assertEquals(phoneEnabled, item(R.string.meeting_phone).isEnabled)
        assertTrue(item(next).performClick())
        assertNull(dialog.picker)
        assertEquals(dialog.context.getString(next), trigger.text.toString())
    }

    private fun pinch(list: RecyclerView, expand: Boolean) {
        val down = SystemClock.uptimeMillis()
        val fingers = Array(2) { i -> MotionEvent.PointerProperties().apply {
            id = i
            toolType = MotionEvent.TOOL_TYPE_FINGER
        } }
        var time = down
        fun dispatch(action: Int, count: Int, step: Int) {
            val span = list.width * (0.12f + 0.04f * if (expand) step else 20 - step)
            val points = Array(count) { i -> MotionEvent.PointerCoords().apply {
                x = list.width / 2f + if (i == 0) -span / 2 else span / 2
                y = list.height / 2f
                pressure = 1f
                size = 1f
            } }
            val event = MotionEvent.obtain(down, time, action, count, fingers, points, 0, 0,
                1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { list.dispatchTouchEvent(event) } finally { event.recycle() }
            time += 16
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        dispatch(MotionEvent.ACTION_DOWN, 1, 0)
        dispatch(MotionEvent.ACTION_POINTER_DOWN or second, 2, 0)
        for (i in 1..20) dispatch(MotionEvent.ACTION_MOVE, 2, i)
        dispatch(MotionEvent.ACTION_POINTER_UP or second, 2, 20)
        dispatch(MotionEvent.ACTION_UP, 1, 20)
    }

    @Test fun meetingControlsAndRetryKeepHistoryAndProtectComposer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val preferences = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
        val originalSize = preferences.getInt("meeting_text_sp", -1)
        val originalScene = preferences.getString("meeting_scene", null)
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
            }
            onMain {
                assertEquals(0, starts)
                assertFalse(visible().filterIsInstance<TextView>().any { it.text == host.getString(R.string.meeting_title) })
                assertTrue(label(R.string.meeting_onsite).isClickable)
                assertTrue(label(R.string.meeting_both).isClickable)
                val savedBeforePhone = MeetingScene.saved(host)
                choose(dialog, R.string.meeting_onsite, R.string.meeting_phone, phoneEnabled = true)
                assertEquals(savedBeforePhone, MeetingScene.saved(host))
                assertFalse(MeetingScene.saved(host) == MeetingScene.PHONE)
                assertTrue(label(R.string.meeting_phone_pickup).isShown)
                assertTrue(label(R.string.meeting_phone_info).isShown)
                assertTrue(label(R.string.meeting_phone_start).isEnabled)
                assertEquals(0, starts)
                assertTrue(label(R.string.meeting_phone).isShown)
                tap(R.string.meeting_phone_start)
                assertEquals(1, starts)
                dialog.connected()
                dialog.phoneSignal(PhoneMeetingAudio.Input.SILENCED)
                assertTrue(label(R.string.meeting_phone_silenced).isShown)
                dialog.phoneSignal(PhoneMeetingAudio.Input.SIGNAL)
                assertTrue(label(R.string.meeting_phone_live).isShown)
                dialog.onBackPressed()
                assertTrue(dialog.minimized)
                assertEquals(0, stops)
                dialog.restore()
                assertTrue(control(R.string.meeting_mic_disable).performClick())
                dialog.phoneSignal(PhoneMeetingAudio.Input.SIGNAL)
                dialog.reconnectingPhone()
                dialog.connected()
                assertTrue(label(R.string.meeting_mic_off).isShown)
                assertTrue(control(R.string.meeting_mic_enable).performClick())
                assertTrue(label(R.string.meeting_phone_wait_audio).isShown)
                assertEquals(2, toggles)
                dialog.reconnectingPhone()
                assertTrue(label(R.string.meeting_phone_reconnecting).isShown)
                choose(dialog, R.string.meeting_both, R.string.meeting_source)
                choose(dialog, R.string.meeting_source, R.string.meeting_both)
                assertEquals(0, stops)
                toggles = 0
                choose(dialog, R.string.meeting_phone, R.string.meeting_external)
                assertEquals(1, stops)
                assertEquals(MeetingScene.EXTERNAL, MeetingScene.saved(host))
                assertTrue(label(R.string.meeting_external).isShown)
                assertEquals(2, starts)
                choose(dialog, R.string.meeting_external, R.string.meeting_onsite)
                assertEquals(3, starts)
                assertEquals(2, stops)
                assertFalse(label(R.string.meeting_pause).isEnabled)
                dialog.disconnected(R.string.codex_voice_offline)
                assertTrue(label(R.string.codex_voice_offline).isShown)
                tap(R.string.common_retry)
                dialog.connected()
                choose(dialog, R.string.meeting_onsite, R.string.meeting_external, phoneEnabled = true)
                assertEquals(5, starts)
                assertEquals(3, stops)
                dialog.connected()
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
                choose(dialog, R.string.meeting_both, R.string.meeting_source)
                assertFalse(visible().filterIsInstance<TextView>().any { it.text == host.getString(R.string.meeting_direction) })
                choose(dialog, R.string.meeting_source, R.string.meeting_zh)
                assertTrue(label(R.string.meeting_direction_zh).isShown)
                choose(dialog, R.string.meeting_zh, R.string.meeting_both)
                assertEquals(32, list.adapter!!.itemCount)
                assertFalse(dialog.window!!.decorView.tree().any { it is SeekBar || it is TextView && it.text == "Aa" })
                repeat(2) { pinch(list, expand = true) }
            }
            onMain {
                val latest = (list.findViewHolderForAdapterPosition(31) as MeetingCaptionRows.Row).main
                val expected = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    36f, host.resources.displayMetrics)
                assertEquals(expected, latest.textSize, 0.5f)
                repeat(2) { pinch(list, expand = false) }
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
                pinch(list, expand = true)
            }
            onMain {
                assertTrue("Pinch interrupted history", list.canScrollVertically(1))
                assertTrue(control(R.string.meeting_stop).performClick())
                assertEquals(4, stops)
                dialog.caption("""["忽略",71000,72000,"late"]""")
                tap(R.string.meeting_resume)
                assertEquals(6, starts)
                dialog.connected()
                dialog.caption("""["重连成功",100,200,"again"]""")
                assertEquals(34, list.adapter!!.itemCount)
                assertTrue(control(R.string.meeting_stop).performClick())
                assertTrue(dialog.isShowing)
                assertEquals(5, stops)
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
                putString("meeting_scene", originalScene)
                if (originalSize == -1) remove("meeting_text_sp") else putInt("meeting_text_sp", originalSize)
            }.apply()
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
        }
    }

    @Test fun voiceReconnectFlushesLastBlockAndRetainsBothMuteControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val store = AgentTranscriptStore(inst.targetContext, "resume-test-" + java.util.UUID.randomUUID())
        val chat = store.createConversation(privateMode = true)
        val journal = MeetingAgentJournal(store, chat.id, "Synthetic call") {}
        lateinit var dialog: MeetingCaptionsDialog
        fun control(id: Int) = dialog.window!!.decorView.tree().first {
            it.isShown && it.contentDescription == host.getString(id)
        }
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() },
                    {}, { dialog.disconnected(0) }, journal) {}
                dialog.open(MeetingScene.CHAT)
                dialog.caption("""["选哪个房间？",0,200,"first"]""")
                dialog.caption("""["决定用绿厅。",300,800,"second"]""", reply = true)
                assertTrue(control(R.string.meeting_sound_disable).performClick())
                assertTrue(control(R.string.meeting_mic_disable).performClick())
                dialog.reconnectingChat()
                assertTrue(dialog.window!!.decorView.tree().filterIsInstance<TextView>().any {
                    it.isShown && it.text == host.getString(R.string.codex_voice_reconnecting)
                })
            }
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { dialog.flushDialogue() }
            assertNull(VoiceConversationHistory.snapshot(store, chat.id))
            fun dialogue() = VoiceConversationHistory.recent(chat.copy(privateMode = false),
                store.page(chat.id).entries).map { it.text }
            assertEquals(listOf("选哪个房间？", "决定用绿厅。"), dialogue())
            inst.runOnMainSync {
                dialog.connected()
                assertTrue(dialog.microphoneOff && dialog.repliesMuted)
                dialog.caption("""["not recorded",0,100,"ignore"]""")
                assertTrue(control(R.string.meeting_mic_enable).performClick())
                dialog.caption("""["改成周五。",110,210,"first"]""")
                dialog.disconnected(0)
            }
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { dialog.flushDialogue() }
            assertEquals(listOf("选哪个房间？", "决定用绿厅。", "改成周五。"), dialogue())
        } finally {
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
            store.deleteConversation(chat.id)
        }
    }

    @Test fun liveVoiceSwitchesPeersAndKeepsBothSidesWithoutUnpausing() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val prefs = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
        val previous = prefs.getString("meeting_scene", null)
        val store = AgentTranscriptStore(inst.targetContext, "voice-test-" + java.util.UUID.randomUUID())
        val id = store.createConversation(privateMode = true).id
        val journal = MeetingAgentJournal(store, id, host.getString(R.string.meeting_chat)) {}
        val modes = mutableListOf<Boolean>()
        val written = "1. 核对议程\n2. 确认时间"
        val receipt = java.util.concurrent.CountDownLatch(1)
        lateinit var dialog: MeetingCaptionsDialog
        fun visible() = dialog.window!!.decorView.tree().filterIsInstance<TextView>().filter { it.isShown }
        fun tap(res: Int) = assertTrue(visible().first { it.text == host.getString(res) }.performClick())
        try {
            inst.runOnMainSync {
                prefs.edit().remove("meeting_scene").apply()
                dialog = MeetingCaptionsDialog(host, {
                    modes.add(dialog.chat)
                    dialog.connecting()
                    dialog.connected()
                }, {}, { dialog.disconnected(0) }, journal) {}
                dialog.open(MeetingScene.saved(host))
                assertEquals(listOf(false), modes)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertTrue(visible().first { it.text == host.getString(R.string.meeting_silent) }
                    .compoundDrawables.all { it == null })
                dialog.caption("""["忽略",10,30,"reply"]""", reply = true)
                dialog.displayText(written)
                assertTrue(journal.transcript.lines.isEmpty())
                choose(dialog, R.string.meeting_onsite, R.string.meeting_chat)
                assertEquals(MeetingScene.CHAT, MeetingScene.saved(host))
                assertEquals(listOf(false, true), modes)
                dialog.caption("""["今天",100,200,"a"]""")
                dialog.caption("""["开会吗",200,300,"b"]""")
                dialog.caption("""["下午三点",400,500,"a"]""", reply = true)
                dialog.caption("""["下午三点",400,500,"a"]""", reply = true)
                assertEquals(listOf("今天开会吗", "下午三点"), journal.transcript.lines.map { it.original })
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                fun avatar(name: Int) = (visible().first { it.text.startsWith(host.getString(name) + " · ") }
                    .parent as ViewGroup).tree().filterIsInstance<android.widget.ImageView>().single { it.isShown }
                assertTrue(avatar(R.string.meeting_you).drawable is GalaxySSIIdenticonDrawable)
                assertTrue(avatar(R.string.app_name).drawable is android.graphics.drawable.BitmapDrawable)
                dialog.displayText(written) { receipt.countDown() }
            }
            assertTrue(receipt.await(3, java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                assertTrue(visible().any { it.text.toString() == written })
                dialog.displayText(written)
                assertEquals(1, journal.transcript.lines.count { it.written })
                fun audio(res: Int) = assertTrue(dialog.window!!.decorView.tree()
                    .first { it.isShown && it.contentDescription == host.getString(res) }.performClick())
                assertFalse(visible().any { it.text == host.getString(R.string.meeting_pause) })
                audio(R.string.meeting_sound_disable)
                assertTrue(dialog.repliesMuted && !dialog.microphoneOff)
                assertTrue(visible().any { it.text == host.getString(R.string.voice_call_listening) })
                audio(R.string.meeting_mic_disable)
                assertTrue(visible().any { it.text == host.getString(R.string.meeting_mic_off) })
                audio(R.string.meeting_sound_enable)
                assertTrue(!dialog.repliesMuted && dialog.microphoneOff)
                dialog.caption("""["不应记录",500,600,"muted"]""")
                assertEquals(3, journal.transcript.lines.size)
                audio(R.string.meeting_mic_enable)
                assertFalse(dialog.microphoneOff)
                audio(R.string.meeting_mic_disable)
                choose(dialog, R.string.meeting_chat, R.string.meeting_external)
                assertEquals(listOf(false, true), modes)
                tap(R.string.meeting_resume)
                assertEquals(listOf(false, true, false), modes)
                dialog.caption("""["继续会议",100,300,"a"]""")
                assertEquals(4, journal.transcript.lines.size)
            }
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { assertTrue(journal.flush()) }
            val entries = store.page(id).entries
            assertEquals(2, entries.size)
            assertTrue(entries.all { it.isMeetingCaption })
            val entry = entries.single { it.dedupeKey.startsWith("meeting-caption:chat:") }
            assertTrue(entry.text.contains(host.getString(R.string.meeting_you) + " · "))
            assertTrue(entry.text.contains(host.getString(R.string.app_name) + " · "))
            assertTrue(entries.last().text.contains("继续会议"))
            assertNull(VoiceConversationHistory.snapshot(store, id))
            // Exercise normal history on the same saved rows without persisting a non-private conversation.
            val normal = requireNotNull(store.conversation(id)).copy(privateMode = false)
            val history = VoiceConversationHistory.recent(normal, entries)
            assertEquals("今天开会吗", history.first().text)
            assertEquals("下午三点", history[1].text)
            assertFalse(history.any { it.text.contains("继续会议") })
            assertTrue(entry.text.contains(written))
        } finally {
            prefs.edit().putString("meeting_scene", previous).apply()
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
            store.deleteConversation(id)
        }
    }

    @Test fun writtenReceiptWaitsUntilReviewReleasesFocus() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var review: android.app.AlertDialog
        val visible = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                review = android.app.AlertDialog.Builder(host).setTitle("Demo review").show()
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertFalse(dialog.window!!.decorView.hasWindowFocus())
                dialog.displayText("Synthetic list") { visible.countDown() }
            }
            assertFalse(visible.await(350, java.util.concurrent.TimeUnit.MILLISECONDS))
            inst.runOnMainSync { review.dismiss() }
            assertTrue(visible.await(3, java.util.concurrent.TimeUnit.SECONDS))
            inst.runOnMainSync {
                dialog.displayText("Not displayed") { finished.countDown() }
                dialog.disconnected(0)
            }
            assertFalse(finished.await(350, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally {
            inst.runOnMainSync { review.dismiss(); dialog.dismiss(); host.finish() }
        }
    }

    @Test fun voiceFileSnapshotDoesNotFollowSourceChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val chat = "voice-file-test-" + java.util.UUID.randomUUID()
        val workspace = java.io.File(context.filesDir, "agent-native-workspaces/" + AgentWorkspaceScope.id(chat))
        assertFalse(workspace.exists())
        val turn = VoiceTaskRoute("demo", "route", "desktop", "demo:codex").newTurn()
        val source = java.io.File.createTempFile("synthetic", ".txt", context.cacheDir)
        try {
            source.writeText("abc")
            val file = AgentInputAttachment("demo", android.net.Uri.fromFile(source), "test.txt", "text/plain", 3)
            val selected = listOf(file)
            assertTrue(VoiceTaskFiles.valid("desktop", selected, selected))
            assertFalse(VoiceTaskFiles.valid("phone", selected, selected))
            assertFalse(VoiceTaskFiles.valid("desktop", selected, selected + selected))
            val manifest = VoiceTaskFiles.stage(context, chat, turn, selected)
            assertTrue(manifest.contains("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
            source.writeText("def")
            val snapshot = AgentTurnAttachmentRegistry.get(turn).single()
            assertEquals("abc", context.contentResolver.openInputStream(snapshot.uri)!!.bufferedReader().use { it.readText() })
            val other = VoiceTaskRoute("demo", "route", "desktop", "demo:codex").newTurn()
            assertTrue(runCatching { VoiceTaskFiles.stage(context, chat, other, listOf(file.copy(sizeBytes = 5))) }.isFailure)
            assertTrue(AgentTurnAttachmentRegistry.get(other).isEmpty())
        } finally {
            AgentTurnAttachmentRegistry.remove(turn)
            source.delete()
            workspace.deleteRecursively()
        }
    }

    @Test fun voiceTasksPinPlannerAndRestrictTargets() {
        val route = VoiceTaskRoute("demo", "route", "desktop", "demo:codex")
        val phone = route.copy(target = "phone")
        val turn = route.newTurn()
        assertTrue(VoiceTaskRoute.owns(turn))
        assertFalse(VoiceTaskRoute.allowsPlanner(null, "demo", turn, "demo:codex"))
        assertTrue(VoiceTaskRoute.allowsPlanner(null, "demo", "ordinary", "other"))
        assertFalse(route.allowsTool(AgentDesktopRemoteNativeTools.SYSTEM_STATUS))
        assertFalse(phone.allowsTool(AgentDesktopRemoteNativeTools.SYSTEM_STATUS))
        assertFalse(route.allowsTool(AgentPhoneUiNativeTools.CAPTURE))
        assertTrue(phone.allowsTool(AgentPhoneUiNativeTools.CAPTURE))
        val provider = route.planner(AgentModelSelection(targetId = "other", modelId = "not-shared"))
        assertEquals(listOf("demo:codex"), AgentConnectorFallbackAction.dispatchIds(provider))
        assertEquals("true", provider.parameters["manual_target_locked"])
        assertFalse(provider.parameters.containsKey("agent_model_id"))
        assertTrue(VoiceProposal.parse(org.json.JSONObject().put("proposal_id", "c".repeat(32))
            .put("goal", "First\u2028hidden").put("target", "phone")) == null)
    }

    @Test fun spokenTasksStartWithoutConfirmationAndIgnoreUnrelatedDrafts() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        val submitted = mutableListOf<String>()
        val updates = mutableListOf<String>()
        val synced = mutableListOf<String>()
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val replyContext = true
            override val label = "Synthetic desktop"
            override val draft = listOf(AgentInputAttachment("unused", android.net.Uri.EMPTY, "private.txt", "text/plain", 8))
            override val desktopExecutorGranted = true
            override fun current() = true
            override fun taskStatus(token: String, status: String) { updates.add(status) }
            override fun localReadout(token: String) { synced.add(token) }
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                check(files.isEmpty() && written == null && !cancelled())
                submitted.add(item.target)
                admitted(if (item.target == "desktop") "rtvoice-direct-" + item.token else "test-" + submitted.size)
            }
        }
        fun propose(id: String, target: String, goal: String) = handoff.offer(org.json.JSONObject()
            .put("proposal_id", id.repeat(32)).put("target", target).put("goal", goal))
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", dialog, client)
                dialog.displayText("Unselected private note")
            }
            inst.awaitVoiceFocus { dialog }
            inst.runOnMainSync {
                assertTrue("Call never received foreground focus", dialog.window!!.decorView.hasWindowFocus())
                assertFalse(dialog.microphoneOff)
                handoff.spokenInput()
                handoff.projectFinal("整理人工智能新闻，另外查看今天的邮件，同时设置30秒倒计时")
                propose("a", "agent", "整理人工智能新闻")
                assertNull(handoff.review)
                propose("a", "agent", "整理人工智能新闻")
                propose("b", "agent", "整理人工智能新闻")
                propose("c", "desktop", "查看今天的邮件")
                propose("d", "phone", "设置30秒倒计时")
                assertNull(handoff.review)
                assertEquals(listOf("desktop", "desktop", "desktop", "phone"), submitted)
                assertEquals(List(4) { "submitted" }, updates)
                handoff.pendingInput("2")
                val goal = "  把今天已发送的邮件内容转发回来实时对话里\n" + "保留原文".repeat(150)
                propose("3", "desktop", goal)
                assertEquals(5, submitted.size)
                handoff.spokenInput("2")
                handoff.desktopCaption("把今天已发送的邮件内容转发回来实时对话里")
                assertEquals(5, submitted.size)
                handoff.pendingInput("3")
                propose("4", "desktop", "Look up the first report")
                handoff.spokenInput("4")
                handoff.projectFinal("Different utterance")
                assertEquals(6, submitted.size)
                assertEquals("submitted", updates.last())
                handoff.spokenInput()
                propose("f", "desktop", "查看今天的邮件")
                assertEquals(7, submitted.size)
                handoff.desktopCaption("让电脑查一下今天的邮件")
                assertEquals(7, submitted.size)
                handoff.projectFinal("让电脑查一下今天的邮件")
                propose("1", "agent", "查看今天的邮件")
                assertEquals(8, submitted.size)
                handoff.spokenInput()
                handoff.desktopCaption("整理今天的新闻")
                handoff.outputSilenced()
                propose("2", "agent", "整理今天的新闻")
                assertEquals(9, submitted.size)
                handoff.projectFinal("整理今天的新闻")
                propose("e", "desktop", "核对草稿里的附件")
                assertNull(handoff.review)
                assertEquals(10, submitted.size)
                val list = dialog.window!!.decorView.tree().filterIsInstance<androidx.recyclerview.widget.RecyclerView>().first()
                dialog.caption("""["我们继续聊",10,30,"user"]""")
                dialog.caption("""["好的",31,60,"assistant"]""", reply = true)
                val before = list.adapter!!.itemCount
                val token = "3".repeat(32)
                val turn = "rtvoice-direct-" + token
                val body = "  完整回复\n最后一项是 657。  "
                val result = AgentTranscriptEntry("result", AgentTranscriptRole.ASSISTANT, body, 1L,
                    conversationId = "synthetic", turnId = turn, dedupeKey = AgentFinalResponseIdentity.dedupeKey(turn))
                handoff.pause(true)
                handoff.entries(listOf(result))
                assertEquals(listOf(token), synced)
                handoff.pause(false)
                assertEquals(before + 1, list.adapter!!.itemCount)
                dialog.caption("""["他说了什么？",61,90,"user2"]""")
                handoff.entries(listOf(result))
                assertEquals(before + 2, list.adapter!!.itemCount)
                assertEquals(listOf(token), synced)
                assertFalse("Duplicate terminal receipt", "answered" in updates)
            }
        } finally {
            inst.runOnMainSync { handoff.close(); dialog.dismiss(); host.finish() }
        }
    }

    @Test fun spokenRevisionKeepsTheOriginalDirectTurnAndConsumesOnlyNewSpeech() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        val original = "a".repeat(32)
        val turn = "rtvoice-direct-" + java.util.UUID.randomUUID()
        val updates = mutableListOf<String>()
        val corrections = mutableListOf<String>()
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val label = "Offline"
            override val draft = emptyList<AgentInputAttachment>()
            override val desktopExecutorGranted = true
            override val teamContact = "fixture:codex"
            override fun current() = true
            override fun taskStatus(token: String, status: String) { updates.add(status) }
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                check(item.token == original && files.isEmpty() && written == null)
                admitted(turn)
            }
            override fun revise(control: String, token: String, delivery: AgentPendingDelivery, text: String,
                                stopped: java.util.concurrent.atomic.AtomicBoolean): Boolean {
                check(!stopped.get() && token == original && delivery.turnId == turn)
                corrections.add(text)
                return true
            }
        }
        fun revise(key: String, target: String = turn) = handoff.control(org.json.JSONObject()
            .put("control_id", key.repeat(32)).put("proposal_id", original).put("operation", "revise")
            .put("direct_turn_id", target).put("goal", "untrusted restatement")) { _, result -> updates.add(result) }
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", dialog, client)
            }
            inst.awaitVoiceFocus { dialog }
            inst.runOnMainSync {
                handoff.spokenInput()
                handoff.projectFinal("整理今天的新闻")
                handoff.offer(org.json.JSONObject().put("proposal_id", original).put("target", "desktop")
                    .put("goal", "整理今天的新闻"))
                revise("b")
                handoff.spokenInput()
                revise("c", "other")
                revise("d")
                assertTrue(corrections.isEmpty())
                handoff.projectFinal("改成昨天的，只要三条。")
                revise("d")
                revise("e")
                assertEquals(listOf("改成昨天的，只要三条。"), corrections)
                assertEquals(listOf("submitted", "not_editable", "not_editable", "not_editable"), updates)
                assertNull(handoff.controlReview)
                assertNull(handoff.review)
            }
        } finally {
            inst.runOnMainSync { handoff.close(); dialog.dismiss(); host.finish() }
        }
    }

    @Test fun voiceExportRequiresCurrentReviewedTextAndTransfersOnlyThoseBytes() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        val blocks = (1..150).map { "$it. 合成会议 | https://example.invalid/$it" }
            .chunked(25).map { it.joinToString("\n") }
        var sent: VoiceWrittenInput? = null
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val label = "Synthetic desktop"
            override val draft = emptyList<AgentInputAttachment>()
            override fun current() = true
            override fun taskStatus(token: String, status: String) = Unit
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                check(item.needsDisplay && item.target == "phone" && files.isEmpty() && sent == null && !cancelled())
                sent = requireNotNull(written)
                admitted("synthetic")
            }
        }
        val temp = java.io.File(host.cacheDir, "voice-review-" + java.util.UUID.randomUUID())
        val context = object : android.content.ContextWrapper(inst.targetContext) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getFilesDir() = temp
        }
        val scope = AgentAttachmentTransferScope("fixture:codex", "fixture", "a".repeat(22),
            "synthetic", "synthetic-task", "rtvoice-review", 61L)
        fun propose(id: String) = handoff.offer(org.json.JSONObject().put("proposal_id", id.repeat(32))
            .put("goal", "将手机上这份150条会议清单导出PDF").put("target", "phone"))
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", dialog, client)
                dialog.caption("""["private speech",0,1,"id"]""")
                propose("a")
                check(handoff.review == null && sent == null)
                blocks.forEach { dialog.displayText(it) }
                dialog.displayText("private unselected text")
                propose("b")
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val review = requireNotNull(handoff.review)
                val views = review.window!!.decorView.tree()
                val boxes = views.filterIsInstance<android.widget.CheckBox>()
                check(boxes.size == 7 && boxes.none { it.isChecked })
                val confirm = review.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                confirm.performClick()
                check(review.isShowing && sent == null)
                views.filterIsInstance<android.widget.Button>().single {
                    it.text == host.getString(R.string.voice_material_all)
                }.performClick()
                check(boxes.all { it.isChecked })
                boxes.last().performClick()
                confirm.performClick()
            }
            val input = requireNotNull(sent)
            val manifest = VoiceTaskFiles.stage(context, scope.conversationId, scope.turnId, listOf(input.file), input)
            assertTrue(manifest.contains("voice-display.txt") && !manifest.contains("example.invalid"))
            val prepared = AgentOutboundAttachmentTransferStore.prepare(context, scope,
                AgentTurnAttachmentRegistry.get(scope.turnId),
                AgentMediaDeliveryProfile(AgentMediaNetworkState.NORMAL, "normal", 100000, 16000, 64000, false)).single()
            assertEquals(blocks.joinToString("\n\n"), prepared.openPlaintext().bufferedReader().use { it.readText() })
            if (InstrumentationRegistry.getArguments().getString("emitVoiceReview") == "true") {
                val goal = AgentVisualTurnPolicy.goalWithAttachmentEvidence("Export this list to PDF",
                    listOf(input.file), manifest)
                val fixture = org.json.JSONObject().put("manifest", prepared.manifestPayload(false))
                    .put("chunk", prepared.chunkPayload(0)).put("descriptor", prepared.descriptor())
                    .put("goal", AgentPlannerObservation.sanitize(goal, 8000))
                inst.sendStatus(2, android.os.Bundle().apply {
                    putString("voiceFixture", android.util.Base64.encodeToString(fixture.toString().toByteArray(),
                        android.util.Base64.NO_WRAP))
                })
            }
        } finally {
            AgentTurnAttachmentRegistry.remove(scope.turnId)
            temp.deleteRecursively()
            inst.runOnMainSync { handoff.close(); dialog.dismiss(); host.finish() }
        }
    }

    @Test fun followupReviewSendsOnlyCheckedLinesFromTheReferencedAnswer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val sent = mutableListOf<String?>()
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val label = "Test PC"
            override val desktopExecutorGranted = true
            override val inboxDestination = InboxDestination("pc", "route", "fingerprint")
            override val draft = listOf(AgentInputAttachment("private", android.net.Uri.EMPTY, "private.txt", "text/plain", 9))
            override fun current() = true
            override fun taskStatus(token: String, status: String) = Unit
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                assertTrue(files.isEmpty())
                assertFalse(cancelled())
                sent.add(written?.open()?.bufferedReader()?.use { it.readText() })
                admitted("rtvoice-" + sent.size)
            }
        }
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        fun ui(action: () -> Unit) {
            inst.runOnMainSync { action() }
            inst.waitForIdleSync()
        }
        fun propose(id: String) = org.json.JSONObject().put("proposal_id", id.repeat(32))
            .put("target", "desktop").put("goal", "Question " + id)
        var answer = "手动选择"
        val readout = object : VoiceTaskReadout {
            override fun offer(token: String, body: String, replay: Boolean, review: VoiceTurnQuestion?,
                               stillAllowed: () -> Boolean): Boolean {
                if (review !is VoiceExcerptQuestion || !stillAllowed()) return false
                assertFalse(body.contains("Reply 1 line"))
                assertFalse(body.contains("Unrelated history"))
                assertNull(handoff.review)
                review.played(android.os.SystemClock.elapsedRealtime())
                review.listenerReady(android.os.SystemClock.elapsedRealtime())
                handoff.mailAnswer(org.json.JSONArray().put(review.id).put(answer).toString())
                return true
            }
            override fun releaseReview(review: VoiceTurnQuestion) = Unit
        }
        val positive = android.content.DialogInterface.BUTTON_POSITIVE
        try {
            ui {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", dialog, client, readout)
            }
            for (id in listOf("1", "2")) {
                inst.awaitVoiceFocus { dialog }
                ui {
                    handoff.spokenInput()
                    handoff.projectFinal("Question " + id)
                    handoff.offer(propose(id))
                    assertNull(handoff.review)
                }
                ui {
                    val body = (1..12).joinToString("\n") { "Reply " + id + " line " + it }
                    handoff.entries(listOf(AgentTranscriptEntry("answer-" + id, AgentTranscriptRole.ASSISTANT,
                        body, 1L, conversationId = "synthetic", turnId = "rtvoice-" + id,
                        dedupeKey = AgentFinalResponseIdentity.dedupeKey("rtvoice-" + id))))
                }
            }
            ui {
                dialog.displayText("Unrelated history")
                handoff.spokenInput()
                handoff.projectFinal("Explain the findings")
                handoff.offer(propose("3").put("result_of", "1".repeat(32)))
                assertNull(handoff.review)
            }
            ui {
                val root = handoff.review!!.window!!.decorView
                val boxes = root.tree().filterIsInstance<android.widget.CheckBox>().toList()
                val editors = root.tree().filterIsInstance<android.widget.EditText>().toList()
                val confirm = handoff.review!!.getButton(positive)
                assertFalse(confirm.isEnabled)
                assertEquals(12, boxes.size)
                assertTrue(boxes.all { !it.isChecked && it.text.contains("Reply 1") })
                boxes[1].performClick()
                editors.first().setText("What changed?")
                assertFalse(confirm.isEnabled)
                boxes[2].performClick()
                editors.last().setText("line 12")
                assertEquals(listOf(boxes[2], boxes.last()), boxes.filter { it.visibility == android.view.View.VISIBLE })
                boxes.last().performClick()
                assertTrue(confirm.isEnabled)
                confirm.performClick()
                confirm.performClick()
                assertEquals(listOf(null, null, "Reply 1 line 3\nReply 1 line 12"), sent)
            }
            inst.awaitVoiceFocus { dialog }
            for ((id, words) in listOf("4" to "取消", "5" to "第二段")) {
                ui {
                    answer = words
                    handoff.spokenInput()
                    handoff.projectFinal("Explain the conclusion")
                    val request = propose(id).put("result_of", "1".repeat(32))
                    handoff.offer(request)
                    handoff.offer(request)
                    assertNull(handoff.review)
                }
                ui {
                    assertNull(handoff.review)
                    if (id == "4") assertEquals(3, sent.size)
                    else assertEquals(listOf(null, null, "Reply 1 line 3\nReply 1 line 12", "Reply 1 line 2"), sent)
                }
            }
        } finally {
            inst.runOnMainSync { handoff.close(); dialog.dismiss(); host.finish() }
        }
    }

    @Test fun runningCodexTaskIsNotReplacedByAnotherExecution() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val token = "b".repeat(32)
        val turns = mutableListOf<String>()
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val label = "Test computer"
            override val desktopExecutorGranted = true
            override val draft = emptyList<AgentInputAttachment>()
            override fun current() = true
            override fun taskStatus(token: String, status: String) = Unit
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                val turn = VoiceTaskRoute("pc", "test", item.target, "codex").newTurn()
                check(VoiceTaskRoute.isDirect(turn))
                turns.add(turn)
                admitted(turn)
            }
        }
        lateinit var meeting: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        try {
            inst.runOnMainSync {
                meeting = MeetingCaptionsDialog(host, { meeting.connecting(); meeting.connected() }, {}, {}, null) {}
                meeting.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", meeting, client)
            }
            inst.awaitVoiceFocus { meeting }
            inst.runOnMainSync {
                handoff.spokenInput()
                handoff.projectFinal("Find quotes")
                val offer = org.json.JSONObject().put("proposal_id", token).put("target", "desktop")
                    .put("goal", "Find quotes")
                handoff.offer(offer)
                handoff.control(org.json.JSONObject().put("proposal_id", token).put("control_id", "a".repeat(32))
                    .put("operation", "revise").put("goal", "Find only signed quotes")) { _, state ->
                    assertEquals("not_editable", state)
                }
                handoff.offer(offer)
                assertEquals(1, turns.size)
                assertNull(handoff.controlReview)
                assertNull(handoff.review)
            }
        } finally {
            inst.runOnMainSync { handoff.close(); meeting.dismiss(); host.finish() }
        }
    }

    @Test fun chosenAttachmentsRequireReviewAndSubmittedTasksSurviveHangup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val events = mutableListOf<String>()
        val tasks = mutableListOf<() -> Boolean>()
        val first = AgentInputAttachment("one", android.net.Uri.parse("content://synthetic/1"), "one.txt", "text/plain", 3)
        val second = first.copy(id = "two", displayName = "two.txt", uri = android.net.Uri.parse("content://synthetic/2"))
        val client = object : VoiceTaskClient {
            override val directCodex = true
            override val label = "Demo desktop"
            override var desktopExecutorGranted = true
            override var draft = listOf(first, second)
            var paired = true
            override fun current() = paired
            override fun taskStatus(token: String, status: String) { events.add(token.take(1) + ":" + status) }
            override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                                cancelled: () -> Boolean, admitted: (String) -> Unit) {
                assertTrue(written == null)
                assertFalse(cancelled())
                assertEquals(if (tasks.isEmpty()) listOf(second) else emptyList(), files)
                assertEquals("desktop", item.target)
                assertEquals(if (tasks.isEmpty()) "Only signed copies from yesterday" else "Review the attachment", item.goal)
                tasks.add(cancelled)
                admitted("test-" + tasks.size)
            }
        }
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        fun propose(id: String) = handoff.offer(org.json.JSONObject().put("proposal_id", id.repeat(32))
            .put("goal", "Review the attachment").put("target", "desktop"))
        fun revise(id: String): String? {
            var receipt: String? = null
            handoff.control(org.json.JSONObject().put("proposal_id", "d".repeat(32)).put("control_id", id.repeat(32))
                .put("operation", "revise").put("goal", "Only signed copies from yesterday")) { _, state ->
                receipt = state
            }
            return receipt
        }
        fun click(which: Int) {
            inst.awaitVoiceFocus { handoff.review }
            inst.runOnMainSync {
                assertTrue(handoff.review!!.isShowing)
                assertTrue(handoff.review!!.getButton(which).performClick())
            }
            inst.waitForIdleSync()
        }
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                handoff = VoiceTaskHandoff(host, "synthetic", dialog, client)
                propose("a")
            }
            click(android.content.DialogInterface.BUTTON_NEGATIVE)
            inst.runOnMainSync {
                propose("a")
                assertTrue(handoff.review == null)
                propose("b")
                client.paired = false
            }
            click(android.content.DialogInterface.BUTTON_POSITIVE)
            inst.runOnMainSync {
                assertTrue(tasks.isEmpty())
                client.paired = true
                handoff.pause(true)
                propose("c")
                assertTrue(handoff.review == null)
                handoff.pause(false)
                propose("d")
            }
            inst.awaitVoiceFocus { handoff.review }
            inst.runOnMainSync {
                val boxes = handoff.review!!.window!!.decorView.tree().filterIsInstance<android.widget.CheckBox>().toList()
                assertEquals(2, boxes.size)
                assertTrue(boxes.none { it.isChecked })
                boxes.first().performClick()
                val editor = handoff.review!!.window!!.decorView.tree().filterIsInstance<android.widget.EditText>().single()
                assertEquals("Review the attachment", editor.text.toString())
                editor.setText("   ")
                handoff.review!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                assertTrue(handoff.review!!.isShowing)
                assertTrue(tasks.isEmpty())
                assertTrue(boxes.none { it.isChecked })
                boxes.first().performClick()
                editor.setText("All copies from yesterday")
                boxes.first().performClick()
                assertEquals("edit_review", revise("1"))
                assertNull(revise("1"))
                assertEquals("All copies from yesterday", editor.text.toString())
                assertTrue(boxes.first().isChecked)
            }
            inst.awaitVoiceFocus { handoff.controlReview }
            inst.runOnMainSync {
                handoff.controlReview!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
                assertTrue(tasks.isEmpty())
            }
            inst.awaitVoiceFocus { handoff.review }
            inst.runOnMainSync {
                val boxes = handoff.review!!.window!!.decorView.tree().filterIsInstance<android.widget.CheckBox>().toList()
                assertTrue(boxes.none { it.isChecked })
                boxes.last().performClick()
            }
            inst.runOnMainSync {
                val confirm = handoff.review!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                confirm.performClick()
                confirm.performClick()
                assertEquals(1, tasks.size)
            }
            inst.runOnMainSync {
                propose("d")
                assertTrue(handoff.review == null)
                assertEquals(1, tasks.size)
                assertEquals("not_editable", revise("2"))
                assertNull(handoff.controlReview)
                assertTrue(dialog.window!!.decorView.tree().filterIsInstance<TextView>()
                    .any { it.isShown && it.text.endsWith("Only signed copies from yesterday") })
                handoff.phase("test-1", AgentPhase.WAITING_CONFIRMATION)
                val answer = AgentTranscriptEntry("final", AgentTranscriptRole.ASSISTANT,
                    "Synthetic reply", 1L, conversationId = "synthetic", turnId = "test-1")
                handoff.entries(listOf(answer.copy(conversationId = "other"), answer.copy(id = "agent-stream-preview-1"),
                    answer.copy(dedupeKey = "approval:step"), answer.copy(dedupeKey = "remote-approval:step")))
                assertEquals("d:waiting", events.last())
                handoff.entries(listOf(answer, answer))
                val card = AgentRichContentCodec.encode(listOf(second.richBlock()))
                handoff.entries(listOf(answer.copy(text = "", richOutputJson = card)))
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val list = dialog.window!!.decorView.tree().filterIsInstance<androidx.recyclerview.widget.RecyclerView>().first()
                assertEquals(1, list.adapter!!.itemCount)
                val row = list.findViewHolderForAdapterPosition(0)!!.itemView.tree().filterIsInstance<TextView>()
                assertTrue(row.any { it.text.toString() == "Synthetic reply" })
                assertTrue(row.any { it.text.contains("two.txt") })
                dialog.caption("""["后续回复",100,200,"reply"]""", reply = true)
                assertEquals(2, list.adapter!!.itemCount)
                assertTrue(dialog.taskMaterials().isEmpty())
                assertEquals(listOf("a:declined", "b:declined", "c:declined", "d:submitted", "d:waiting", "d:answered"), events)
                propose("9")
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                handoff.review!!.window!!.decorView.tree().filterIsInstance<android.widget.CheckBox>().first().performClick()
                client.draft = listOf(first.copy(uri = second.uri))
            }
            click(android.content.DialogInterface.BUTTON_POSITIVE)
            inst.runOnMainSync {
                assertEquals("9:declined", events.last())
                propose("e")
            }
            click(android.content.DialogInterface.BUTTON_POSITIVE)
            inst.runOnMainSync {
                handoff.pause(true)
                handoff.phase("test-2", AgentPhase.WAITING_CONFIRMATION)
                val reply = AgentTranscriptEntry("late", AgentTranscriptRole.ASSISTANT, "Late result", 2L,
                    conversationId = "synthetic", turnId = "test-2")
                handoff.entries(listOf(reply.copy(text = "", richOutputJson = AgentRichContentCodec.encode(listOf(first.richBlock())))))
                handoff.entries(listOf(reply))
                assertEquals("e:submitted", events.last())
                handoff.pause(false)
                handoff.entries(listOf(reply))
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val list = dialog.window!!.decorView.tree().filterIsInstance<androidx.recyclerview.widget.RecyclerView>().first()
                val row = list.findViewHolderForAdapterPosition(list.adapter!!.itemCount - 1)!!.itemView.tree()
                    .filterIsInstance<TextView>()
                assertTrue(row.any { it.text.toString() == "Late result" })
                assertTrue(row.any { it.text.contains("one.txt") })
                dialog.displayText("Unrelated private list")
                assertTrue(dialog.taskMaterials().isNotEmpty())
                client.desktopExecutorGranted = false
                propose("7")
                assertNull(handoff.review)
                assertEquals("7:declined", events.last())
                client.desktopExecutorGranted = true
                propose("8")
                client.desktopExecutorGranted = false
            }
            click(android.content.DialogInterface.BUTTON_POSITIVE)
            inst.runOnMainSync {
                assertEquals("8:declined", events.last())
                assertNull(handoff.review)
                assertEquals(2, tasks.size)
                client.desktopExecutorGranted = true
                propose("f")
                val reviewRows = requireNotNull(handoff.review).window!!.decorView.tree()
                assertFalse(reviewRows.filterIsInstance<TextView>().any { it.text.contains("Unrelated private list") })
                assertEquals(1, reviewRows.filterIsInstance<android.widget.CheckBox>().size)
                handoff.close()
                dialog.dismiss()
                assertEquals(2, tasks.size)
                assertTrue(tasks.none { it() })
                assertTrue(handoff.review == null)
                handoff.phase("test-2", AgentPhase.FAILED)
                assertEquals(listOf("e:submitted", "e:answered", "7:declined", "8:declined", "f:declined"), events.takeLast(5))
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
                dialog = MeetingCaptionsDialog(host, {}, {}, {}, null, {})
                dialog.show()
                dialog.connecting()
                dialog.connected()
                dialog.caption("""["Hello everyone",100,400,"a"]""")
                tap(R.string.meeting_pause)
                dialog.caption("""["Ignored",500,600,"b"]""")
                tap(R.string.meeting_resume)
                dialog.caption("""["Next meeting",700,800,"c"]""")
                dialog.caption("""["今天开会。",2000,2200,"d"]""")
            }
            var translated = false
            for (i in 1..100) {
                Thread.sleep(150)
                inst.runOnMainSync {
                    // Pending rows also display the original, but only translated rows show both lines.
                    val list = dialog.window!!.decorView.tree().filterIsInstance<RecyclerView>()
                        .single { it.adapter is MeetingCaptionRows }
                    translated = listOf("Hello everyone", "Next meeting", "今天开会。").withIndex().all { (i, original) ->
                        val row = list.findViewHolderForAdapterPosition(i) as? MeetingCaptionRows.Row
                        row != null && row.sub.isShown && row.sub.text.toString() == original &&
                            row.main.isShown && row.main.text.any {
                                if (i == 2) it in 'A'..'Z' || it in 'a'..'z' else it in '\u4e00'..'\u9fff'
                            }
                    }
                }
                if (translated) break
            }
            inst.runOnMainSync {
                assertTrue("Expected translations in both directions with the installed language pack", translated)
                choose(dialog, R.string.meeting_both, R.string.meeting_zh)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertFalse(shown().any { it.text == "Hello everyone" || it.text == "Next meeting" })
                assertTrue(shown().any { it.text == "今天开会。" })
                choose(dialog, R.string.meeting_zh, R.string.meeting_both)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertTrue(shown().any { it.text == "Hello everyone" })
                choose(dialog, R.string.meeting_both, R.string.meeting_source)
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

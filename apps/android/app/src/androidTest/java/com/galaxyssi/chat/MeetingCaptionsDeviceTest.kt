package com.galaxyssi.chat

import android.content.Intent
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

class MeetingCaptionsDeviceTest {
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
                choose(dialog, R.string.meeting_onsite, R.string.meeting_phone, phoneEnabled = true)
                assertTrue(label(R.string.meeting_unavailable).isShown)
                tap(R.string.meeting_switch)
                assertTrue(label(R.string.meeting_external).isShown)
                assertEquals(1, starts)
                choose(dialog, R.string.meeting_external, R.string.meeting_onsite)
                assertEquals(1, starts)
                assertFalse(label(R.string.meeting_pause).isEnabled)
                dialog.disconnected(R.string.codex_voice_offline)
                assertTrue(label(R.string.codex_voice_offline).isShown)
                tap(R.string.common_retry)
                dialog.connected()
                choose(dialog, R.string.meeting_onsite, R.string.meeting_external, phoneEnabled = false)
                assertEquals(2, starts)
                assertEquals(0, stops)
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
                assertTrue(label(R.string.meeting_direction).isShown)
                choose(dialog, R.string.meeting_zh, R.string.meeting_both)
                assertEquals(32, list.adapter!!.itemCount)
                assertFalse(dialog.window!!.decorView.tree().any { it is SeekBar || it is TextView && it.text == "Aa" })
                repeat(2) { pinch(list, expand = true) }
            }
            onMain {
                val latest = visible().filterIsInstance<TextView>().first { it.text == "模拟会议第32段" }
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
                putString("meeting_scene", originalScene)
                if (originalSize == -1) remove("meeting_text_sp") else putInt("meeting_text_sp", originalSize)
            }.apply()
            inst.runOnMainSync { dialog.dismiss(); host.finish() }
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
            val entry = store.page(id).entries.single()
            assertTrue(entry.isMeetingCaption)
            assertTrue(entry.text.contains(host.getString(R.string.meeting_you) + " · "))
            assertTrue(entry.text.contains(host.getString(R.string.app_name) + " · "))
            assertTrue(entry.text.endsWith("继续会议"))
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
        assertTrue(route.allowsTool(AgentDesktopRemoteNativeTools.SYSTEM_STATUS))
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

    @Test fun voiceTasksRequireConfirmationAndSurviveHangup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val events = mutableListOf<String>()
        val tasks = mutableListOf<() -> Boolean>()
        val first = AgentInputAttachment("one", android.net.Uri.parse("content://synthetic/1"), "one.txt", "text/plain", 3)
        val second = first.copy(id = "two", displayName = "two.txt", uri = android.net.Uri.parse("content://synthetic/2"))
        val client = object : VoiceTaskClient {
            override val label = "Demo desktop"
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
                assertEquals("Demo task", item.goal)
                tasks.add(cancelled)
                admitted("test-" + tasks.size)
            }
        }
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var handoff: VoiceTaskHandoff
        fun propose(id: String) = handoff.offer(org.json.JSONObject().put("proposal_id", id.repeat(32))
            .put("goal", "Demo task").put("target", "desktop"))
        fun click(which: Int) {
            inst.waitForIdleSync()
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
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val boxes = handoff.review!!.window!!.decorView.tree().filterIsInstance<android.widget.CheckBox>().toList()
                assertEquals(2, boxes.size)
                assertTrue(boxes.none { it.isChecked })
                boxes.last().performClick()
            }
            click(android.content.DialogInterface.BUTTON_POSITIVE)
            inst.runOnMainSync {
                propose("d")
                assertTrue(handoff.review == null)
                assertEquals(1, tasks.size)
                assertTrue(dialog.window!!.decorView.tree().filterIsInstance<TextView>()
                    .any { it.isShown && it.text.endsWith("Demo task") })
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
                propose("f")
                handoff.close()
                dialog.dismiss()
                assertEquals(2, tasks.size)
                assertTrue(tasks.none { it() })
                assertTrue(handoff.review == null)
                handoff.phase("test-2", AgentPhase.FAILED)
                assertEquals(listOf("e:submitted", "e:answered", "f:declined"), events.takeLast(3))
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
                choose(dialog, R.string.meeting_both, R.string.meeting_zh)
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertFalse(shown().any { it.text == "Hello everyone" || it.text == "Next meeting" })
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

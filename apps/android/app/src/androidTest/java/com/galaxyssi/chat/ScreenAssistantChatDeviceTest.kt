package com.galaxyssi.chat

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real MainActivity views, with isolated conversations and no paid model requests. */
@RunWith(AndroidJUnit4::class)
class ScreenAssistantChatDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun offlineVisualClickOnExternalCanvas() = runVisualCanvas(layered = false)

    @Test fun offlineVisualClickOverDynamicPanel() = runVisualCanvas(layered = true)

    @Test fun offlineTwoFingerZoomWithoutClickableControls() = runVisualCanvas(layered = false, zoom = true)

    private fun runVisualCanvas(layered: Boolean, zoom: Boolean = false) {
        val ui = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val pkg = instrumentation.context.packageName
        val context = instrumentation.targetContext
        check(context.getSharedPreferences("galaxyssi_voice_conversation", 0)
            .getBoolean("skydive_global_v1", false)) { "Requires existing cross-app consent" }
        // Instrumentation restarts the target process. Some OEMs require the user
        // to reconnect the existing service while this test is waiting.
        val bindTimeout = InstrumentationRegistry.getArguments().getString("skydiveBindMs")
            ?.toLongOrNull()?.coerceIn(30_000L, 180_000L) ?: 30_000L
        val deadline = SystemClock.elapsedRealtime() + bindTimeout
        android.util.Log.i("SkydiveFixture", "Waiting for accessibility binding")
        while (!GalaxySSIAccessibilityService.isActive() && SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(100)
        check(GalaxySSIAccessibilityService.isActive()) { "Existing accessibility service not bound" }
        android.util.Log.i("SkydiveFixture", "Bound, starting isolated canvas; video=false layered=$layered")
        // The floating chat task is excluded from recents and can be trimmed as soon
        // as Settings returns from rebinding. Keep the real Skydive host instead.
        SystemClock.sleep(2500)
        val hostIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(hostIntent).use { scenario ->
            instrumentation.waitForIdleSync()
            lateinit var session: SkydiveSession
            scenario.onActivity {
                session = SkydiveSession(it, global = true) { fail("Unexpected stop") }
                session.start()
                session.connected()
                session.windowTaps = true
                it.startActivity(Intent().setClassName(pkg, PhoneUiFixtureActivity::class.java.name)
                    .putExtra("pinch_surface", zoom)
                    .putExtra("visual_button", true)
                    .putExtra("layered", layered)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            var serial = 0
            fun command(action: String, target: String = "", revision: String = "", value: String = "",
                        requestId: Int = ++serial): org.json.JSONObject {
                check(ui.rootInActiveWindow?.packageName?.toString() == pkg) { "Fixture lost focus" }
                val result = java.util.concurrent.ArrayBlockingQueue<org.json.JSONObject>(1)
                val cmd = org.json.JSONObject().put("action", action).put("target", target)
                    .put("revision", revision).put("value", value)
                val request = org.json.JSONObject().put("request_id", requestId.toString().padStart(32, '0'))
                    .put("issued_ms", System.currentTimeMillis()).put("command", cmd)
                instrumentation.runOnMainSync { session.execute(request, video = null) { _, data -> result.add(data) } }
                return checkNotNull(result.poll(15, java.util.concurrent.TimeUnit.SECONDS)) { "No result: $action" }
            }
            try {
                val until = SystemClock.elapsedRealtime() + 8_000
                while (ui.rootInActiveWindow?.packageName?.toString() != pkg && SystemClock.elapsedRealtime() < until)
                    SystemClock.sleep(100)
                SystemClock.sleep(1200)
                if (zoom) {
                    for ((index, radii) in listOf("100,350", "350,100").withIndex()) {
                        val view = command("observe")
                        val source = command("observe", "window", view.getString("revision"))
                        assertTrue(source.optBoolean("pointer_window"))
                        assertTrue(source.getJSONArray("surface_gestures").toString().contains("pinch"))
                        val revision = source.getString("revision")
                        val value = "500,500,$radii"
                        val result = command("pinch", "window", revision, value)
                        assertEquals("gesture_completed", result.optString("reason"))
                        assertEquals("duplicate_or_invalid",
                            command("pinch", "window", revision, value, serial).optString("error"))
                        val expected = if (index == 0) "Zoom in 1" else "Zoom out 2"
                        val lines = command("verify").getJSONArray("visible")
                        assertTrue((0 until lines.length()).any { lines.getString(it) == expected })
                    }
                    return@use
                }
                for (step in 1..3) {
                    val view = command("observe")
                    assertEquals(pkg, view.optString("page"))
                    assertTrue("Missing window capability", view.optBoolean("visual_click"))
                    val nodes = view.getJSONArray("targets")
                    val button = (0 until nodes.length()).map(nodes::getJSONObject)
                        .single { it.optBoolean("click") && it.optString("label").isBlank() }.getString("id")
                    fun visible(result: org.json.JSONObject): List<String> {
                        val items = result.getJSONArray("visible")
                        return (0 until items.length()).map { items.getString(it) }
                    }
                    val tick = if (layered) visible(view).single { it.startsWith("Tick ") } else ""
                    var source = if (step == 2) command("observe", "window", view.getString("revision")) else view
                    val point = if (step == 2) source.getJSONObject("centers_1000").getString(button) else ""
                    if (step == 2 && layered) {
                        SystemClock.sleep(310)
                        source = command("move", "window", source.getString("revision"), point)
                        assertEquals("pointed", source.optString("status"))
                        SystemClock.sleep(310)
                    }
                    val revision = source.getString("revision")
                    val target = when (step) { 1 -> button; 2 -> "window"; else -> "visual" }
                    val value = when (step) {
                        2 -> point
                        3 -> "打开示例"
                        else -> ""
                    }
                    val clicked = command("click", target, revision, value)
                    val info = "Step $step: ${clicked.optString("error")} ${clicked.optString("reason")}"
                    assertTrue(info, clicked.optBoolean("dispatched"))
                    assertEquals(info, "visual", clicked.optString("method"))
                    assertEquals(info, "changed", clicked.optString("target_pixels"))
                    assertEquals("duplicate_or_invalid", command("click", target, revision, value, serial).optString("error"))
                    assertEquals("observe_again", command("click", target, revision, value).optString("error"))
                    SystemClock.sleep(400)
                    val verified = command("verify")
                    assertEquals(pkg, verified.optString("page"))
                    val result = visible(verified)
                    assertTrue(info, "Fixture count $step" in result)
                    if (layered) {
                        assertTrue("Background received a click", "Background count 0" in result)
                        assertNotEquals(tick, result.single { it.startsWith("Tick ") })
                    }
                    android.util.Log.i("SkydiveFixture", "target=$target pixels=changed count=$step duplicate=rejected stale=rejected" +
                        if (layered) " background=0 ticker=changed" else "")
                }
            } finally {
                instrumentation.runOnMainSync { session.close() }
                if (ui.rootInActiveWindow?.packageName?.toString() == pkg)
                    ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }
        }
    }

    @Test fun pointerPersistsAfterClickAndDetachesWhenStopped() = withChat { scenario, _ ->
        lateinit var pointer: SkydivePointer
        lateinit var root: View
        scenario.onActivity {
            root = it.window.decorView
            pointer = SkydivePointer(it)
            pointer.attach(root)
        }
        runBlocking {
            withContext(Dispatchers.Main) {
                try {
                    assertTrue(pointer.visible)
                    val box = requireNotNull(root.skydiveBounds())
                    val click = requireNotNull(SkydiveGesture.control("click", "", box))
                    assertTrue(pointer.moveTo(box.center))
                    assertEquals(box.center, pointer.tip)
                    pointer.show(click)
                    kotlinx.coroutines.delay(800)
                    pointer.attach(root)
                    assertTrue(pointer.visible)
                    assertEquals(box.center, pointer.tip)
                } finally {
                    pointer.clear()
                }
                assertFalse(pointer.visible)
            }
        }
    }

    @Test fun skydiveNoticeDoesNotStealFocusAndDismissalNeverConfirms() = withChat { scenario, _ ->
        lateinit var host: ScreenAssistantChatActivity
        scenario.onActivity { host = it }
        runBlocking {
            withContext(Dispatchers.Main) {
                val prompt = SkydivePrompt()
                val manager = host.getSystemService(android.app.NotificationManager::class.java)
                if (!manager.areNotificationsEnabled()) {
                    try {
                        prompt.confirm(host, "Fixture")
                        fail("No notification should never approve")
                    } catch (_: SkydivePrompt.Unavailable) {
                        assertFalse(prompt.active)
                    }
                    return@withContext
                }
                val notices = mutableListOf<SkydiveNotice>()
                var releases = 0
                prompt.announce = { notice ->
                    assertTrue(prompt.active)
                    notices += notice
                    val release: () -> Unit = { releases++ }
                    release
                }
                val cover = android.app.AlertDialog.Builder(host).setTitle("Fixture").create()
                try {
                    withTimeout(5_000L) {
                        val answer = async { prompt.confirm(host, "Fixture", SkydiveNotice.IMPORTANT) }
                        while (notices.isEmpty()) delay(20)
                        assertTrue(host.hasWindowFocus())
                        cover.show()
                        while (!cover.window!!.decorView.hasWindowFocus()) delay(20)
                        cover.dismiss()
                        while (!host.hasWindowFocus()) delay(20)
                        assertEquals(listOf(SkydiveNotice.IMPORTANT), notices)
                        prompt.dismiss()
                        assertFalse(answer.await())
                        assertEquals(1, releases)
                        assertFalse(prompt.active)
                    }
                } finally {
                    cover.dismiss()
                    prompt.dismiss()
                }
            }
        }
    }

    @Test fun directSkydiveKeepsTwoWayAudioWithoutShowingTheMeeting() = withChat { scenario, _ ->
        scenario.onActivity { activity ->
            var starts = 0
            var closes = 0
            val call = MeetingCaptionsDialog(activity, { starts++ }, {}, {}, null) { closes++ }
            try {
                call.open(MeetingScene.CHAT, direct = true)
                assertEquals(1, starts)
                call.connecting()
                assertTrue(call.minimized)
                assertFalse(call.isShowing)
                assertFalse(call.microphoneOff)
                assertFalse(call.repliesMuted)
                assertTrue(call.replyGain > 0)
                assertTrue(call.minimize())
            } finally {
                call.dismiss()
            }
            assertEquals(1, closes)
        }
    }

    @Test fun localPinchAndCancellationDeliverCompleteTouchSequences() = withChat { scenario, _ ->
        lateinit var surface: View
        val events = mutableListOf<Int>()
        val spans = mutableListOf<Float>()
        scenario.onActivity { activity ->
            surface = View(activity).apply {
                setOnTouchListener { _, event ->
                    events.add(event.actionMasked)
                    if (event.pointerCount == 2) spans.add(event.getX(1) - event.getX(0))
                    true
                }
            }
        }
        val motion = requireNotNull(SkydiveGesture.parse("pinch", "500,500,100,300",
            SkydiveGesture.Area(0, 0, 600, 400)))
        runBlocking {
            withContext(Dispatchers.Main) {
                assertTrue(motion.dispatchInView(surface) { true })
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN,
                    MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP), events.filterNot { it == MotionEvent.ACTION_MOVE })
                assertTrue(spans.last() > spans.first())
                events.clear()
                assertFalse(motion.dispatchInView(surface) { events.isEmpty() })
                assertEquals(MotionEvent.ACTION_CANCEL, events.last())
            }
        }
    }

    @Test fun skydiveOnlyFillsEmptyDraftsAndDoesNotExposeThem() = withChat { scenario, _ ->
        val results = java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject>()
        lateinit var session: SkydiveSession
        var serial = 0
        fun run(action: String, page: org.json.JSONObject? = null, value: String = ""): org.json.JSONObject {
            val command = org.json.JSONObject().put("action", action)
            if (page != null) {
                val targets = page.getJSONArray("targets")
                val role = if (action == "click") "send" else "draft"
                val target = (0 until targets.length()).map { targets.getJSONObject(it) }.single { it.getString("role") == role }
                command.put("target", target.getString("id")).put("revision", page.getString("revision")).put("value", value)
            }
            scenario.onActivity {
                val request = org.json.JSONObject().put("request_id", (++serial).toString().padStart(32, '0'))
                    .put("issued_ms", System.currentTimeMillis()).put("command", command)
                session.execute(request) { _, result -> results.add(result) }
            }
            return requireNotNull(results.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        }
        scenario.onActivity { activity ->
            session = SkydiveSession(activity) { fail("Unexpected stop") }
            session.start()
            session.connected()
        }
        try {
            val draft = "skydive-fixture-unsubmitted"
            val entered = run("input", run("observe"), draft)
            assertEquals("text_entered_not_submitted", entered.optString("status"))
            instrumentation.waitForIdleSync()
            val snapshot = run("verify")
            assertFalse(snapshot.toString().contains(draft))
            assertEquals("existing_draft", run("input", snapshot, "replacement").optString("error"))
            val ready = run("observe")
            var clicks = 0
            scenario.onActivity {
                assertEquals(draft, it.agentGoalInput.text.toString())
                assertTrue(it.pendingAgentReplyIndicators.isEmpty())
                // A synthetic listener replaces the sender. Never contact a real backend.
                it.agentSubmitButton.setOnClickListener { _ ->
                    clicks++
                    it.skydiveComposer.accepted()
                }
                it.agentGoalInput.setText("revised fixture")
            }
            assertFalse(run("click", ready).optBoolean("ok"))
            val fresh = run("observe")
            assertEquals("submitted_verify_outcome", run("click", fresh).optString("status"))
            assertFalse(run("click", fresh).optBoolean("ok"))
            scenario.onActivity { assertEquals(1, clicks) }
        } finally {
            scenario.onActivity { session.close() }
        }
    }

    @Test fun skydiveDragDoesNotStopAndOnlyTheCurrentWindowOwnsTheSwitch() = withChat { scenario, _ ->
        scenario.onActivity { activity ->
            val root = activity.window.decorView as FrameLayout
            var stops = 0
            val floating = SkydiveFloat(activity) { stops++ }
            try {
                floating.attach(root, true)
                val button = requireNotNull(root.findViewById<View>(R.id.skydiveFloat))
                fun touch(action: Int, x: Float) {
                    val event = MotionEvent.obtain(0, 0, action, x, 20f, 0)
                    try { assertTrue(button.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, 20f)
                touch(MotionEvent.ACTION_MOVE, -180f)
                touch(MotionEvent.ACTION_UP, -180f)
                assertEquals(0, stops)
                val other = FrameLayout(activity)
                floating.attach(other, true)
                assertNull(root.findViewById<View>(R.id.skydiveFloat))
                assertSame(button, other.findViewById<View>(R.id.skydiveFloat))
                touch(MotionEvent.ACTION_DOWN, 20f)
                touch(MotionEvent.ACTION_UP, 20f)
                assertEquals(1, stops)
            } finally {
                floating.attach(null, false)
            }
        }
    }

    @Test fun usesTheActualMainComposerAndTranscriptAdapter() = withChat { scenario, _ ->
        scenario.onActivity { activity ->
            assertTrue(activity is MainActivity)
            assertSame(activity.agentGoalInput, activity.findViewById(R.id.agentGoalInput))
            assertSame(activity.agentSubmitButton, activity.findViewById(R.id.agentSubmitButton))
            assertSame(activity.agentChatShortcuts, activity.findViewById(R.id.agentChatShortcuts))
            assertSame(activity.agentAttachButton, activity.findViewById(R.id.agentAttachButton))
            val list = activity.findViewById<RecyclerView>(R.id.agentOutputList)
            assertSame(activity.agentTranscriptAdapter, list.adapter)
            assertTrue(list.adapter is AgentTranscriptRecyclerAdapter)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.agentFixedHeader).visibility)
            val title = Rect()
            val model = Rect()
            assertTrue(activity.findViewById<View>(R.id.agentSessionTitleTap).getGlobalVisibleRect(title))
            assertTrue(activity.findViewById<View>(R.id.agentModelSelectionTap).getGlobalVisibleRect(model))
            assertFalse("Session and model touch targets overlap", Rect.intersects(title, model))
        }
    }

    @Test fun emptyComposerDoesNotStartAnalysisAndRemainsNonModal() = withChat { scenario, id ->
        scenario.onActivity { activity ->
            assertTrue(activity.pendingAgentReplyIndicators.isEmpty())
            assertTrue(activity.agentInputAttachments.isEmpty())
            assertTrue(activity.agentGoalInput.text.isNullOrBlank())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.agentOutputViewport).visibility)
            val attrs = activity.window.attributes
            assertEquals(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, attrs.gravity)
            assertTrue(attrs.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
            assertEquals(0, attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            assertEquals(WindowInsets.Type.systemBars() or WindowInsets.Type.ime(), attrs.fitInsetsTypes)
            assertFalse(attrs.isFitInsetsIgnoringVisibility)
            assertEquals(id, activity.agentTranscriptStore.activeConversation().id)
        }
    }

    @Test fun typingKeepsSendAndInlineActionsAvailable() = withChat { scenario, _ ->
        scenario.onActivity { activity ->
            activity.agentGoalInput.setText("\u8bf7\u603b\u7ed3\u5f53\u524d\u9875\u9762")
            assertEquals(View.VISIBLE, activity.agentSubmitButton.visibility)
            activity.setAgentActionTrayExpanded(true)
            assertFalse(activity.agentActionTrayExpanded)
            activity.agentGoalInput.setText("")
            activity.enterAgentComposerTextMode()
            assertEquals(View.VISIBLE, activity.agentAttachButton.visibility)
            assertEquals(View.GONE, activity.agentSubmitButton.visibility)
            activity.agentAttachButton.performClick()
            assertTrue(activity.agentActionTrayExpanded)
            assertEquals(View.VISIBLE, activity.agentActionTray.visibility)
            listOf(R.id.agentTrayActionNewSession, R.id.agentTrayActionSessions, R.id.agentTrayActionScan,
                R.id.agentTrayActionCamera, R.id.agentTrayActionAddFile).forEach {
                assertTrue(activity.findViewById<View>(it).isShown)
            }
            activity.onBackPressed()
            assertFalse(activity.agentActionTrayExpanded)
            assertEquals(View.GONE, activity.agentActionTray.visibility)
            listOf(R.id.agentActionSkydive, R.id.agentActionNewSession, R.id.agentActionSessions,
                R.id.agentActionCamera, R.id.agentActionAddFile).forEach {
                assertTrue(activity.findViewById<View>(it).isShown)
            }
        }
    }

    @Test fun keyboardDoesNotCoverTheRealSendControl() = withChat { scenario, _ ->
        scenario.onActivity {
            it.agentGoalInput.setText("\u8bf7\u603b\u7ed3\u5f53\u524d\u9875\u9762")
            it.enterAgentComposerTextMode()
        }
        SystemClock.sleep(800)
        scenario.onActivity { activity ->
            val send = Rect()
            assertTrue(activity.agentSubmitButton.getGlobalVisibleRect(send))
            assertEquals(activity.agentSubmitButton.height, send.height())
            assertTrue(activity.window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION == 0)
            activity.exitAgentComposerTextMode(hideKeyboard = true)
        }
    }

    @Test fun expandedTranscriptKeepsComposerAboveRealKeyboard() = verifyTranscriptKeyboard(expanded = true)

    @Test fun compactTranscriptKeepsComposerAboveRealKeyboard() = verifyTranscriptKeyboard(expanded = false)

    private fun verifyTranscriptKeyboard(expanded: Boolean) = withChat { scenario, id ->
        val draft = "Keyboard layout fixture\nSecond line"
        scenario.onActivity {
            it.toggleExpanded()
            if (!expanded) it.toggleExpanded()
            it.agentGoalInput.setText(draft)
        }
        instrumentation.waitForIdleSync()
        var originalHeight = 0
        scenario.onActivity { originalHeight = it.window.attributes.height }
        repeat(2) {
            scenario.onActivity { it.enterAgentComposerTextMode() }
            awaitKeyboard(scenario, true)
            scenario.onActivity { activity ->
                val metrics = activity.windowManager.currentWindowMetrics
                val imeTop = metrics.bounds.bottom - metrics.windowInsets.getInsets(WindowInsets.Type.ime()).bottom
                val windowPosition = IntArray(2)
                activity.window.decorView.getLocationOnScreen(windowPosition)
                assertEquals("Background leaks between composer and keyboard", imeTop,
                    windowPosition[1] + activity.window.decorView.height)
                assertEquals(0, activity.window.attributes.y)
                listOf(activity.agentGoalInput, activity.agentSubmitButton).forEach { view ->
                    val rect = Rect()
                    assertTrue("Composer control is not visible", view.getGlobalVisibleRect(rect))
                    assertEquals("Composer control is clipped", view.height, rect.height())
                    val location = IntArray(2)
                    view.getLocationOnScreen(location)
                    assertTrue("Composer control is behind IME", location[1] + view.height <= imeTop)
                }
                assertEquals(draft, activity.agentGoalInput.text.toString())
                assertEquals(id, activity.agentTranscriptStore.activeConversation().id)
            }
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            if (screenshot != null) {
                val file = java.io.File(instrumentation.targetContext.getExternalFilesDir(null),
                    "floating-keyboard-${if (expanded) "expanded" else "compact"}.png")
                file.outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                screenshot.recycle()
            }
            scenario.onActivity { it.exitAgentComposerTextMode(hideKeyboard = true) }
            awaitKeyboard(scenario, false)
            scenario.onActivity {
                assertEquals("Window height did not restore", originalHeight, it.window.attributes.height)
                assertEquals("Floating bottom margin did not restore", it.dp(8), it.window.attributes.y)
            }
        }
    }

    private fun awaitKeyboard(scenario: ActivityScenario<ScreenAssistantChatActivity>, visible: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var matched = false
        while (!matched && SystemClock.elapsedRealtime() < deadline) {
            scenario.onActivity {
                matched = it.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == visible
            }
            SystemClock.sleep(100)
        }
        assertTrue("Keyboard visibility did not become $visible", matched)
        SystemClock.sleep(500)
        instrumentation.waitForIdleSync()
    }

    @Test fun floatingWindowDoesNotBecomeTheHomeRoutingSource() = withChat { scenario, _ ->
        scenario.onActivity { activity ->
            assertNotSame(activity, AgentConversationWindows.screenAssistantRunner(allowInitializing = true))
        }
    }

    @Test fun readsAndCapturesTheCompleteUnderlyingWindowNotTheMiniChat() {
        instrumentation.context.startActivity(Intent().setClassName(instrumentation.context.packageName,
            PhoneUiFixtureActivity::class.java.name).putExtra("page_capture", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        SystemClock.sleep(500)
        withChat { scenario, _ ->
            scenario.onActivity { it.toggleExpanded() }
            val snapshot = requireNotNull(GalaxySSIAccessibilityService.readTargetUi())
            assertEquals(instrumentation.context.packageName, snapshot.packageName)
            assertTrue(snapshot.nodes.any { it.text == "Fixture idle" })
            assertFalse(snapshot.nodes.any { it.text.contains("Floating Agent UI fixture") })
            val file = PhoneUiScreenshot.capture(instrumentation.targetContext, snapshot.windowId)
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, bounds)
                assertTrue(bounds.outHeight > bounds.outWidth)
                assertTrue(bounds.outHeight > instrumentation.targetContext.resources.displayMetrics.heightPixels * 0.8f)
            } finally { file.delete() }
        }
    }

    @Test fun resizePreservesDraftConversationAndTheSameRenderer() = withChat { scenario, id ->
        scenario.onActivity { activity ->
            val adapter = activity.agentTranscriptAdapter
            activity.agentGoalInput.setText("\u4fdd\u7559\u8fd9\u4e2a\u8349\u7a3f\n\u7b2c\u4e8c\u6bb5")
            val compactHeight = activity.window.attributes.height
            activity.toggleExpanded()
            assertTrue(activity.window.attributes.height > compactHeight)
            activity.toggleExpanded()
            assertSame(adapter, activity.agentTranscriptAdapter)
            assertEquals(id, activity.agentTranscriptStore.activeConversation().id)
            assertEquals("\u4fdd\u7559\u8fd9\u4e2a\u8349\u7a3f\n\u7b2c\u4e8c\u6bb5", activity.agentGoalInput.text.toString())
        }
    }

    @Test fun recreationRestoresTheNormalWindowDraft() = withChat { scenario, id ->
        scenario.onActivity { activity ->
            activity.agentGoalInput.setText("\u91cd\u5efa\u540e\u4fdd\u7559\u8349\u7a3f")
            activity.conversationWindow.save()
        }
        scenario.recreate()
        awaitReady(scenario)
        scenario.onActivity { activity ->
            assertEquals(id, activity.agentTranscriptStore.activeConversation().id)
            assertEquals("\u91cd\u5efa\u540e\u4fdd\u7559\u8349\u7a3f", activity.agentGoalInput.text.toString())
        }
    }

    @Test fun receivesRichOutputThroughTheSharedTranscript() = withChat { scenario, id ->
        val store = AgentTranscriptStore(instrumentation.targetContext, ScreenAssistantChatActivity.WINDOW_KEY)
        val rich = AgentRichContentCodec.encode(listOf(AgentRichBlock("fixture-table", AgentRichBlockType.TABLE,
            columns = listOf("Item", "Status"), rows = listOf(listOf("Shared renderer", "OK")))))
        store.append(AgentTranscriptRole.ASSISTANT, "**Result**\n[Source](https://example.com/)",
            conversationId = id, turnId = "fixture-rich", taskId = "fixture-rich", richOutputJson = rich)
        scenario.onActivity { it.refreshAgentTranscriptWindow(id) }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var rendered = false
        var diagnostic = ""
        while (!rendered && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100)
            scenario.onActivity {
                rendered = it.agentTranscriptAdapter.itemCount > 0 &&
                    it.findViewById<View>(R.id.agentOutputViewport).visibility == View.VISIBLE
                diagnostic = "adapter=${it.agentTranscriptAdapter.itemCount} window=${it.agentTranscriptWindow.entries.size}" +
                    " viewport=${it.findViewById<View>(R.id.agentOutputViewport).visibility} cleared=${it.runtimePlaintextCleared}"
            }
        }
        assertTrue("Shared transcript did not render: $diagnostic", rendered)
    }

    @Test fun collapseSavesDraftWithoutCancellingAnAuthorizedRequest() = withChat { scenario, id ->
        val turn = "fixture-collapse-$id"
        val request = ScreenAssistantAnalysisRequest().apply { turnId = turn; automation = true }
        PhoneAssistantTaskControl.bind(turn, request)
        try {
            scenario.onActivity {
                it.agentGoalInput.setText("\u6536\u8d77\u4fdd\u7559")
                it.collapse()
            }
            assertFalse(request.isCancelled)
            assertEquals("\u6536\u8d77\u4fdd\u7559", AgentWindowStateStore(instrumentation.targetContext)
                .load(ScreenAssistantChatActivity.WINDOW_KEY, id).text)
        } finally { PhoneAssistantTaskControl.finish(turn) }
    }

    private fun withChat(test: (ActivityScenario<ScreenAssistantChatActivity>, String) -> Unit) {
        val context = instrumentation.targetContext
        val settings = context.getSharedPreferences("screen_assistant_v1", 0)
        val previous = settings.getString("conversation", "").orEmpty()
        val states = AgentWindowStateStore(context)
        val previousSelected = states.selected(ScreenAssistantChatActivity.WINDOW_KEY)
        val store = AgentTranscriptStore(context, ScreenAssistantChatActivity.WINDOW_KEY)
        val id = store.createAgentConversation("Floating Agent UI fixture").id
        states.select(ScreenAssistantChatActivity.WINDOW_KEY, id)
        val intent = Intent(context, ScreenAssistantChatActivity::class.java)
            .putExtra(AgentConversationWindows.WINDOW_KEY, ScreenAssistantChatActivity.WINDOW_KEY)
            .putExtra(AgentConversationWindows.CONVERSATION, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            ActivityScenario.launch<ScreenAssistantChatActivity>(intent).use { scenario ->
                awaitReady(scenario)
                test(scenario, id)
            }
        } finally {
            states.select(ScreenAssistantChatActivity.WINDOW_KEY, previousSelected)
            settings.edit().putString("conversation", previous).commit()
            store.deleteConversation(id)
        }
    }

    private fun awaitReady(scenario: ActivityScenario<ScreenAssistantChatActivity>) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var ready = false
        while (!ready && SystemClock.elapsedRealtime() < deadline) {
            scenario.onActivity { ready = !it.initialAgentHydrationPending }
            SystemClock.sleep(100)
        }
        assertTrue("Agent page hydration did not finish", ready)
        instrumentation.waitForIdleSync()
        SystemClock.sleep(300)
    }
}

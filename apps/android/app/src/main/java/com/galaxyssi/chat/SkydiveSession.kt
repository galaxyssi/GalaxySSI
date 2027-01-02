package com.galaxyssi.chat

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import com.galaxyssi.chat.ui.AgentChatShortcutBar
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class SkydiveSession(
    private val host: MainActivity,
    val global: Boolean = false,
    private val stop: () -> Unit
) : Application.ActivityLifecycleCallbacks {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)
    private val gate = SkydiveGate()
    private val shortcuts = host.findViewById<AgentChatShortcutBar>(R.id.agentChatShortcuts)
    private val floating = SkydiveFloat(host, stop)
    @Volatile private var foreground: Activity? = null
    @Volatile private var live = false
    @Volatile private var externalReady = false
    val prompt = SkydivePrompt()
    private val preferences = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
    private var externalAllowed = preferences.getBoolean("skydive_global_v1", false)
    private var localOnly = false

    private suspend fun authorizeExternal(): Boolean {
        if (!available() || localOnly) return false
        if (externalAllowed) return true
        val allowed = prompt.confirm(host, host.getString(R.string.skydive_global_detail), SkydiveNotice.ACCESS)
        if (!allowed || !available()) {
            localOnly = !allowed
            return false
        }
        externalAllowed = true
        preferences.edit().putBoolean("skydive_global_v1", true).apply()
        return true
    }
    private val device = SkydiveDevice(host.applicationContext, prompt)
    private val calls = SkydiveCalls(host) { foreground }
    private val textCall = SkydiveTextCall(host)
    var samsungText = false
    var callControls = false
    var systemControls = false
    var systemBack = false
    var visualTaps = false
    var windowTaps = false
    private val pointer = SkydivePointer(host)
    private val phone = SkydivePhone(host, prompt, pointer, floating, ::sessionActive, ::available)
    private var last: SkydiveScreen.Snapshot? = null
    val inApp get() = (foreground != null || externalReady) && job.isActive

    private fun unlocked() = host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        host.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
    private fun sessionActive() = global && live && job.isActive && unlocked() && GalaxySSIAccessibilityService.isActive()
    private fun available() = sessionActive() && inApp
    private fun controlsReady() = if (foreground == null) externalReady && pointer.visible
        else foreground?.hasWindowFocus() == true && pointer.visible

    suspend fun canShareScreen(): Boolean {
        if (!live || !inApp || !unlocked() || prompt.active || SkydiveCallPermissionActivity.asking) return false
        if (foreground != null) return current() != null
        if (!global || !externalReady || localOnly) return false
        val service = GalaxySSIAccessibilityService.targetService() ?: return false
        val generation = service.windowGeneration
        val allowed = try {
            service.videoReads.read {
                PhoneUiTargetReader(service).targetWindow(true, focusedOnly = true) != null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            false
        }
        return allowed && generation == service.windowGeneration &&
            GalaxySSIAccessibilityService.targetService() === service && available() &&
            foreground == null && externalReady && !localOnly && !prompt.active
    }

    // Dialog windows (conversation hub, report preview) can change without an Activity transition.
    private val syncWindow = object : Runnable {
        override fun run() {
            host.handler.removeCallbacks(this)
            if (!job.isActive) return
            val activity = foreground
            if (activity != null) {
                externalReady = false
                val window = SkydiveScreen.dialog(activity)?.window ?: activity.window
                floating.attach(window.decorView as? FrameLayout, live)
                if (unlocked()) pointer.attach(window.decorView) else pointer.clear()
            } else {
                val service = GalaxySSIAccessibilityService.targetService()
                if (!global || !unlocked() || service == null) {
                    pointer.clear()
                    if (externalReady) {
                        phone.reset()
                        prompt.dismiss()
                        job.cancelChildren()
                        gate.invalidate()
                    }
                    externalReady = false
                    floating.attach(null, false)
                    if (!global) return
                } else {
                    externalReady = runCatching { floating.global(service, live, this) }.getOrDefault(false)
                    if (externalReady) pointer.global(service) else pointer.clear()
                }
            }
            host.handler.postDelayed(this, 250)
        }
    }

    fun start() {
        host.application.registerActivityLifecycleCallbacks(this)
        onActivityResumed(host)
    }

    fun connected() {
        live = true
        shortcuts.showSkydive(true)
        syncWindow.run()
    }

    fun disconnected() {
        calls.reset()
        textCall.reset()
        samsungText = false
        callControls = false
        live = false
        visualTaps = false
        windowTaps = false
        last = null
        gate.invalidate()
        job.cancelChildren()
        phone.reset()
        prompt.dismiss()
        shortcuts.showSkydive(false)
    }

    fun close() {
        disconnected()
        job.cancel()
        pointer.clear()
        host.handler.removeCallbacks(syncWindow)
        host.application.unregisterActivityLifecycleCallbacks(this)
        floating.attach(null, false)
        foreground = null
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.taskId != host.taskId || activity.packageName != host.packageName ||
            activity is MainActivity && activity !== host) return
        foreground = activity
        phone.reset()
        prompt.dismiss()
        last = null
        syncWindow.run()
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity !== foreground) return
        pointer.clear()
        foreground = null
        prompt.dismiss()
        last = null
        syncWindow.run()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun current(): SkydiveScreen? {
        val activity = foreground ?: return null
        if (!live || !job.isActive || activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false)
            return null
        val screen = SkydiveScreen.current(host, activity) ?: return null
        if (screen.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return null
        return screen
    }

    private fun errorResult(reason: String) = JSONObject().put("ok", false).put("error", reason)

    fun execute(message: JSONObject, video: SkydiveVideo? = null, reply: (String, JSONObject) -> Unit) {
        if (!live || !job.isActive) return
        val started = android.os.SystemClock.elapsedRealtime()
        val id = message.optString("request_id")
        val cmd = message.optJSONObject("command") ?: return
        val action = cmd.optString("action")
        val target = cmd.optString("target")
        val inspect = action == "observe" && target.isNotEmpty()
        val compact = message.opt("compact_read_v1") == true
        val age = System.currentTimeMillis() - message.optLong("issued_ms")
        val canBack = global && systemBack && externalAllowed && !localOnly && foreground == null
        gate.begin(id, age, action, cmd.optString("revision"), target.isNotEmpty(),
            allowBack = canBack && cmd.optString("value").isEmpty() && phone.backAvailable())?.let {
            reply(id, errorResult(it))
            return
        }
        if (action == "stop") {
            stop()
            return
        }
        scope.launch {
            val result = try {
                val value = cmd.optString("value")
                val stream = video?.frames
                fun visualReady() = global && foreground == null && externalAllowed && !localOnly &&
                    available() && !prompt.active && android.os.Build.VERSION.SDK_INT >= 34 &&
                    (windowTaps || visualTaps && stream != null && video?.sharing(stream) == true)
                when {
                    target == "visual" && (action != "click" || !visualReady() || !canShareScreen()) ->
                        errorResult("visual_unavailable").put("dispatched", false)
                    action == "system" -> {
                        // The shade is not an app window. Never grant access to its underlying controls.
                        last = null
                        phone.reset()
                        if (!global || !systemControls) errorResult("unsupported")
                        else if (!available() || !authorizeExternal()) errorResult("not_authorized")
                        else if (target in SkydiveTextCall.targets) {
                            if (!samsungText || !callControls) errorResult("unsupported")
                            else calls.permissionError("call_state") ?: textCall.run(
                                target, value, cmd.optString("revision"), id
                            ) { available() && foreground == null && !prompt.active && samsungText }
                        } else if (target in SkydiveCallPlan.targets) {
                            if (!callControls) errorResult("unsupported")
                            else calls.run(target, value, cmd.optString("revision"), ::available)
                        } else device.control(target, value, id, ::available)
                    }
                    global && !SkydiveHandoff.await(::sessionActive, { controlsReady() }) ->
                        errorResult(if (sessionActive()) "window_not_ready" else "inactive")
                    global && action in setOf("device", "ask") -> {
                        last = null
                        phone.reset()
                        if (!available()) errorResult("inactive")
                        else if (action == "device" && !authorizeExternal()) errorResult("not_authorized")
                        else if (action == "device" && target in setOf("call_state", "telephony"))
                            calls.permissionError(target) ?: device.query(target, value, ::available)
                        else if (action == "device") device.query(target, value, ::available)
                        else clarify(value, cmd)
                    }
                    global && foreground == null -> if (authorizeExternal() && foreground == null)
                        phone.run(action, target, value, false, { encodeWindow(it, compact) }, ::visualReady)
                        else errorResult("not_authorized")
                    else -> perform(action, target, value, inspect)
                }
            } catch (e: SkydivePrompt.TimedOut) {
                errorResult("confirmation_timeout").put("dispatched", false)
                    .put("needs_user", true)
                    .put("needs_access", e.notice == SkydiveNotice.ACCESS)
            } catch (_: SkydivePrompt.Unavailable) {
                errorResult("notification_unavailable").put("dispatched", false)
            } catch (_: AccessibilityReadTimeout) {
                phone.reset()
                android.util.Log.w("GalaxySSIVoice", "Skydive accessibility read deadline exceeded")
                when {
                    action != "observe" && action != "verify" -> errorResult("operation_unverified")
                    !inspect && externalAllowed && foreground == null && available() &&
                        video != null && video.frames?.let(video::sharing) == true -> try {
                            phone.visualOnly()
                        } catch (e: CancellationException) { throw e }
                          catch (_: RuntimeException) { errorResult("controls_timeout") }
                    else -> errorResult("controls_timeout")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorResult("operation_unverified")
            }
            val receipt = when {
                !global || available() -> result
                !sessionActive() -> errorResult("inactive")
                // If focus changed while dispatching, don't pass targets from the old window.
                else -> errorResult("transition_unverified")
            }
            val recovery = receipt.optJSONObject("observation")
            // Hold the revision lease until both the tree and its optional companion image are ready.
            val observed = recovery ?: receipt
            if (canBack && foreground == null && observed.optBoolean("ok") && phone.backAvailable())
                observed.put("back_available", true)
            val windowImage = observed.optString("status") == "shared_once" && observed.optBoolean("pointer_window")
            if (global && foreground == null && externalAllowed && !localOnly && observed.optBoolean("ok") &&
                (observed.has("targets") || windowTaps && windowImage) && phone.supportsVisualTap() &&
                (windowTaps || visualTaps && video?.frames?.let(video::sharing) == true))
                observed.put("visual_click", true)
            val liveImage = if (video != null && !inspect && observed.optBoolean("ok") &&
                SkydiveReceipt.attachReference(compact, observed) &&
                observed.has("targets") && observed.optBoolean("settled", true) &&
                action !in setOf("move", "highlight", "device", "ask")) {
                try { contextFrame(video, observed) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null } // Image failure must never discard a mutation receipt.
            } else null
            if (receipt.optBoolean("visual_only") && liveImage == null) {
                receipt.put("ok", false).put("error", "controls_timeout").remove("status")
            }
            if (recovery != null && !receipt.optBoolean("ok") && recovery.optBoolean("ok") &&
                recovery.optBoolean("settled") && recovery.has("targets") && recovery.optString("status") == "observed") {
                recovery.put("revision", gate.complete())
            } else if (receipt.optBoolean("ok") && !receipt.has("revision") &&
                (receipt.has("targets") || receipt.optString("status") in setOf("shared_once", "pointed"))) {
                receipt.put("revision", gate.complete())
            } else if (!receipt.has("revision")) {
                last = null
                gate.invalidate()
            }
            if (live && job.isActive) {
                if (liveImage != null && observed.optString("revision").isNotBlank()) {
                    receipt.put("live_frame_v1", liveImage.put("revision", observed.getString("revision")))
                }
                val outcome = receipt.optString("error", receipt.optString("status"))
                    .takeIf { it.matches(Regex("[a-z_]{1,64}")) }.orEmpty()
                val phase = SkydiveReceipt.describe(action, receipt)
                android.util.Log.i("GalaxySSIVoice", "Skydive action=${action.take(12)} ok=${receipt.optBoolean("ok")} " +
                    "outcome=$outcome phase=$phase issued_age_ms=$age compact=$compact image_chars=${receipt.optString("jpeg").length}")
                reply(id, receipt.put("phone_elapsed_ms", android.os.SystemClock.elapsedRealtime() - started))
            }
        }
    }

    private suspend fun perform(action: String, target: String, value: String, inspect: Boolean): JSONObject {
        val page = current() ?: return errorResult("not_available_in_foreground")
        val before = page.snapshot()
        if ((action == "observe" && !inspect) || action == "verify") return report(before, "observed")
        if (!before.permits(last, action, target)) {
            val failure = errorResult("page_changed_observe_again").put("dispatched", false)
            if (before.samePage(last)) {
                delay(48)
                val fresh = current()?.snapshot()
                if (fresh != null && before.samePage(fresh) && before.targets == fresh.targets)
                    failure.put("observation", fresh.report("").put("status", "observed")
                        .put("ok", true).put("settled", true)).also { last = fresh }
            }
            return failure
        }
        if (global && action == "navigate" && target !in page.routes) {
            if (!authorizeExternal()) return errorResult("not_authorized")
            if (!page.window.decorView.hasWindowFocus()) delay(100)
            if (!before.permits(current()?.snapshot(), action, target)) return errorResult("page_changed")
            return phone.run(action, target, value, true, ::encodeBitmap)
        }
        if (action == "navigate") {
            if (target !in page.routes) return errorResult("destination_unavailable")
            val control = page.routeControl(target) ?: return errorResult("destination_unavailable")
            if (!control.isShown || !control.isEnabled || !control.hasOnClickListeners())
                return errorResult("destination_unavailable")
            // A shortcut can be laid out offscreen. Reveal it before resolving its actual tap point.
            if (control.skydiveBounds()?.width != control.width) {
                control.requestRectangleOnScreen(Rect(0, 0, control.width, control.height), true)
                delay(48)
            }
            val ready = current()?.takeIf { it.content === page.content && it.routeControl(target) === control }
                ?.snapshot() ?: return errorResult("page_changed")
            val bounds = control.skydiveBounds() ?: return errorResult("invisible")
            val tap = SkydiveGesture.control("click", "", bounds) ?: return errorResult("invisible")
            if (!pointer.moveTo(bounds.center) || !ready.permits(current()?.snapshot(), action, target) ||
                current()?.routeControl(target) !== control || !control.isEnabled || control.skydiveBounds() != bounds)
                return errorResult("page_changed_observe_again")
            pointer.show(tap)
            if (!tap.dispatchInView(control) { current()?.content === before.root && control.isShown && control.isEnabled })
                return errorResult("interrupted_or_unhandled")
            return verifyChange(ready).put("dispatched", true)
        }
        val item = before.targets[target]
        if (inspect) {
            if (item?.role != "visual") return errorResult("visual_unavailable")
            if (!unlocked() || prompt.active || !pointer.visible) return errorResult("inactive")
            val data = encodeVisual(item.view) ?: return errorResult("visual_unavailable")
            if (!unlocked() || current()?.content !== page.content || page.snapshot() != last) return errorResult("page_changed")
            return report(before, "shared_once").put("jpeg", data)
        }
        if (item != null && (action in SkydiveGesture.actions || action in setOf("click", "select", "long_click", "scroll"))) {
            val area = item.view.skydiveBounds() ?: return errorResult("invisible")
            val allowed = when (action) {
                "move" -> true
                "click", "select" -> item.role in setOf("open", "open_search", "open_chat", "open_thread", "option", "back") ||
                    action == "click" && item.role == "send" && item.draft != null
                "long_click" -> item.role == "visual" && item.view.isLongClickable
                "scroll" -> item.role == "scroll"
                "drag" -> item.role == "visual"
                else -> item.role in setOf("visual", "scroll")
            }
            if (!allowed) return errorResult("unsupported_control")
            val motion = (if (action in SkydiveGesture.actions) SkydiveGesture.parse(action, value, area)
                else SkydiveGesture.control(action, value, area)) ?: return errorResult("invalid_gesture")
            if (!pointer.moveTo(motion.paths.first().start) || !before.permits(current()?.snapshot(), action, target) ||
                item.view.skydiveBounds() != area) return errorResult("page_changed_observe_again")
            if (action == "move") return report(before, "pointed")
            pointer.show(motion)
            if (item.role == "send") {
                // performClick runs the same listener synchronously. Never enqueue a delayed touch-up
                // that could fire against a replacement draft or another thread.
                val fresh = current()?.snapshot()
                if (!before.permits(fresh, action, target)) return errorResult("page_changed_observe_again").put("dispatched", false)
                val accepted = page.composer()?.click(requireNotNull(item.draft), fresh?.targets?.get(target)?.draft) {
                    item.view.performClick()
                } ?: return errorResult("page_changed_observe_again").put("dispatched", false)
                return JSONObject().put("ok", true).put("dispatched", true)
                    .put("status", if (accepted) "submitted_verify_outcome" else "accepted_unverified")
            }
            if (!motion.dispatchInView(item.view) { current()?.content === before.root && item.view.isShown })
                return errorResult("interrupted_or_unhandled")
            return verifyChange(before).put("dispatched", true)
        }
        if (action == "highlight" && item != null) {
            val area = item.view.skydiveBounds() ?: return errorResult("invisible")
            if (!pointer.moveTo(area.center) || !before.permits(current()?.snapshot(), action, target) || item.view.skydiveBounds() != area)
                return errorResult("page_changed_observe_again")
            return if (highlight(item.view)) report(before, "highlighted") else errorResult("invisible")
        }
        if (action != "input") return errorResult("unavailable_or_requires_manual_action")
        val editor = item?.view as? EditText ?: return errorResult("not_editable")
        if (item.role !in setOf("draft", "search") || value.isBlank() || value.length > 2000)
            return errorResult("invalid_input")
        if (editor.text.toString() == value)
            return report(before, "text_already_present_not_submitted").put("dispatched", false)
        if (item.role == "draft" && !editor.text.isNullOrEmpty()) return errorResult("existing_draft")
        editor.setText(value)
        editor.setSelection(editor.length())
        if (editor.text.toString() != value) return errorResult("input_unverified")
        return verifyChange(before, editor, value).put("dispatched", true)
    }

    private suspend fun verifyChange(before: SkydiveScreen.Snapshot, editor: EditText? = null, value: String = ""): JSONObject {
        // Never replay an attempted operation. Poll for a changed, focused screen instead.
        val stable = SkydiveHandoff.Stability(before)
        repeat(9) {
            delay(if (it == 0) 40 else if (it < 3) 70 else 115)
            val after = current()?.snapshot()
            if (stable.sample(after, acceptUnchanged = editor != null) && after != null) {
                if (editor != null && (after.root !== before.root || !editor.isShown || editor.text.toString() != value))
                    return errorResult("input_unverified")
                return report(after, if (editor != null) "text_entered_not_submitted" else "screen_changed")
                    .put("settled", true)
            }
        }
        return errorResult("attempted_but_unverified_observe_again")
    }

    private fun report(snapshot: SkydiveScreen.Snapshot, status: String): JSONObject {
        last = snapshot
        return snapshot.report("").apply { remove("revision") }.put("ok", true).put("status", status)
    }

    private fun highlight(view: View): Boolean {
        val bounds = Rect()
        if (!view.getLocalVisibleRect(bounds)) return false
        val ring = GradientDrawable().apply {
            cornerRadius = host.dp(6).toFloat()
            setStroke(host.dp(2), Color.rgb(0, 171, 154))
            setBounds(bounds)
        }
        view.overlay.add(ring)
        host.handler.postDelayed({ view.overlay.remove(ring) }, 2300L)
        return true
    }

    private fun clarify(question: String, command: JSONObject): JSONObject {
        val options = command.optJSONArray("options") ?: return errorResult("choices_required")
        val choices = (0 until options.length()).map { options.getString(it).trim() }
        if (question.isBlank() || question.length > 240 || choices.size !in 2..5 ||
            choices.distinct().size != choices.size || choices.any { it.isBlank() || it.length > 100 })
            return errorResult("invalid_choices")
        return JSONObject().put("ok", true).put("status", "clarify_by_voice")
            .put("question", question).put("options", options)
    }

    private suspend fun contextFrame(video: SkydiveVideo, view: JSONObject): JSONObject? {
        val queue = video.frames ?: return null
        if (!video.sharing(queue) || !canShareScreen()) return null
        val app = foreground
        val snapshot = last
        val focus = if (app == null) phone.focus() ?: return null else null
        val frame = video.sample(queue) ?: return null
        // Use the same projection bytes as the video, never a second, broader screen capture.
        val room = minOf(94_000, 131_000 - view.toString().toByteArray().size)
        if (room < 8_000) return null
        val jpeg = withContext(Dispatchers.Default) {
            if (frame.jpeg.size * 4 / 3 + 4 <= room)
                return@withContext Base64.encodeToString(frame.jpeg, Base64.NO_WRAP)
            val image = android.graphics.BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: return@withContext null
            try { encodeJpeg(image, 800, room * 3 / 4 - 3) } finally { image.recycle() }
        } ?: return null
        val same = if (app == null) focus != null && focus == phone.focus()
            else snapshot != null && current()?.snapshot() == snapshot
        if (!same || foreground !== app || !video.sharing(queue) || !canShareScreen() ||
            SystemClock.elapsedRealtime() - frame.captured !in 0L..500L) return null
        return JSONObject().put("jpeg", jpeg).put("seq", frame.id).put("captured_ms", frame.captured)
    }

    private suspend fun encodeBitmap(source: Bitmap): String? = withContext(Dispatchers.Default) {
        encodeJpeg(source, 960, 96000)
    }

    private suspend fun encodeWindow(source: Bitmap, compact: Boolean): String? {
        if (!compact) return encodeBitmap(source)
        return withContext(Dispatchers.Default) {
            // Preserve the aspect ratio and the original window coordinate system.
            encodeJpeg(source, 860, SkydiveReceipt.COMPACT_JPEG_BYTES)
                ?: encodeJpeg(source, 704, 48_000)
                ?: encodeJpeg(source, 704, 96_000)
        }
    }

    private fun encodeJpeg(source: Bitmap, edge: Int, maxBytes: Int): String? {
        val scale = minOf(1f, edge.toFloat() / maxOf(source.width, source.height))
        val bitmap = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()),
            maxOf(1, (source.height * scale).toInt()), true)
        try {
            val bytes = ByteArrayOutputStream()
            for (quality in listOf(78, 58, 38)) {
                bytes.reset()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= maxBytes)
                    return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }
            return null
        } finally {
            if (bitmap !== source) bitmap.recycle()
        }
    }

    private suspend fun encodeVisual(view: View): String? {
        val rect = Rect()
        if (!view.getLocalVisibleRect(rect) || rect.isEmpty) return null
        val scale = minOf(1f, 768f / maxOf(rect.width(), rect.height()))
        val bitmap = Bitmap.createBitmap(maxOf(1, (rect.width() * scale).toInt()),
            maxOf(1, (rect.height() * scale).toInt()), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            canvas.scale(scale, scale)
            canvas.translate(-rect.left.toFloat(), -rect.top.toFloat())
            view.draw(canvas)
            return encodeBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}

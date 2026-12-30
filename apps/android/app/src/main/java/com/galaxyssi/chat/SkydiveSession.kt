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
    private val prompt = SkydivePrompt({ foreground }, stop)
    private val device = SkydiveDevice(host.applicationContext, prompt)
    private val phone = SkydivePhone(host, prompt, ::available)
    private var last: SkydiveScreen.Snapshot? = null
    val inApp get() = (foreground != null || externalReady) && job.isActive

    private fun unlocked() = host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
        host.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
    private fun available() = global && live && inApp && unlocked() && GalaxySSIAccessibilityService.isActive()

    // Dialog windows (conversation hub, report preview) can change without an Activity transition.
    private val syncWindow = object : Runnable {
        override fun run() {
            host.handler.removeCallbacks(this)
            if (!job.isActive) return
            val activity = foreground
            if (activity != null) {
                externalReady = false
                val window = prompt.window ?: SkydiveScreen.dialog(activity)?.window ?: activity.window
                floating.attach(window.decorView as? FrameLayout, live)
            } else {
                val service = GalaxySSIAccessibilityService.targetService()
                if (!global || !unlocked() || service == null) {
                    if (externalReady) {
                        phone.reset()
                        prompt.dismiss()
                        job.cancelChildren()
                        gate.invalidate()
                    }
                    externalReady = false
                    floating.attach(null, false)
                    if (!global) return
                } else externalReady = runCatching { floating.global(service, live) }.getOrDefault(false)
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
        live = false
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

    fun execute(message: JSONObject, reply: (String, JSONObject) -> Unit) {
        if (!live || !job.isActive) return
        val id = message.optString("request_id")
        val cmd = message.optJSONObject("command") ?: return
        val action = cmd.optString("action")
        val target = cmd.optString("target")
        val inspect = action == "observe" && target.isNotEmpty()
        val age = System.currentTimeMillis() - message.optLong("issued_ms")
        gate.begin(id, age, action, cmd.optString("revision"), target.isNotEmpty())?.let {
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
                when {
                    global && action in setOf("device", "ask") -> {
                        last = null
                        phone.reset()
                        if (!available()) errorResult("inactive")
                        else if (action == "device") device.query(target, value, ::available)
                        else clarify(value, cmd)
                    }
                    global && foreground == null -> phone.run(action, target, value, false, ::encodeBitmap)
                    else -> perform(action, target, value, inspect)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorResult("operation_unverified")
            }
            if (result.optString("status") == "observed" && !result.has("revision")) {
                result.put("revision", gate.complete())
            } else if (!result.has("revision")) {
                last = null
                gate.invalidate()
            }
            if (live && job.isActive) {
                android.util.Log.i("GalaxySSIVoice", "Skydive action=${action.take(12)} ok=${result.optBoolean("ok")}")
                reply(id, if (global && !available()) errorResult("inactive") else result)
            }
        }
    }

    private suspend fun perform(action: String, target: String, value: String, inspect: Boolean): JSONObject {
        val page = current() ?: return errorResult("not_available_in_foreground")
        val before = page.snapshot()
        if ((action == "observe" && !inspect) || action == "verify") return report(before, "observed")
        if (before != last) return errorResult("page_changed_observe_again")
        if (global && action == "navigate" && target !in page.routes)
            return phone.run(action, target, value, true, ::encodeBitmap)
        val item = before.targets[target]
        if (inspect) {
            if (item?.role != "visual") return errorResult("visual_unavailable")
            if (!prompt.confirm(host, host.getString(R.string.skydive_share))) return errorResult("not_shared")
            delay(150)
            if (page.snapshot() != last || current()?.content !== page.content) return errorResult("page_changed")
            val data = encodeVisual(item.view) ?: return errorResult("visual_unavailable")
            if (current()?.content !== page.content || page.snapshot() != last) return errorResult("page_changed")
            return report(before, "shared_once").put("jpeg", data)
        }
        val handled = when (action) {
            "navigate" -> page.navigate(target)
            "back" -> page.back()
            "scroll" -> item?.role == "scroll" && scroll(item.view, value)
            "highlight" -> item != null && highlight(item.view)
            "click", "select" -> item != null && item.role in setOf("open", "open_search", "open_chat",
                "open_thread", "option") && item.view.performClick()
            "input" -> {
                val editor = item?.view as? EditText ?: return errorResult("not_editable")
                if (item.role !in setOf("draft", "search") || value.isBlank() || value.length > 2000)
                    return errorResult("invalid_input")
                if (item.role == "draft" && !editor.text.isNullOrEmpty()) return errorResult("existing_draft")
                editor.setText(value)
                editor.setSelection(editor.length())
                editor.text.toString() == value
            }
            else -> false
        }
        if (!handled) return errorResult("unavailable_or_requires_manual_action")
        if (action == "highlight") return report(before, "highlighted")
        // Never replay an attempted operation. Poll for a changed, focused screen instead.
        repeat(8) {
            delay(120)
            val after = current()?.snapshot()
            if (after != null && (action == "input" || after != before)) {
                if (action == "navigate" && after.page != target) return@repeat
                if (action == "input" && (after.root !== before.root || item?.view?.isShown != true ||
                        (item?.view as? EditText)?.text?.toString() != value))
                    return errorResult("input_unverified")
                return report(after, if (action == "input") "text_entered_not_submitted" else "screen_changed")
            }
        }
        return errorResult("attempted_but_unverified_observe_again")
    }

    private fun report(snapshot: SkydiveScreen.Snapshot, status: String): JSONObject {
        last = snapshot
        return snapshot.report(gate.complete()).put("ok", true).put("status", status)
    }

    private fun scroll(view: View, direction: String): Boolean {
        val vertical = direction == "up" || direction == "down"
        val sign = when (direction) {
            "up", "left" -> -1
            "down", "right" -> 1
            else -> return false
        }
        if (vertical && view.canScrollVertically(sign)) {
            val delta = sign * view.height * 3 / 4
            if (view is android.widget.AbsListView) view.scrollListBy(delta) else view.scrollBy(0, delta)
        } else if (!vertical && view.canScrollHorizontally(sign)) {
            view.scrollBy(sign * view.width * 3 / 4, 0)
        } else return false
        return true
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

    private suspend fun clarify(question: String, command: JSONObject): JSONObject {
        val options = command.optJSONArray("options") ?: return errorResult("choices_required")
        val choices = (0 until options.length()).map { options.getString(it).trim() }
        if (question.isBlank() || question.length > 240 || choices.size !in 2..5 ||
            choices.distinct().size != choices.size || choices.any { it.isBlank() || it.length > 100 })
            return errorResult("invalid_choices")
        val selection = prompt.choose(question, choices) ?: return errorResult("cancelled")
        return JSONObject().put("ok", true).put("status", "preference_only").put("choice", choices[selection])
    }

    private suspend fun encodeBitmap(source: Bitmap): String? = withContext(Dispatchers.Default) {
        val scale = minOf(1f, 960f / maxOf(source.width, source.height))
        val bitmap = Bitmap.createScaledBitmap(source, maxOf(1, (source.width * scale).toInt()),
            maxOf(1, (source.height * scale).toInt()), true)
        try {
            val bytes = ByteArrayOutputStream()
            for (quality in listOf(78, 58, 38)) {
                bytes.reset()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= 96000)
                    return@withContext Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }
            null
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

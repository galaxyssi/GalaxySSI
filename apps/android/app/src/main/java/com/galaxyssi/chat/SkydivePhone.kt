package com.galaxyssi.chat

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/** Live, foreground-only phone operations. No stored screenshots or coordinate-based retries. */
internal class SkydivePhone(
    private val host: MainActivity, private val prompt: SkydivePrompt, private val active: () -> Boolean
) {
    private data class Observation(val service: GalaxySSIAccessibilityService, val window: Int, val revision: String)
    private var observation: Observation? = null
    private var clearMark: Runnable? = null
    private val turn = "skydive:" + java.util.UUID.randomUUID()
    private val policy = SkydivePhonePolicy
    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)
    private fun success(status: String) = JSONObject().put("ok", true).put("status", status)

    fun reset() {
        observation = null
        clearMark?.run()
        clearMark = null
    }

    private fun targets(frame: PhoneUiSnapshot) = frame.nodes.filter {
        it.enabled && !it.password && (it.clickable || it.editable || it.scrollable || it.longClickable)
    }.take(100)

    private fun report(service: GalaxySSIAccessibilityService, frame: PhoneUiSnapshot): JSONObject {
        observation = Observation(service, frame.windowId, frame.revision)
        val visible = frame.nodes.asSequence().map(policy::visible).filter(String::isNotEmpty).distinct().take(90).toList()
        val items = targets(frame).mapIndexed { index, node ->
            JSONObject().put("id", "p$index").put("label", policy.label(frame, node).take(100))
                .put("type", node.className.substringAfterLast('.')).put("click", node.clickable)
                .put("long_click", node.longClickable).put("input", node.editable).put("scroll", node.scrollable)
                .put("selected", node.checked)
        }
        return success("observed").put("page", frame.packageName).put("targets", JSONArray(items))
            .put("visible", JSONArray(visible)).put("window_image", Build.VERSION.SDK_INT >= 34)
            .put("partial", frame.truncated || frame.nodes.size > 90)
    }

    suspend fun run(action: String, target: String, value: String, local: Boolean,
                    encode: suspend (Bitmap) -> String?): JSONObject {
        val service = GalaxySSIAccessibilityService.targetService() ?: return fail("accessibility_unavailable")
        val reader = PhoneUiTargetReader(service)
        val coroutine = currentCoroutineContext()
        fun enabled() = coroutine.isActive && active() && GalaxySSIAccessibilityService.targetService() === service
        if (!enabled()) return fail("inactive")
        val frame = if (local) null else {
            withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) } ?: return fail("no_focused_app")
        }
        if (!enabled()) return fail("inactive")
        if (frame != null && policy.protectedPage(frame)) return fail("protected_screen_user_takeover")
        if (frame != null) {
            val pkg = frame.packageName
            val permission = when {
                pkg == android.provider.Telephony.Sms.getDefaultSmsPackage(host) -> android.Manifest.permission.READ_SMS
                pkg.endsWith(".contacts") -> android.Manifest.permission.READ_CONTACTS
                else -> null
            }
            if (permission != null && host.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return fail("android_permission_required").put("permission", permission)
        }
        if (frame != null && (action == "verify" || action == "observe" && target.isEmpty()))
            return report(service, frame)
        val expected = observation
        observation = null
        if (frame != null && expected != Observation(service, frame.windowId, frame.revision))
            return fail("page_changed_observe_again")
        fun sameWindow(): Boolean {
            if (!enabled()) return false
            if (local) return host.hasWindowFocus() && !host.isFinishing && !host.runtimePlaintextCleared
            return reader.targetWindow(true, focusedOnly = true)?.id == frame?.windowId
        }
        if (action == "navigate") {
            val dispatched = when {
                target == "home" -> sameWindow() && GalaxySSIAccessibilityService.performGlobalHome()
                target == "recents" -> sameWindow() && GalaxySSIAccessibilityService.performGlobalRecents()
                target.startsWith("app:") -> return openApp(service, target.removePrefix("app:"), ::sameWindow)
                target == "dial" || target.startsWith("sms:") -> {
                    val number = if (target == "dial") value.trim() else target.removePrefix("sms:").trim()
                    if (!number.matches(Regex("\\+?[0-9][0-9 ()-]{1,30}"))) return fail("invalid_phone_number")
                    val intent = if (target == "dial") Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
                        else Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", value)
                    if (!sameWindow()) return fail("page_changed")
                    launch(service, intent)
                }
                else -> false
            }
            return attempted(dispatched)
        }
        if (frame == null) return fail("no_external_window")
        if (action == "back") return attempted(sameWindow() && GalaxySSIAccessibilityService.performGlobalBack())
        if (action == "observe" && target == "window") {
            if (Build.VERSION.SDK_INT < 34) return fail("window_image_unavailable")
            if (!prompt.confirm(host, host.getString(R.string.skydive_window) + "\n" + frame.packageName))
                return fail("not_shared")
            delay(220)
            if (!sameWindow() || !unchanged(reader, frame)) return fail("page_changed")
            val bitmap = capture(service, frame.windowId) ?: return fail("window_image_unavailable")
            val jpeg = try { encode(bitmap) } finally { bitmap.recycle() }
            if (jpeg == null || !sameWindow() || !unchanged(reader, frame)) return fail("image_unverified")
            return success("shared_once").put("jpeg", jpeg)
        }
        val index = target.removePrefix("p").toIntOrNull() ?: return fail("unknown_target")
        val node = targets(frame).getOrNull(index)?.takeIf { target == "p$index" } ?: return fail("unknown_target")
        if (action == "highlight") {
            if (!sameWindow()) return fail("page_changed")
            highlight(service, node)
            return success("highlighted")
        }
        val operation = policy.operation(action, value, node) ?: return fail("unsupported_control")
        val label = policy.label(frame, node)
        when (policy.decide(operation, label, node)) {
            SkydivePhonePolicy.Decision.MANUAL -> return fail("user_takeover_required")
            SkydivePhonePolicy.Decision.CONFIRM -> {
                val verb = when (operation) {
                    "set_text" -> R.string.skydive_replace
                    "long_click" -> R.string.skydive_long
                    else -> R.string.skydive_click
                }
                val detail = if (operation == "set_text") value else label.ifBlank { host.getString(R.string.skydive_unnamed) }
                if (!sameWindow()) return fail("page_changed")
                highlight(service, node)
                if (!prompt.confirm(host, host.getString(R.string.skydive_confirm_action, frame.packageName,
                        host.getString(verb), detail))) return fail("cancelled")
                delay(220)
            }
            SkydivePhonePolicy.Decision.PROCEED -> Unit
        }
        if (!sameWindow()) return fail("page_changed")
        val accepted = withContext(Dispatchers.IO) {
            PhoneAssistantTaskControl.screenOperation(turn, { !enabled() }) {
                if (PhoneAssistantTaskControl.hasActiveTask()) return@screenOperation false
                val fresh = reader.snapshot(focusedOnly = true) ?: return@screenOperation false
                if (fresh.revision != frame.revision) return@screenOperation false
                reader.dispatch(fresh, frame.windowId, frame.revision, node.path, operation, value,
                    focusedOnly = true, active = ::enabled)
            }
        }
        if (!accepted) return fail("action_not_accepted_observe_again")
        repeat(5) {
            delay(140)
            if (!enabled()) return fail("interrupted")
            val after = withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) }
            if (after != null && after.revision != frame.revision) {
                if (operation == "set_text" && after.windowId == frame.windowId &&
                    after.nodes.any { it.path == node.path && it.editable && !it.textTruncated && it.text == value })
                    return success("text_entered_not_submitted")
                return success("screen_changed_verify_outcome")
            }
        }
        return success("accepted_unverified")
    }

    private fun attempted(accepted: Boolean) = if (accepted) success("accepted_verify_foreground")
        else fail("not_dispatched")

    private suspend fun unchanged(reader: PhoneUiTargetReader, frame: PhoneUiSnapshot) =
        withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true)?.revision == frame.revision }

    private suspend fun openApp(service: GalaxySSIAccessibilityService, raw: String, current: () -> Boolean): JSONObject {
        val query = raw.trim()
        if (query.isBlank()) return fail("app_name_required")
        val pm = service.packageManager
        val matches = withContext(Dispatchers.IO) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val all = pm.queryIntentActivities(intent, 0).mapNotNull {
                val pkg = it.activityInfo?.packageName ?: return@mapNotNull null
                if (!it.activityInfo.exported || !PhoneUiObservationPolicy.canMutatePackage(pkg)) return@mapNotNull null
                pkg to it.loadLabel(pm).toString()
            }.distinctBy { it.first }
            all.filter { it.first == query || it.second.equals(query, true) }.ifEmpty {
                all.filter { it.second.contains(query, true) }
            }
        }
        if (matches.isEmpty()) return fail("app_not_found")
        if (matches.size > 10) return fail("narrow_app_name")
        if (!current()) return fail("page_changed")
        val choice = if (matches.size == 1) 0 else {
            val selected = prompt.choose(host.getString(R.string.skydive_pick_app),
                matches.map { it.second + "\n" + it.first }) ?: return fail("cancelled")
            delay(220)
            selected
        }
        val pkg = matches[choice].first
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return fail("not_launchable")
        if (!current()) return fail("page_changed")
        if (!launch(service, intent)) return fail("launch_unavailable")
        repeat(8) {
            delay(180)
            if (!active()) return fail("inactive")
            if (service.rootInActiveWindow?.packageName?.toString() == pkg)
                return success("foreground_verified").put("page", pkg)
        }
        return success("launch_requested_unverified")
    }

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    private fun highlight(service: GalaxySSIAccessibilityService, node: PhoneUiNode) {
        clearMark?.run()
        val (left, top, r, b) = node.bounds.split(',').map(String::toInt)
        val wm = requireNotNull(service.getSystemService(WindowManager::class.java))
        val ring = View(service).apply {
            background = GradientDrawable().apply { setStroke(host.dp(3), Color.rgb(0, 171, 154)) }
        }
        wm.addView(ring, SkydiveFloat.overlayParams(r - left, b - top).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            x = left
            y = top
        })
        val remove = Runnable { runCatching { if (ring.isAttachedToWindow) wm.removeViewImmediate(ring) } }
        clearMark = remove
        host.handler.postDelayed(remove, 2000)
    }

    @android.annotation.TargetApi(34)
    private suspend fun capture(service: GalaxySSIAccessibilityService, window: Int): Bitmap? =
        kotlinx.coroutines.withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine<Bitmap?> { callback ->
                service.takeScreenshotOfWindow(window, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val bitmap = try {
                            if (callback.isActive) Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false) else null
                        } finally { result.hardwareBuffer.close() }
                        if (callback.isActive) callback.resume(bitmap) else bitmap?.recycle()
                    }
                    override fun onFailure(errorCode: Int) { if (callback.isActive) callback.resume(null) }
                })
            }
        }
}

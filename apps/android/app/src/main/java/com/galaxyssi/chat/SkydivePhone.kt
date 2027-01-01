package com.galaxyssi.chat

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import com.galaxyssi.chat.SkydiveGesture.Area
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
    private val host: MainActivity, private val prompt: SkydivePrompt, private val pointer: SkydivePointer,
    private val sessionActive: () -> Boolean,
    private val active: () -> Boolean
) {
    private data class Observation(val service: GalaxySSIAccessibilityService, val window: Int, val revision: String)
    private var observation: Observation? = null
    private var imageArea: Area? = null
    private var clearMark: Runnable? = null
    private val turn = "skydive:" + java.util.UUID.randomUUID()
    private val policy = SkydivePhonePolicy
    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)
    private fun success(status: String) = JSONObject().put("ok", true).put("status", status)

    fun reset() {
        observation = null
        imageArea = null
        clearMark?.run()
        clearMark = null
    }

    private fun targets(frame: PhoneUiSnapshot) = frame.nodes.filter {
        it.enabled && !it.password && (it.clickable || it.editable || it.scrollable || it.longClickable)
    }.take(100)

    private fun report(service: GalaxySSIAccessibilityService, frame: PhoneUiSnapshot): JSONObject {
        observation = Observation(service, frame.windowId, frame.revision)
        imageArea = null
        val visible = frame.nodes.asSequence().map(policy::visible).filter(String::isNotEmpty).distinct().take(90).toList()
        val items = targets(frame).mapIndexed { index, node ->
            JSONObject().put("id", "p$index").put("label", policy.label(frame, node).take(100))
                .put("type", node.className.substringAfterLast('.')).put("click", node.clickable)
                .put("long_click", node.longClickable).put("input", node.editable).put("scroll", node.scrollable)
                .put("selected", node.checked).put("bounds", node.bounds)
        }
        return success("observed").put("page", frame.packageName).put("targets", JSONArray(items))
            .put("visible", JSONArray(visible)).put("window_image", Build.VERSION.SDK_INT >= 34)
            .put("partial", frame.truncated || frame.nodes.size > 90)
    }

    private fun observationError(frame: PhoneUiSnapshot): JSONObject? {
        if (policy.protectedPage(frame)) return fail("protected_screen_user_takeover")
        val permission = when {
            frame.packageName == android.provider.Telephony.Sms.getDefaultSmsPackage(host) -> android.Manifest.permission.READ_SMS
            frame.packageName.endsWith(".contacts") -> android.Manifest.permission.READ_CONTACTS
            else -> null
        }
        if (permission != null && host.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return fail("android_permission_required").put("permission", permission)
        return null
    }

    suspend fun run(action: String, target: String, value: String, local: Boolean,
                    encode: suspend (Bitmap) -> String?): JSONObject {
        val service = GalaxySSIAccessibilityService.targetService() ?: return fail("accessibility_unavailable")
        val reader = PhoneUiTargetReader(service, navigationHints = true)
        val coroutine = currentCoroutineContext()
        fun enabled() = coroutine.isActive && active() && GalaxySSIAccessibilityService.targetService() === service
        if (!enabled()) return fail("inactive")
        val frame = if (local) null else {
            withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) } ?: return fail("no_focused_app")
        }
        if (!enabled()) return fail("inactive")
        if (frame != null) observationError(frame)?.let { return it }
        if (frame != null && (action == "verify" || action == "observe" && target.isEmpty()))
            return settledObservation(service, reader, frame, ::enabled)
        val expected = observation
        val shared = imageArea
        observation = null
        imageArea = null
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
        if (action == "observe" && target == "window") {
            if (Build.VERSION.SDK_INT < 34) return fail("window_image_unavailable")
            if (prompt.active || !pointer.visible) return fail("inactive")
            if (!sameWindow() || !unchanged(reader, frame)) return fail("page_changed")
            val area = focusedArea(reader, frame) ?: return fail("page_changed")
            val bitmap = capture(service, frame.windowId) ?: return fail("window_image_unavailable")
            val aligned = kotlin.math.abs(bitmap.width - area.width) <= 1 && kotlin.math.abs(bitmap.height - area.height) <= 1
            val boxes = linkedMapOf<String, Area>()
            val marks: List<String>
            val jpeg = try {
                if (aligned) targets(frame).forEachIndexed { index, node ->
                    bounds(node, area)?.let { boxes["p$index"] = it }
                }
                marks = if (aligned) withContext(Dispatchers.Default) {
                    SkydiveMarks.draw(bitmap, area, boxes)
                } else emptyList()
                encode(bitmap)
            } finally { bitmap.recycle() }
            if (jpeg == null || !sameWindow() || !unchanged(reader, frame) || area != focusedArea(reader, frame))
                return fail("image_unverified")
            observation = expected
            val result = success("shared_once").put("jpeg", jpeg).put("pointer_window", aligned)
            if (aligned) {
                imageArea = area
                val centers = JSONObject()
                boxes.forEach { (id, box) -> centers.put(id, area.coordinates(box.center)) }
                result.put("centers_1000", centers).put("marked_ids", JSONArray(marks))
            }
            return result
        }
        val selected = target.removePrefix("p").toIntOrNull()?.let { index ->
            targets(frame).getOrNull(index)?.takeIf { target == "p$index" }
        }
        if (action in SkydiveGesture.actions || action in setOf("click", "select", "long_click", "scroll")) {
            val window = focusedArea(reader, frame) ?: return fail("page_changed")
            val area = when {
                target == "window" && window == shared -> window
                selected != null && !selected.editable -> {
                    if (action !in SkydiveGesture.actions && policy.operation(action, value, selected) == null)
                        return fail("unsupported_control")
                    bounds(selected, window)
                }
                else -> null
            } ?: return fail("target_or_shared_window_required")
            val motion = (if (action in SkydiveGesture.actions || selected == null)
                SkydiveGesture.parse(action, value, area) else SkydiveGesture.control(action, value, area))
                ?: return fail("invalid_gesture")
            val start = motion.paths.first().start
            if (action == "move") {
                if (!sameWindow() || !pointer.moveTo(start) || !unchanged(reader, frame) || !sameWindow())
                    return fail("page_changed")
                observation = expected
                imageArea = shared
                return success("pointed")
            }
            val contacts = motion.paths.flatMap { listOf(it.start, it.end) }
            val hits = frame.nodes.filter { node ->
                bounds(node, window)?.let { box -> contacts.any(box::contains) } == true
            }
            val review = policy.review(frame, hits, action, alignedImage = shared == window)
            android.util.Log.i("GalaxySSIVoice", "Skydive pointer decision=${review.decision} reason=${review.reason}")
            if (review.decision == SkydivePhonePolicy.Decision.MANUAL) return fail("user_takeover_required")
            if (review.decision == SkydivePhonePolicy.Decision.REOBSERVE) {
                val hitPaths = hits.mapTo(hashSetOf()) { it.path }
                val ids = targets(frame).mapIndexedNotNull { index, node -> "p$index".takeIf { node.path in hitPaths } }
                return fail("target_unresolved").put("dispatched", false).put("reason", review.reason)
                    .put("attempted_point_1000", window.coordinates(start)).put("previous_hit_ids", JSONArray(ids))
            }
            if (!sameWindow() || !pointer.moveTo(start) || !sameWindow()) return fail("page_changed")
            if (review.decision == SkydivePhonePolicy.Decision.CONFIRM) {
                if (!unchanged(reader, frame)) return fail("page_changed")
                val detail = review.title.ifBlank { host.getString(R.string.skydive_unnamed) }
                if (!prompt.confirm(host, host.getString(R.string.skydive_confirm_action,
                        frame.packageName, host.getString(when (action) {
                            "drag" -> R.string.skydive_drag
                            "swipe" -> R.string.skydive_swipe
                            "pinch" -> R.string.skydive_pinch
                            "long_click" -> R.string.skydive_long
                            else -> R.string.skydive_click
                        }), detail), SkydiveNotice.IMPORTANT)) return fail("cancelled")
                if (!SkydiveHandoff.await(::enabled, ::sameWindow)) return fail("window_not_ready")
            }
            val completed = dispatch(service, reader, frame, window, motion, ::enabled)
            if (!completed) return fail("gesture_interrupted_or_unverified")
            return afterAction(service, reader, frame, action, null, value, ::enabled).put("dispatched", true)
        }
        val node = selected ?: return fail("unknown_target")
        if (action == "highlight") {
            val area = focusedArea(reader, frame)?.let { bounds(node, it) } ?: return fail("invisible")
            if (!sameWindow() || !pointer.moveTo(area.center) || !unchanged(reader, frame) || !sameWindow())
                return fail("page_changed")
            highlight(service, node)
            return success("highlighted")
        }
        if (action != "input") return fail("unsupported_control")
        val operation = policy.operation(action, value, node) ?: return fail("unsupported_control")
        val label = policy.label(frame, node)
        when (policy.decide(operation, label, node)) {
            SkydivePhonePolicy.Decision.MANUAL -> return fail("user_takeover_required")
            SkydivePhonePolicy.Decision.REOBSERVE -> return fail("target_unresolved").put("dispatched", false)
            SkydivePhonePolicy.Decision.CONFIRM -> {
                if (!sameWindow()) return fail("page_changed")
                highlight(service, node)
                if (!prompt.confirm(host, host.getString(R.string.skydive_confirm_action, frame.packageName,
                        host.getString(R.string.skydive_replace), value), SkydiveNotice.REPLACE)) return fail("cancelled")
                if (!SkydiveHandoff.await(::enabled, ::sameWindow)) return fail("window_not_ready")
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
        return afterAction(service, reader, frame, operation, node, value, ::enabled).put("dispatched", true)
    }

    private suspend fun dispatch(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            frame: PhoneUiSnapshot, window: Area, motion: SkydiveGesture, enabled: () -> Boolean) =
        withContext(Dispatchers.IO) {
            PhoneAssistantTaskControl.screenOperation(turn, { !enabled() }) {
                if (PhoneAssistantTaskControl.hasActiveTask() || !enabled() ||
                    reader.snapshot(focusedOnly = true)?.revision != frame.revision) return@screenOperation false
                fun ready() = enabled() && focusedArea(reader, frame) == window && unobscured(service, frame, motion)
                if (!ready()) return@screenOperation false
                host.handler.post { if (enabled()) pointer.show(motion) }
                service.dispatchSkydive(motion, ::ready)
            }
        }

    private fun focusedArea(reader: PhoneUiTargetReader, frame: PhoneUiSnapshot): Area? {
        val window = reader.targetWindow(true, focusedOnly = true)?.takeIf { it.id == frame.windowId } ?: return null
        if (Build.VERSION.SDK_INT >= 30 && window.displayId != android.view.Display.DEFAULT_DISPLAY) return null
        val rect = Rect().also(window::getBoundsInScreen)
        if (rect.isEmpty || rect.left < 0 || rect.top < 0) return null
        return Area(rect.left, rect.top, rect.right, rect.bottom)
    }

    private fun bounds(node: PhoneUiNode, window: Area): Area? {
        val n = node.bounds.split(',').map { it.toIntOrNull() ?: return null }
        if (n.size != 4) return null
        return Area(maxOf(n[0], window.left), maxOf(n[1], window.top), minOf(n[2], window.right),
            minOf(n[3], window.bottom)).takeIf { it.width > 0 && it.height > 0 }
    }

    private fun unobscured(service: GalaxySSIAccessibilityService, frame: PhoneUiSnapshot, gesture: SkydiveGesture): Boolean {
        val windows = service.windows
        val owner = windows.singleOrNull { it.isFocused && it.id == frame.windowId } ?: return false
        return windows.none { w ->
            if (w.layer <= owner.layer || w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@none false
            val rect = Rect().also(w::getBoundsInScreen)
            gesture.paths.any { p -> Rect.intersects(rect, Rect(minOf(p.start.x, p.end.x).toInt(),
                minOf(p.start.y, p.end.y).toInt(), maxOf(p.start.x, p.end.x).toInt() + 1,
                maxOf(p.start.y, p.end.y).toInt() + 1)) }
        }
    }

    private suspend fun settledObservation(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            first: PhoneUiSnapshot, enabled: () -> Boolean): JSONObject {
        val stable = SkydiveHandoff.Stability<String>()
        stable.sample(first.revision)
        repeat(5) {
            delay(70)
            if (!enabled()) return fail("inactive")
            val next = withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) }
                ?: return fail("no_focused_app")
            if (!enabled()) return fail("inactive")
            if (next.windowId != first.windowId || next.packageName != first.packageName) return fail("page_changed")
            observationError(next)?.let { return it }
            if (stable.sample(next.revision)) return report(service, next).put("settled", true)
        }
        return fail("page_unsettled")
    }

    private suspend fun afterAction(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            frame: PhoneUiSnapshot, operation: String, node: PhoneUiNode?, value: String, enabled: () -> Boolean): JSONObject {
        // A first change is often an animation. Return the settled page, not the first transitional tree.
        val stable = SkydiveHandoff.Stability(frame.revision)
        repeat(7) { attempt ->
            delay(if (attempt == 0) 48 else 80)
            if (!enabled()) return fail("interrupted")
            val after = withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) }
            if (!enabled()) return fail("interrupted")
            if (after == null) {
                stable.sample(null)
                return@repeat
            }
            if (after.packageName != frame.packageName || observationError(after) != null)
                return success("screen_changed_verify_outcome")
            val changed = after.revision != frame.revision
            if (!stable.sample(after.revision, acceptUnchanged = attempt >= 6)) return@repeat
            val outcome = when {
                !changed -> "accepted_unverified"
                operation == "set_text" && node != null && after.windowId == frame.windowId &&
                    after.nodes.any { it.path == node.path && it.editable && !it.textTruncated && it.text == value } ->
                    "text_entered_not_submitted"
                else -> "screen_changed_verify_outcome"
            }
            return report(service, after).put("status", outcome).put("settled", true).put("page_changed", changed)
        }
        return success("accepted_unverified").put("settled", false)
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
        if (matches.size > 1) {
            val candidates = JSONArray()
            matches.forEach { (pkg, name) ->
                candidates.put(JSONObject().put("name", name).put("target", "app:$pkg"))
            }
            return fail("app_candidates").put("dispatched", false).put("candidates", candidates)
        }
        val pkg = matches.single().first
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return fail("not_launchable")
        if (!current()) return fail("page_changed")
        if (!launch(service, intent)) return fail("launch_unavailable")
        val reader = PhoneUiTargetReader(service, navigationHints = true)
        fun live() = sessionActive() && GalaxySSIAccessibilityService.targetService() === service
        fun focused() = reader.targetWindow(true, focusedOnly = true)
        val ready = SkydiveHandoff.await(::live, {
            active() && pointer.visible && focused()?.root?.packageName?.toString() == pkg
        })
        if (!live()) return fail("inactive")
        if (!ready) return success("launch_requested_unverified")
        val frame = withContext(Dispatchers.IO) { reader.snapshot(focusedOnly = true) }
        if (!live()) return fail("inactive")
        if (frame == null || frame.packageName != pkg || !active() || !pointer.visible || focused()?.id != frame.windowId)
            return success("launch_requested_unverified")
        observationError(frame)?.let { return it }
        val result = settledObservation(service, reader, frame) { live() && active() && pointer.visible }
        return if (result.optBoolean("ok")) result.put("status", "foreground_verified")
            else if (result.optString("error") in setOf("page_unsettled", "page_changed", "no_focused_app"))
                success("launch_requested_unverified").put("settled", false)
            else result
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
                                ?.copy(Bitmap.Config.ARGB_8888, true) else null
                        } finally { result.hardwareBuffer.close() }
                        if (callback.isActive) callback.resume(bitmap) else bitmap?.recycle()
                    }
                    override fun onFailure(errorCode: Int) { if (callback.isActive) callback.resume(null) }
                })
            }
        }
}

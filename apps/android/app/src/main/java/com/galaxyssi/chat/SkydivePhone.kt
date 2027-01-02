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
import com.galaxyssi.chat.SkydiveScene.bounds
import com.galaxyssi.chat.SkydiveScene.targets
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
    private val floating: SkydiveFloat,
    private val sessionActive: () -> Boolean,
    private val active: () -> Boolean
) {
    private data class Observation(val service: GalaxySSIAccessibilityService, val frame: PhoneUiSnapshot,
                                   val issued: List<PhoneUiNode?> = SkydiveScene.targets(frame))
    private var observation: Observation? = null
    private var fallback: SkydiveBack? = null
    fun backAvailable(): Boolean {
        val read = observation ?: return false
        return read.service === GalaxySSIAccessibilityService.targetService() &&
            fallback?.matches(read.frame, read.service.windowGeneration, android.os.SystemClock.elapsedRealtime()) == true
    }
    fun supportsVisualTap() = observation?.frame?.let(SkydiveVisualTap::eligible) == true
    private var cursor: SkydiveScan.Cursor? = null
    private var visualWindow: SkydiveScan.Window? = null
    private var sharedImage: SkydiveWindowStamp? = null
    private var sharedGeneration = -1L
    private val captures = SkydiveCapturePacer()
    private var clearMark: Runnable? = null
    private val turn = "skydive:" + java.util.UUID.randomUUID()
    private val policy = SkydivePhonePolicy
    private fun fail(code: String) = JSONObject().put("ok", false).put("error", code)
    private fun success(status: String) = JSONObject().put("ok", true).put("status", status)

    fun reset() {
        fallback = null
        observation = null
        cursor = null
        visualWindow = null
        sharedImage = null
        clearMark?.run()
        clearMark = null
    }

    private fun report(service: GalaxySSIAccessibilityService, frame: PhoneUiSnapshot): JSONObject {
        observation = Observation(service, frame)
        cursor = frame.scan
        visualWindow = null
        sharedImage = null
        val visible = frame.nodes.asSequence().map(policy::visible).filter(String::isNotEmpty).distinct().take(90).toList()
        val items = targets(frame).mapIndexed { index, node ->
            val label = if (node.editable) node.editorHint else policy.label(frame, node)
            JSONObject().put("id", "p$index").put("label", label.take(100))
                .put("has_draft", if (node.editable) node.text.isNotEmpty() || node.textTruncated else null)
                .put("type", node.className.substringAfterLast('.')).put("click", node.clickable)
                .put("long_click", node.longClickable).put("input", node.editable).put("scroll", node.scrollable)
                .put("selected", node.checked).put("bounds", node.bounds)
        }
        val local = frame.sliced || frame.stablePaths != null
        return success("observed").put("page", frame.packageName).put("targets", JSONArray(items))
            .put("visible", JSONArray(visible)).put("window_image", Build.VERSION.SDK_INT >= 34 &&
                (!local || SkydiveVisualTap.eligible(frame)))
            .put("partial", local || frame.truncated || frame.nodes.size > 90)
            .put("read_state", when {
                frame.sliced -> "incremental"
                local -> "dynamic"
                else -> "complete"
            })
    }

    private fun observationError(frame: PhoneUiSnapshot): JSONObject? {
        if (policy.protectedPage(frame)) return fail("protected_screen_user_takeover")
        return permissionError(frame.packageName)
    }

    private fun permissionError(pkg: String): JSONObject? {
        val permission = when {
            pkg == android.provider.Telephony.Sms.getDefaultSmsPackage(host) -> android.Manifest.permission.READ_SMS
            pkg.endsWith(".contacts") -> android.Manifest.permission.READ_CONTACTS
            else -> null
        }
        if (permission != null && host.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return fail("android_permission_required").put("permission", permission)
        return null
    }

    suspend fun run(action: String, target: String, value: String, local: Boolean,
                    encode: suspend (Bitmap) -> String?, visualReady: () -> Boolean = { false }): JSONObject {
        val before = observation
        val generation = before?.service?.windowGeneration
        val back = fallback
        // Consume before suspending: cancellation, a lost receipt or another mutation must
        // not leave a second system Back armed. Only a fresh read can carry a miss forward.
        fallback = null
        val result = perform(action, target, value, local, encode, visualReady, back)
        if (!local && active() && before != null && generation != null &&
            before.service === GalaxySSIAccessibilityService.targetService() && generation == before.service.windowGeneration) {
            fallback = SkydiveBack.afterMiss(before.frame, generation, android.os.SystemClock.elapsedRealtime(),
                action, result.optString("error"), result.opt("dispatched") as? Boolean)
        }
        if (!local && action in setOf("observe", "verify") && result.optBoolean("ok")) {
            fallback = back
            if (!backAvailable()) fallback = null
        }
        return result
    }

    private suspend fun perform(action: String, target: String, value: String, local: Boolean,
            encode: suspend (Bitmap) -> String?, visualReady: () -> Boolean, back: SkydiveBack?): JSONObject {
        val service = GalaxySSIAccessibilityService.targetService() ?: return fail("accessibility_unavailable")
        val previous = observation?.takeIf { it.service === service }
        val addressed = target.removePrefix("p").toIntOrNull()?.let { index ->
            previous?.issued?.getOrNull(index)?.takeIf { target == "p$index" }
        }
        val reader = PhoneUiTargetReader(service, navigationHints = true, scan = cursor, priority = addressed?.path)
        val coroutine = currentCoroutineContext()
        fun enabled() = coroutine.isActive && active() && GalaxySSIAccessibilityService.targetService() === service
        if (!enabled()) return fail("inactive")
        val frame = if (local) null else {
            val generation = service.windowGeneration
            val first = reader.focusedSnapshot() ?: return fail("no_focused_app")
            if (target.isNotEmpty() && enabled() && SkydiveScene.retrySlice(previous?.frame, first)) {
                val second = reader.focusedSnapshot(first) ?: return fail("no_focused_app")
                if (generation != service.windowGeneration || !SkydiveScene.sameWindow(first, second))
                    return fail("page_changed_observe_again").put("dispatched", false)
                second
            } else first
        }
        if (!enabled()) return fail("inactive")
        if (frame != null) observationError(frame)?.let { return it }
        if (frame != null && (action == "verify" || action == "observe" && target.isEmpty()))
            return settledObservation(service, reader, frame, ::enabled)
        val expected = observation
        val shared = sharedImage
        observation = null
        sharedImage = null
        // Only bundle read-only observations with a failed step. The model, not this relay,
        // chooses a new action. The original failure and dispatch state remain authoritative.
        suspend fun refresh(error: JSONObject, point: SkydiveGesture.Point? = null): JSONObject {
            if (frame == null || !enabled() || prompt.active) return error
            val read = settledObservation(service, reader, frame, ::enabled)
            val latest = observation?.frame
            if (!read.optBoolean("ok") || !enabled() || latest == null) return error
            if (point != null) focusedArea(reader, latest)?.let {
                read.put("nearby_ids", JSONArray(SkydiveScene.nearby(latest, it, point)))
            }
            return error.put("observation", read)
        }
        suspend fun stale() = refresh(fail("page_changed_observe_again").put("dispatched", false))
        val prior = expected?.takeIf { it.service === service }?.frame
        if (target == "window" && action != "observe" && shared != null &&
            sharedGeneration != service.windowGeneration) return stale()
        if (frame != null && (prior == null || !SkydiveScene.sameWindow(prior, frame)))
            return fail("page_changed_observe_again").put("dispatched", false)
        suspend fun sameWindow(): Boolean {
            if (!enabled()) return false
            if (local) return host.hasWindowFocus() && !host.isFinishing && !host.runtimePlaintextCleared
            val same = reader.read {
                val current = reader.targetWindow(true, focusedOnly = true)
                frame != null && current?.id == frame.windowId && current.root?.packageName?.toString() == frame.packageName
            }
            return same && enabled()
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
        if (prior == null) return fail("observe_again")
        if (action == "back") {
            fun matches(view: PhoneUiSnapshot) = enabled() && pointer.visible && !prompt.active &&
                back?.matches(view, service.windowGeneration, android.os.SystemClock.elapsedRealtime()) == true
            if (!matches(prior) || !matches(frame)) return stale()
            val window = focusedArea(reader, frame) ?: return stale()
            val accepted = withContext(Dispatchers.IO) {
                PhoneAssistantTaskControl.screenOperation(turn, { !enabled() }) {
                    if (PhoneAssistantTaskControl.hasActiveTask()) return@screenOperation null
                    val fresh = reader.snapshot(focusedOnly = true, cursor = frame.scan) ?: return@screenOperation null
                    if (observationError(fresh) != null || focusedAreaBlocking(reader, frame) != window ||
                        !matches(fresh)) return@screenOperation null
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }
            } ?: return stale()
            val receipt = if (accepted) afterAction(service, reader, frame, action, null, "", ::enabled)
                else fail("not_dispatched")
            return receipt.put("method", "system_back").put("dispatched", accepted)
        }
        val selected = if (target == "visual") {
            if (action != "click" || Build.VERSION.SDK_INT < 34 || !visualReady())
                return fail("visual_unavailable").put("dispatched", false)
            val named = SkydiveScene.namedButton(prior, frame, value)?.takeIf { expected?.issued?.contains(it) == true }
            if (named != null && policy.isBackName(value)) named else {
                val result = visualTap(service, reader, prior, frame, value, null) { enabled() && visualReady() }
                // Only an exact unique, previously issued native name may recover a read miss.
                if (result.optString("reason") != "not_found" || result.optBoolean("dispatched", true) ||
                    !enabled() || !visualReady()) return result
                named ?: return result
            }
        } else addressed
        if (action == "observe" && target == "window") {
            val sameMap = SkydiveScene.sameMap(prior, frame)
            val visual = visualReady() && SkydiveVisualTap.eligible(prior) && SkydiveVisualTap.eligible(frame)
            if (!sameMap && !visual) return stale()
            if (Build.VERSION.SDK_INT < 34) return fail("window_image_unavailable")
            if (prompt.active || !pointer.visible) return fail("inactive")
            if (!sameWindow() || !visual && !unchanged(reader, frame)) return fail("page_changed")
            val area = focusedArea(reader, frame) ?: return fail("page_changed")
            val generation = service.windowGeneration
            val bitmap = capture(service, reader, frame, area, ::enabled) ?: return fail("window_image_unavailable")
            val aligned = bitmap.width == area.width && bitmap.height == area.height
            val boxes = linkedMapOf<String, Area>()
            val issued = requireNotNull(expected).issued.map { node -> node?.takeIf { it in frame.nodes } }
            val marks: List<String>
            val stamp: SkydiveWindowStamp?
            val jpeg = try {
                if (aligned) issued.forEachIndexed { index, node ->
                    if (node == null) return@forEachIndexed
                    bounds(node, area)?.let { boxes["p$index"] = it }
                }
                stamp = if (aligned) withContext(Dispatchers.Default) {
                    SkydiveWindowStamp(area, SkydiveWindowStamp.pixels(bitmap))
                } else null
                marks = if (aligned) withContext(Dispatchers.Default) {
                    SkydiveMarks.draw(bitmap, area, boxes)
                } else emptyList()
                encode(bitmap)
            } finally { bitmap.recycle() }
            val after = reader.focusedSnapshot(frame)
            if (jpeg == null || after == null || !sameWindow() || generation != service.windowGeneration ||
                !SkydiveScene.sameWindow(frame, after) ||
                observationError(after) != null || area != focusedArea(reader, frame) ||
                !SkydiveScene.exact(frame, after) && !(visual && visualReady() && SkydiveVisualTap.eligible(after)))
                return fail("image_unverified")
            observation = Observation(service, frame, issued)
            val result = success("shared_once").put("jpeg", jpeg).put("pointer_window", aligned)
            if (aligned) {
                sharedImage = stamp
                sharedGeneration = generation
                if (SkydiveVisualTap.eligible(frame)) result.put("surface_gestures", JSONArray(listOf("pinch", "swipe")))
                val centers = JSONObject()
                boxes.forEach { (id, box) -> centers.put(id, area.coordinates(box.center)) }
                result.put("centers_1000", centers).put("marked_ids", JSONArray(marks))
            }
            return result
        }
        val exact = SkydiveScene.exact(prior, frame)
        val imagePoint = target == "window" && shared != null && action in setOf("move", "click") && visualReady()
        val surface = target == "window" && shared != null && action in setOf("pinch", "swipe")
        if (!exact && !imagePoint && !surface && (selected == null || !SkydiveScene.matches(prior, frame, selected))) return stale()
        if (action in SkydiveGesture.actions || action in setOf("click", "select", "long_click", "scroll")) {
            val window = focusedArea(reader, frame) ?: return fail("page_changed")
            val area = when {
                target == "window" && window == shared?.area -> window
                selected != null && !selected.editable -> {
                    if (action !in SkydiveGesture.actions && policy.operation(action, value, selected) == null)
                        return fail("unsupported_control")
                    bounds(selected, window)
                }
                else -> null
            } ?: return fail("target_or_shared_window_required")
            val intended = (if (action in SkydiveGesture.actions || selected == null)
                SkydiveGesture.parse(action, value, area) else SkydiveGesture.control(action, value, area))
                ?: return fail("invalid_gesture")
            if (surface && !SkydiveScene.sameSurface(prior, frame, window, intended, action)) {
                if (policy.review(frame, SkydiveScene.hits(frame, window, intended), action).decision in
                    setOf(SkydivePhonePolicy.Decision.MANUAL, SkydivePhonePolicy.Decision.CONFIRM))
                    return fail("user_takeover_required").put("dispatched", false)
                return stale()
            }
            if (!exact && !imagePoint && !surface && !SkydiveScene.sameTouch(prior, frame, selected, window, intended)) return stale()
            if (action == "move") {
                val start = intended.paths.first().start
                if (!sameWindow() || !pointer.moveTo(start) || !sameWindow())
                    return stale()
                val latest = reader.focusedSnapshot(frame) ?: return stale()
                if (!SkydiveScene.exact(frame, latest) && !(imagePoint &&
                    SkydiveVisualTap.sameRegion(prior, latest, window, intended))) return stale()
                val result = report(service, frame).put("status", "pointed")
                if (exact || imagePoint) sharedImage = shared
                return result
            }
            val aligned = exact && shared?.area == window
            val hits = SkydiveScene.hits(frame, window, intended)
            val review = if (surface) SkydivePhonePolicy.Review(SkydivePhonePolicy.Decision.PROCEED, "surface")
                else policy.review(frame, hits, action, alignedImage = aligned)
            val toolbar = if (exact && action == "click" && review.decision == SkydivePhonePolicy.Decision.CONFIRM)
                SkydiveScene.toolbarButton(frame, window, selected, hits, aligned) else null
            android.util.Log.i("GalaxySSIVoice", "Skydive pointer decision=${review.decision} reason=${review.reason} toolbar_leaf=${toolbar != null}")
            if (review.decision == SkydivePhonePolicy.Decision.MANUAL) return fail("user_takeover_required")
            val localPoint = imagePoint && !exact && action == "click" && review.reason == "identified" &&
                SkydiveVisualTap.sameRegion(prior, frame, window, intended)
            if (imagePoint && action == "click" && (!exact && !localPoint || review.reason == "overlap")) {
                return visualTap(service, reader, prior, frame, null, intended.paths.first().start,
                    shared.takeIf { imagePoint }) { enabled() && visualReady() }
            }
            val front = if (action == "click" && selected != null && review.reason in setOf("overlap", "missing_label"))
                SkydiveVisualTap.foregroundButton(frame, window, hits)?.takeIf {
                    it == selected && policy.ordinaryLabel(policy.label(frame, it)) &&
                        SkydiveVisualTap.sameRegion(prior, frame, window, intended)
                } else null
            val native = toolbar ?: front ?: SkydiveScene.nativeTarget(frame, selected, hits, action, review, aligned)
            if (target == "visual" && native != selected)
                return refresh(fail("target_unresolved").put("dispatched", false).put("reason", review.reason))
            val alternate = if (exact && selected != null && native == null && review.reason == "overlap")
                SkydiveScene.clearTap(frame, window, selected, action, intended) else null
            val motion = alternate ?: intended
            val start = motion.paths.first().start
            // No action has been issued yet. Resolve this very click from a fresh window
            // instead of returning missing_label and hoping the model chooses another tool.
            if (action == "click" && native == null && alternate == null &&
                review.decision == SkydivePhonePolicy.Decision.REOBSERVE &&
                review.reason in setOf("missing_label", "no_control", "overlap") &&
                visualReady() && Build.VERSION.SDK_INT >= 34 && (selected != null || aligned)) {
                return visualTap(service, reader, prior, frame, null, start, shared.takeIf { imagePoint }) {
                    enabled() && visualReady()
                }
            }
            if ((review.decision == SkydivePhonePolicy.Decision.REOBSERVE && native == null && alternate == null) ||
                ((prior.sliced || frame.sliced) && native == null && review.decision == SkydivePhonePolicy.Decision.PROCEED)) {
                val hitPaths = hits.mapTo(hashSetOf()) { it.path }
                val ids = targets(frame).mapIndexedNotNull { index, node -> "p$index".takeIf { node.path in hitPaths } }
                return refresh(fail("target_unresolved").put("dispatched", false).put("reason", review.reason)
                    .put("attempted_point_1000", window.coordinates(start)).put("previous_hit_ids", JSONArray(ids)), start)
            }
            val clear = floating.makeRoom(motion, window) ?: return fail("stop_control_busy").put("dispatched", false)
            if (!clear() || !sameWindow() || !pointer.moveTo(start) || !sameWindow()) return stale()
            if (review.decision == SkydivePhonePolicy.Decision.CONFIRM && toolbar == null) {
                // No queued tap that might fire after the user has finished in the foreground app.
                if (!unchanged(reader, frame) || !sameWindow()) return stale()
                return fail("user_takeover_required").put("dispatched", false)
                    .put("reason", "native_control").put("user_action", "use_foreground_control")
            }
            val stableTarget = selected?.takeIf { review.decision == SkydivePhonePolicy.Decision.PROCEED &&
                review.reason != "visual_named_action" }
            val method = if (native != null) "node" else "gesture"
            if (localPoint) {
                val image = capture(service, reader, frame, window) { enabled() && clear() } ?: return stale()
                val x = start.x.toInt()
                val y = start.y.toInt()
                val patch = Area(maxOf(window.left, x - 12), maxOf(window.top, y - 12),
                    minOf(window.right, x + 13), minOf(window.bottom, y + 13))
                val matches = try { shared?.matches(patch, SkydiveWindowStamp.pixels(image)) == true }
                    finally { image.recycle() }
                if (!matches) return stale()
            }
            val result = dispatch(service, reader, frame, window, motion, stableTarget, native, action,
                visual = localPoint || front != null, surface = surface) {
                enabled() && clear() && (target != "window" || service.windowGeneration == sharedGeneration)
            } ?: return stale()
            android.util.Log.i("GalaxySSIVoice", "Skydive dispatch method=$method reason=${result.code}")
            val receipt = when (result) {
                SkydiveDispatch.COMPLETED, SkydiveDispatch.NODE_ACCEPTED ->
                    afterAction(service, reader, frame, action, null, value, ::enabled)
                SkydiveDispatch.NODE_UNVERIFIED -> fail("action_not_accepted_observe_again")
                SkydiveDispatch.NOT_SENT -> fail("not_dispatched")
                else -> fail("gesture_interrupted_or_unverified")
            }
            return receipt.put("method", method).put("reason", result.code).put("dispatched", result.sent)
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
        val decision = policy.decide(operation, node.editorHint, node)
        if (decision != SkydivePhonePolicy.Decision.MANUAL && !node.textTruncated && node.text == value)
            return report(service, frame).put("status", "text_already_present_not_submitted").put("dispatched", false)
        when (decision) {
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
                val fresh = reader.snapshot(focusedOnly = true, cursor = frame.scan) ?: return@screenOperation false
                if (observationError(fresh) != null || !SkydiveScene.matches(frame, fresh, node) ||
                    decision == SkydivePhonePolicy.Decision.CONFIRM && !SkydiveScene.exact(frame, fresh))
                    return@screenOperation null
                reader.dispatch(fresh, frame.windowId, fresh.revision, node.path, operation, value,
                    focusedOnly = true, active = ::enabled)
            }
        }
        if (accepted == null) return stale()
        if (!accepted) return fail("action_not_accepted_observe_again")
        return afterAction(service, reader, frame, operation, node, value, ::enabled).put("dispatched", true)
    }

    @android.annotation.TargetApi(34)
    private suspend fun visualTap(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            prior: PhoneUiSnapshot, frame: PhoneUiSnapshot, label: String?, point: SkydiveGesture.Point?,
            stamp: SkydiveWindowStamp? = null,
            enabled: () -> Boolean): JSONObject {
        val source = if (point == null) "label" else "point"
        fun miss(reason: String): JSONObject {
            android.util.Log.i("GalaxySSIVoice", "Skydive visual: source=$source dispatched=false reason=$reason")
            val error = when (reason) {
                "protected", "sensitive" -> "user_takeover_required"
                "capture" -> "visual_unavailable"
                "changed" -> "page_changed_observe_again"
                else -> "target_unresolved"
            }
            return fail(error).put("method", "visual").put("reason", reason).put("dispatched", false)
        }
        if (!SkydiveVisualTap.eligible(prior) || !SkydiveVisualTap.eligible(frame)) return miss("incomplete")
        if (label != null && !SkydivePhonePolicy.ordinaryLabel(label)) return miss("sensitive")
        val generation = service.windowGeneration
        val window = focusedArea(reader, frame) ?: return miss("changed")
        fun valid() = enabled() && generation == service.windowGeneration && pointer.visible && !prompt.active
        if (!valid()) return miss("changed")
        val bitmap = capture(service, reader, frame, window, ::valid) ?: return miss("capture")
        val box: Area
        val patch: IntArray
        try {
            val described = if (stamp != null && point != null)
                SkydiveVisualTap.describedIcon(frame, window, point) else null
            val lines = if (described != null) emptyList() else
                SkydiveVisualReader.read(bitmap, window) ?: return miss("capture")
            val choice = if (point != null) SkydiveVisualTap.resolveAt(frame, window, point, lines)
                else SkydiveVisualTap.resolveLabel(frame, window, label.orEmpty(), lines) { region ->
                    if (valid()) SkydiveVisualReader.readRegion(bitmap, window, region) else null
                }
            val icon = described ?: if (choice.reason == "not_found" && point != null && stamp != null)
                SkydiveVisualTap.iconPatch(frame, window, point, lines) else null
            box = choice.line?.box ?: icon ?: return miss(choice.reason)
            if (stamp != null && (stamp.area != window ||
                    !stamp.matches(box, SkydiveWindowStamp.pixels(bitmap)))) return miss("changed")
            patch = SkydiveVisualReader.patch(bitmap, window, box) ?: return miss("capture")
            if (icon != null && !SkydiveVisualTap.hasContrast(patch)) return miss("not_found")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return miss("capture")
        } finally { bitmap.recycle() }
        val motion = SkydiveGesture.control("click", "", box) ?: return miss("invalid_bounds")
        if (!valid() || !SkydiveVisualTap.sameRegion(prior, frame, window, motion) ||
            focusedArea(reader, frame) != window) return miss("changed")
        val clear = floating.makeRoom(motion, window) ?: return miss("stop_overlay")
        if (!clear() || !valid() || !pointer.moveTo(box.center)) return miss("changed")
        // Compare raw application pixels (without our pointer), not the changing page around them.
        val current = capture(service, reader, frame, window) { valid() && clear() } ?: return miss("capture")
        val unchanged = try {
            patch.contentEquals(SkydiveVisualReader.patch(current, window, box))
        } finally { current.recycle() }
        if (!unchanged || !valid()) return miss("changed")
        val verifiedAt = android.os.SystemClock.elapsedRealtime()
        val result = dispatch(service, reader, frame, window, motion, null, null, "click", visual = true) {
            valid() && clear() && android.os.SystemClock.elapsedRealtime() - verifiedAt <= 500
        } ?: return miss("changed")
        android.util.Log.i("GalaxySSIVoice", "Skydive dispatch method=visual source=$source reason=${result.code}")
        val receipt = when (result) {
            SkydiveDispatch.COMPLETED -> try {
                val state = afterAction(service, reader, frame, "click", null, "", enabled)
                // A changed pixel patch is evidence of a transition, NOT proof that the goal succeeded.
                // Don't capture a different app or return any image from this local check.
                val evidence = if (state.optBoolean("settled") && valid()) {
                    verifyPatch(service, reader, frame, window, box, patch, ::valid)
                } else "unverified"
                android.util.Log.i("GalaxySSIVoice", "Skydive post-click: target=$evidence")
                state.put("target_pixels", evidence)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                success("accepted_unverified").put("target_pixels", "unverified")
            }
            SkydiveDispatch.NOT_SENT -> fail("not_dispatched")
            else -> fail("gesture_interrupted_or_unverified")
        }
        return receipt.put("method", "visual").put("reason", result.code).put("dispatched", result.sent)
    }

    private suspend fun verifyPatch(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            before: PhoneUiSnapshot, window: Area, box: Area, patch: IntArray, valid: () -> Boolean): String {
        val now = observation?.frame ?: return "unverified"
        if (!valid() || !SkydiveScene.sameWindow(before, now) || !SkydiveVisualTap.eligible(now) ||
            focusedArea(reader, now) != window || !valid()) return "unverified"
        // A delayed transition justifies a second read, never a second gesture.
        repeat(2) {
            val image = capture(service, reader, now, window, valid) ?: return "unverified"
            val pixels = try { SkydiveVisualReader.patch(image, window, box) } finally { image.recycle() }
            if (pixels == null || !valid() || focusedArea(reader, now) != window) return "unverified"
            if (!patch.contentEquals(pixels)) return "changed"
        }
        return "unchanged"
    }

    private suspend fun dispatch(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            frame: PhoneUiSnapshot, window: Area, motion: SkydiveGesture, target: PhoneUiNode?,
            native: PhoneUiNode?, action: String, visual: Boolean = false, surface: Boolean = false,
            enabled: () -> Boolean) =
        withContext(Dispatchers.IO) {
            PhoneAssistantTaskControl.screenOperation(turn, { !enabled() }) {
                if (PhoneAssistantTaskControl.hasActiveTask() || !enabled()) return@screenOperation null
                // Only an addressed Android node can be verified locally. A gesture
                // could land on a newly covering sibling and still requires the full hit map.
                val region = if (native != null && target == native && !frame.truncated &&
                    SkydivePhonePolicy.visible(native).isNotBlank())
                    SkydiveScene.region(frame, native, window, motion) else null
                val first = reader.snapshot(focusedOnly = true, cursor = frame.scan, region = region)
                    ?: return@screenOperation null
                val fresh = if (region == null && enabled() && SkydiveScene.retrySlice(frame, first)) {
                    reader.snapshot(focusedOnly = true, cursor = first.scan) ?: return@screenOperation null
                } else first
                if (observationError(fresh) != null || fresh.sliced && native == null) return@screenOperation null
                val same = when {
                    surface -> SkydiveScene.sameSurface(frame, fresh, window, motion, action)
                    visual -> SkydiveVisualTap.sameRegion(frame, fresh, window, motion)
                    else -> SkydiveScene.sameTouch(frame, fresh, target, window, motion)
                }
                if (!same) return@screenOperation null
                fun ready() = enabled() && focusedAreaBlocking(reader, frame) == window &&
                    unobscured(service, frame, motion) && enabled()
                if (!ready()) return@screenOperation null
                host.handler.post { if (enabled()) pointer.show(motion) }
                if (native != null) {
                    // Choose exactly one dispatch. A lost acknowledgement must not become a second tap.
                    val operation = if (action == "long_click") action else "click"
                    val accepted = reader.dispatch(fresh, frame.windowId, fresh.revision, native.path,
                        operation, "", focusedOnly = true, active = ::ready)
                    if (accepted) SkydiveDispatch.NODE_ACCEPTED else SkydiveDispatch.NODE_UNVERIFIED
                } else service.dispatchSkydive(motion, ::ready)
            }
        }

    private suspend fun focusedArea(reader: PhoneUiTargetReader, frame: PhoneUiSnapshot) =
        reader.read { focusedAreaBlocking(reader, frame) }

    private fun focusedAreaBlocking(reader: PhoneUiTargetReader, frame: PhoneUiSnapshot): Area? {
        val window = reader.targetWindow(true, focusedOnly = true)?.takeIf { it.id == frame.windowId } ?: return null
        if (Build.VERSION.SDK_INT >= 30 && window.displayId != android.view.Display.DEFAULT_DISPLAY) return null
        val rect = Rect().also(window::getBoundsInScreen)
        if (rect.isEmpty || rect.left < 0 || rect.top < 0) return null
        return Area(rect.left, rect.top, rect.right, rect.bottom)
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
        var previous = first
        repeat(2) { attempt ->
            delay(70)
            if (!enabled()) return fail("inactive")
            val next = reader.focusedSnapshot(previous)
                ?: return fail("no_focused_app")
            if (!enabled()) return fail("inactive")
            if (next.windowId != first.windowId || next.packageName != first.packageName) return fail("page_changed")
            observationError(next)?.let { return it }
            val confirmed = SkydiveScene.stableControls(previous, next) ?: return fail("page_changed")
            if (confirmed.stablePaths == null || confirmed.stablePaths.isNotEmpty() || attempt == 1)
                return report(service, confirmed).put("settled", true)
            previous = next
        }
        return fail("page_unsettled")
    }

    private suspend fun afterAction(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            frame: PhoneUiSnapshot, operation: String, node: PhoneUiNode?, value: String, enabled: () -> Boolean): JSONObject {
        // A first change is often an animation. Return the settled page, not the first transitional tree.
        var previous: PhoneUiSnapshot? = null
        repeat(7) { attempt ->
            delay(if (attempt == 0) 48 else 80)
            if (!enabled()) return fail("interrupted")
            val after = try { reader.focusedSnapshot(previous) } catch (_: AccessibilityReadTimeout) {
                return success("accepted_unverified").put("settled", false)
            }
            if (!enabled()) return fail("interrupted")
            if (after == null) {
                previous = null
                return@repeat
            }
            if (after.packageName != frame.packageName || observationError(after) != null)
                return success("screen_changed_verify_outcome")
            val changed = !SkydiveScene.settled(frame, after)
            val confirmed = previous?.let { SkydiveScene.stableControls(it, after) }
            previous = after
            if (confirmed == null || !changed && attempt < 6) return@repeat
            val outcome = when {
                operation == "set_text" && node != null && after.windowId == frame.windowId &&
                    after.nodes.any { it.path == node.path && it.editable && !it.textTruncated && it.text == value } ->
                    "text_entered_not_submitted"
                !changed || confirmed.stablePaths != null || frame.sliced || after.sliced -> "accepted_unverified"
                else -> "screen_changed_verify_outcome"
            }
            return report(service, confirmed).put("status", outcome).put("settled", true).apply {
                if (!frame.sliced && !after.sliced && confirmed.stablePaths == null) put("page_changed", changed)
            }
        }
        return success("accepted_unverified").put("settled", false)
    }

    private fun attempted(accepted: Boolean) = if (accepted) success("accepted_verify_foreground")
        else fail("not_dispatched")

    // Projection references are read-only. Bind to focus before and after sampling,
    // independently of the (possibly still blocked) accessibility traversal.
    data class Focus(val owner: GalaxySSIAccessibilityService, val key: SkydiveScan.Window, val generation: Long)

    suspend fun focus(): Focus? {
        val service = GalaxySSIAccessibilityService.targetService() ?: return null
        if (!active() || prompt.active) return null
        val generation = service.windowGeneration
        val key = try {
            service.skydiveFocusReads.read { PhoneUiTargetReader(service).focusedIdentity() }
        } catch (_: AccessibilityReadTimeout) { null } ?: return null
        if (!active() || prompt.active || service !== GalaxySSIAccessibilityService.targetService() ||
            service.windowGeneration != generation || permissionError(key.pkg) != null) return null
        val expected = observation
        if (expected != null && (expected.service !== service || expected.frame.scan?.window != key)) return null
        if (visualWindow != null && visualWindow != key) return null
        return Focus(service, key, generation)
    }

    suspend fun visualOnly(): JSONObject {
        reset()
        val current = focus() ?: return fail("controls_timeout")
        visualWindow = current.key
        // No observation lease: this receipt cannot authorize coordinates, input or a tap.
        return success("observed").put("read_state", "controls_timeout").put("visual_only", true)
            .put("targets", JSONArray()).put("partial", true).put("settled", true).put("window_image", false)
    }

    private suspend fun unchanged(reader: PhoneUiTargetReader, frame: PhoneUiSnapshot) =
        reader.focusedSnapshot()?.let { SkydiveScene.exact(frame, it) } == true

    private suspend fun openApp(service: GalaxySSIAccessibilityService, raw: String, current: suspend () -> Boolean): JSONObject {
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
        return try {
            verifyLaunch(service, pkg)
        } catch (_: AccessibilityReadTimeout) {
            success("launch_requested_unverified").put("settled", false).put("dispatched", true)
        }
    }

    private suspend fun verifyLaunch(service: GalaxySSIAccessibilityService, pkg: String): JSONObject {
        val reader = PhoneUiTargetReader(service, navigationHints = true)
        fun live() = sessionActive() && GalaxySSIAccessibilityService.targetService() === service
        val ready = SkydiveHandoff.await(::live, {
            active() && pointer.visible && reader.read {
                reader.targetWindow(true, focusedOnly = true)?.root?.packageName?.toString() == pkg
            }
        })
        if (!live()) return fail("inactive")
        if (!ready) return success("launch_requested_unverified")
        val frame = reader.focusedSnapshot()
        if (!live()) return fail("inactive")
        if (frame == null || frame.packageName != pkg ||
            reader.read { reader.targetWindow(true, focusedOnly = true)?.id } != frame.windowId ||
            !live() || !active() || !pointer.visible)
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
    private suspend fun capture(service: GalaxySSIAccessibilityService, reader: PhoneUiTargetReader,
            frame: PhoneUiSnapshot, area: Area, enabled: () -> Boolean): Bitmap? {
        val generation = service.windowGeneration
        fun valid() = enabled() && generation == service.windowGeneration && pointer.visible && !prompt.active &&
            GalaxySSIAccessibilityService.targetService() === service
        return kotlinx.coroutines.withTimeoutOrNull(4000L) {
            captures.take(ready = {
                valid() && focusedArea(reader, frame) == area && valid()
            }) {
                captureOnce(service, frame.windowId)
            }?.takeIf { bitmap ->
                valid().also { if (!it) bitmap.recycle() }
            }
        }
    }

    @android.annotation.TargetApi(34)
    private suspend fun captureOnce(service: GalaxySSIAccessibilityService, window: Int): Pair<Bitmap?, Int> =
            suspendCancellableCoroutine { callback ->
                service.takeScreenshotOfWindow(window, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val bitmap = try {
                            if (callback.isActive) Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, true) else null
                        } finally { result.hardwareBuffer.close() }
                        if (callback.isActive) callback.resume(bitmap to 0) else bitmap?.recycle()
                    }
                    override fun onFailure(errorCode: Int) {
                        android.util.Log.i("GalaxySSIVoice", "Skydive window capture failed: code=$errorCode")
                        if (callback.isActive) callback.resume(null to errorCode)
                    }
                })
            }
}

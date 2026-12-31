package com.galaxyssi.chat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalaxySSIAccessibilityService : AccessibilityService() {
    private var lastVisualCaptureRequestAt = 0L
    private var screenAssistant: ScreenAssistantOverlay? = null
    private val articleLink by lazy { WechatArticleLinkController(this) }
    internal fun copyWechatArticleLink() = articleLink.start()
    internal fun saveWechatArticle() = articleLink.start(saveArticle = true)
    private val targetReader by lazy { PhoneUiTargetReader(this) }
    internal val skydiveReads = AccessibilityReadLane(1_700L)
    internal val videoReads = AccessibilityReadLane(240L)
    internal val skydiveFocusReads = AccessibilityReadLane(280L)
    private var sampler: Job? = null
    @Volatile private var samples = AccessibilitySamples()
    internal val windowGeneration get() = samples.generation

    internal fun targetRoot(budget: AccessibilityReadBudget? = null): AccessibilityNodeInfo? {
        val externalOnly = ScreenAssistantChatActivity.isOpen() ||
            !AppForegroundTracker.isForeground() || PhoneAssistantTaskControl.hasActiveTask()
        return if (externalOnly) targetReader.targetWindow(true, budget = budget)?.root else rootInActiveWindow
    }

    internal fun captureWithoutAssistant(capture: () -> Unit) {
        screenAssistant?.hideForCapture(capture) ?: capture()
    }
    internal fun restoreAssistantAfterCapture() { screenAssistant?.restoreAfterCapture() }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        articleLink.onEvent(event)
        if (event?.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return
        val packageName = event?.packageName?.toString().orEmpty()
        screenAssistant?.onTargetInteraction(packageName, event?.eventType ?: 0)
        val scroll = event?.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        // Only copy scalars: Android recycles the event after this callback.
        samples.offer(event?.windowId ?: -1, packageName, event?.className?.toString().orEmpty(),
            !scroll && needsPassiveRead(packageName))
        if (scroll) return
        screenAssistant?.onForegroundPackage(packageName)
    }

    private fun needsPassiveRead(pkg: String) = !CodexVoiceLink.skydiveActive ||
        pkg == AgentTimerObservation.PACKAGE || AgentScreenCaptureService.isActive()

    private fun readScreen(title: String): AccessibilityScreenSnapshot? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val budget = AccessibilityReadBudget(childSlots = AccessibilityTreeReader.MAX_NODES - 1)
        val root = targetRoot(budget) ?: return null
        budget.check()
        return AccessibilityTreeReader.snapshot(root, root.packageName?.toString().orEmpty(), title, budget)
    }

    private fun publishScreen(request: AccessibilitySamples.Request, snapshot: AccessibilityScreenSnapshot) {
        if (activeService !== this || !needsPassiveRead(request.pkg)) return
        val packageName = request.pkg.ifBlank { snapshot.packageName }
        if (request.pkg.isBlank()) screenAssistant?.onForegroundPackage(packageName)
        ScreenPerceptionState.update(snapshot)
        if (packageName == AgentTimerObservation.PACKAGE && snapshot.packageName == packageName)
            VoiceTimerAlerts.screen(applicationContext, snapshot)
        val now = System.currentTimeMillis()
        if (packageName != applicationContext.packageName &&
            AgentScreenCaptureService.isActive() &&
            now - lastVisualCaptureRequestAt >= VISUAL_CAPTURE_THROTTLE_MILLIS
        ) {
            lastVisualCaptureRequestAt = now
            AgentScreenCaptureService.requestCapture(applicationContext)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
        screenAssistant?.close()
        screenAssistant = ScreenAssistantOverlay(this).also { it.retryPending() }
        sampler?.cancel()
        val queue = AccessibilitySamples()
        samples = queue
        sampler = CoroutineScope(Dispatchers.Main.immediate).launch {
            queue.consume({ request ->
                try {
                    withContext(Dispatchers.IO) {
                        if (needsPassiveRead(request.pkg)) readScreen(request.title) else null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    // A remote window can disappear or stall. Stay ready for the next event.
                    null
                }
            }, ::publishScreen)
        }
        queue.offer(-1, "", "", true)
        ScreenAssistantConnection.changed()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnectAssistant()
        return super.onUnbind(intent)
    }

    private fun disconnectAssistant() {
        sampler?.cancel()
        sampler = null
        if (activeService === this) {
            activeService = null
            ScreenAssistantConnection.changed()
        }
        screenAssistant?.close()
        screenAssistant = null
    }

    override fun onDestroy() {
        articleLink.close()
        disconnectAssistant()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    private fun captureScreen(defaultApp: String, defaultTitle: String): ScreenContext? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            samples.offer(-1, "", "", needsPassiveRead(""))
            return null
        }
        val generation = windowGeneration
        val snapshot = try { readScreen("") } catch (_: AccessibilityReadTimeout) { null } ?: return null
        if (activeService !== this || generation != windowGeneration) return null
        ScreenPerceptionState.update(snapshot)
        return ScreenPerceptionState.current(defaultApp, defaultTitle)
    }

    private fun tap(bounds: String): Boolean {
        val rect = parseBounds(bounds) ?: return false
        val path = Path().apply {
            moveTo(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return completedGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build(),
        )
    }

    private fun longPress(bounds: String): Boolean {
        val rect = parseBounds(bounds) ?: return false
        val path = Path().apply {
            moveTo(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return completedGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 650))
                .build(),
        )
    }

    private fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, duration: Long = 320): Boolean {
        val path = Path().apply {
            moveTo(fromX.toFloat(), fromY.toFloat())
            lineTo(toX.toFloat(), toY.toFloat())
        }
        return completedGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                .build(),
        )
    }

    private fun typeIntoFocusedField(text: String): Boolean {
        val node = targetRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return setNodeText(node, text)
    }

    private fun typeIntoField(bounds: String, text: String): Boolean {
        val targetBounds = parseBounds(bounds) ?: return false
        val node = findNodeByBounds(targetRoot(), targetBounds) ?: return false
        return setNodeText(node, text)
    }

    private fun tapThenType(bounds: String, text: String): Boolean {
        val rect = parseBounds(bounds) ?: return false
        val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
        return completedGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build(),
            onCompleted = {
                targetRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { setNodeText(it, text) } == true
            }
        )
    }

    private fun clearFocusedField(): Boolean {
        val node = targetRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return setNodeText(node, "")
    }

    private fun clearField(bounds: String): Boolean {
        val targetBounds = parseBounds(bounds) ?: return false
        val node = findNodeByBounds(targetRoot(), targetBounds) ?: return false
        return setNodeText(node, "")
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!node.isEnabled || node.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    internal fun dispatchSkydive(gesture: SkydiveGesture, active: () -> Boolean): SkydiveDispatch {
        check(Looper.myLooper() != Looper.getMainLooper())
        val builder = GestureDescription.Builder()
        // A stationary first stroke is continued without a finger-up, unlike two separate gestures.
        var held: GestureDescription.StrokeDescription? = null
        if (gesture.hold > 0) {
            val start = gesture.paths.single().start
            held = GestureDescription.StrokeDescription(Path().apply { moveTo(start.x, start.y) },
                0, gesture.hold, true)
            if (!active()) return SkydiveDispatch.NOT_SENT
            val result = gestureResult(GestureDescription.Builder().addStroke(held).build())
            if (result != SkydiveDispatch.COMPLETED) return result
        }
        val proceed = active()
        if (!proceed && held == null) return SkydiveDispatch.NOT_SENT
        for (track in gesture.paths) {
            val path = Path().apply {
                moveTo(track.start.x, track.start.y)
                if (proceed && track.start != track.end) lineTo(track.end.x, track.end.y)
            }
            builder.addStroke(held?.continueStroke(path, 0, if (proceed) gesture.duration else 1L, false)
                ?: GestureDescription.StrokeDescription(path, 0, gesture.duration))
        }
        val result = gestureResult(builder.build())
        if (!proceed || held != null && result == SkydiveDispatch.NOT_SENT) return SkydiveDispatch.CANCELLED
        return result
    }

    private fun completedGesture(gesture: GestureDescription, onCompleted: () -> Boolean = { true }): Boolean =
        gestureResult(gesture, onCompleted) == SkydiveDispatch.COMPLETED

    private fun gestureResult(gesture: GestureDescription, onCompleted: () -> Boolean = { true }): SkydiveDispatch {
        val completion = CountDownLatch(1)
        var completed = false
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                completed = onCompleted()
                completion.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription) { completion.countDown() }
        }, Handler(Looper.getMainLooper()))
        if (!accepted) return SkydiveDispatch.NOT_SENT
        // Legacy foreground commands must not wait on the callback's own looper.
        if (Looper.myLooper() == Looper.getMainLooper()) return SkydiveDispatch.COMPLETED
        if (!completion.await(3, TimeUnit.SECONDS)) return SkydiveDispatch.TIMED_OUT
        return if (completed) SkydiveDispatch.COMPLETED else SkydiveDispatch.CANCELLED
    }

    private fun findNodeByBounds(node: AccessibilityNodeInfo?, targetBounds: Rect): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeBounds = Rect()
        node.getBoundsInScreen(nodeBounds)
        if (nodeBounds == targetBounds && node.isEditable) return node
        for (index in 0 until node.childCount) {
            val match = findNodeByBounds(node.getChild(index), targetBounds)
            if (match != null) return match
        }
        return if (nodeBounds == targetBounds) node else null
    }

    private fun parseBounds(bounds: String): Rect? {
        val parts = bounds.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return null
        if (parts[0] < 0 || parts[1] < 0 || parts[2] <= parts[0] || parts[3] <= parts[1]) return null
        return Rect(parts[0], parts[1], parts[2], parts[3])
    }

    companion object {
        @Volatile
        private var activeService: GalaxySSIAccessibilityService? = null
        private const val VISUAL_CAPTURE_THROTTLE_MILLIS = 2_500L

        fun isActive(): Boolean = activeService != null

        internal fun targetService(): GalaxySSIAccessibilityService? = activeService
        internal fun readTargetUi(): PhoneUiSnapshot? = activeService?.targetReader?.snapshot()
        internal fun targetWindowId(): Int? = activeService?.targetReader?.targetWindow(true)?.id
        internal fun targetWindowBounds(windowId: Int): Rect? = activeService?.targetReader?.targetWindow(true)
            ?.takeIf { it.id == windowId }?.let { window -> Rect().also(window::getBoundsInScreen) }
        internal fun trackScreenAssistantTurn(runner: MainActivity, conversationId: String,
            turnId: String, request: ScreenAssistantAnalysisRequest) {
            activeService?.screenAssistant?.trackChatTurn(runner, conversationId, turnId, request)
        }
        internal fun actOnTargetUi(windowId: Int, revision: String, path: String,
            operation: String, text: String): Map<String, Any?> =
            requireNotNull(activeService) { "Screen access is not enabled" }.targetReader
                .act(windowId, revision, path, operation, text)

        fun refreshScreenAssistant() {
            activeService?.screenAssistant?.refresh()
        }

        fun retryPendingScreenAssistant() {
            activeService?.screenAssistant?.retryPending()
        }

        fun captureCurrentScreen(defaultApp: String, defaultTitle: String): ScreenContext? =
            activeService?.captureScreen(defaultApp, defaultTitle)

        fun performGlobalBack(): Boolean = activeService?.performGlobalAction(GLOBAL_ACTION_BACK) == true

        fun performGlobalHome(): Boolean = activeService?.performGlobalAction(GLOBAL_ACTION_HOME) == true

        fun performGlobalRecents(): Boolean = activeService?.performGlobalAction(GLOBAL_ACTION_RECENTS) == true

        internal fun openQuickSettings(): Boolean {
            val service = activeService ?: return false
            if (service.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false ||
                service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true) return false
            return service.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        }

        fun performGlobalLockScreen(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                activeService?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) == true

        fun performTap(bounds: String): Boolean = activeService?.tap(bounds) == true

        fun performLongPress(bounds: String): Boolean = activeService?.longPress(bounds) == true

        fun performSwipe(fromX: Int, fromY: Int, toX: Int, toY: Int): Boolean =
            activeService?.swipe(fromX, fromY, toX, toY) == true

        internal fun performReadingSwipe(fromX: Int, fromY: Int, toX: Int, toY: Int): Boolean =
            activeService?.swipe(fromX, fromY, toX, toY, 1_600) == true

        fun performTextInput(text: String): Boolean = activeService?.typeIntoFocusedField(text) == true

        fun performTextInput(bounds: String, text: String): Boolean =
            activeService?.typeIntoField(bounds, text) == true

        fun performGroundedTextInput(bounds: String, text: String): Boolean =
            activeService?.tapThenType(bounds, text) == true

        fun performClearText(): Boolean = activeService?.clearFocusedField() == true

        fun performClearText(bounds: String): Boolean = activeService?.clearField(bounds) == true
    }

}

private object AccessibilityTreeReader {
    const val MAX_NODES = 220
    private const val MAX_TEXT_ITEMS = 80
    private const val MAX_ELEMENT_ITEMS = 50
    private const val MAX_FLAG_ITEMS = 12

    private val sensitiveKeywords = listOf(
        "password",
        "passcode",
        "verification",
        "otp",
        "bank",
        "card",
        "secret",
        "token",
        "pin",
        "ssn"
    )

    fun snapshot(
        root: AccessibilityNodeInfo,
        packageName: String,
        className: String,
        budget: AccessibilityReadBudget
    ): AccessibilityScreenSnapshot {
        val collector = TreeCollector(
            budget = budget,
            packageName = packageName.ifBlank { root.packageName?.toString().orEmpty() },
            className = className.ifBlank { root.className?.toString().orEmpty() }
        )
        collector.collect(root)
        budget.check()
        return collector.toSnapshot()
    }

    private class TreeCollector(
        private val budget: AccessibilityReadBudget,
        private val packageName: String,
        private val className: String
    ) {
        private var visitedNodes = 0
        private var firstTitle = ""
        private val visibleTexts = mutableListOf<String>()
        private val clickableElements = mutableListOf<ScreenElement>()
        private val inputFields = mutableListOf<ScreenElement>()
        private val scrollableRegions = mutableListOf<ScreenElement>()
        private val sensitiveFlags = mutableListOf<String>()
        private val packageCounts = mutableMapOf<String, Int>()
        private var selectedText = ""
        private var focusedInputField: ScreenElement? = null

        fun collect(node: AccessibilityNodeInfo?, depth: Int = 0) {
            budget.check()
            if (node == null || visitedNodes >= MAX_NODES) return
            visitedNodes += 1
            val nodePackage = node.packageName?.toString().orEmpty()
            if (nodePackage.isNotBlank()) {
                packageCounts[nodePackage] = (packageCounts[nodePackage] ?: 0) + 1
            }

            val label = if (node.isPassword) "[password]" else node.text?.toString()?.trim().orEmpty()
            val description = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
            val displayLabel = label.ifBlank { description }
            if (displayLabel.isNotBlank()) {
                if (firstTitle.isBlank()) firstTitle = displayLabel
                addLimited(visibleTexts, displayLabel, MAX_TEXT_ITEMS)
                maybeFlagSensitive(displayLabel)
            }
            captureSelectedText(node, label)

            val element = ScreenElement(
                label = displayLabel.ifBlank { node.className?.toString().orEmpty() },
                viewId = node.viewIdResourceName.orEmpty(),
                className = node.className?.toString().orEmpty(),
                bounds = boundsOf(node),
                enabled = node.isEnabled,
                checked = node.isChecked.takeIf { node.isCheckable },
                password = node.isPassword
            )
            if (node.isClickable) addLimited(clickableElements, element, MAX_ELEMENT_ITEMS)
            if (node.isEditable) {
                addLimited(inputFields, element, MAX_ELEMENT_ITEMS)
                if (node.isFocused && focusedInputField == null) {
                    focusedInputField = element
                    if (displayLabel.isNotBlank()) maybeFlagSensitive(displayLabel)
                }
            }
            if (node.isScrollable) addLimited(scrollableRegions, element, MAX_ELEMENT_ITEMS)

            if (depth >= 64) return
            for (index in 0 until node.childCount) {
                if (visitedNodes >= MAX_NODES || budget.claimChildren(1) == 0) break
                collect(node.getChild(index), depth + 1)
            }
        }

        fun toSnapshot(): AccessibilityScreenSnapshot = AccessibilityScreenSnapshot(
            packageName = resolvedPackageName(),
            className = className,
            pageTitle = firstTitle,
            visibleTexts = visibleTexts.toList(),
            selectedText = selectedText,
            focusedInputField = focusedInputField,
            clickableElements = clickableElements.toList(),
            inputFields = inputFields.toList(),
            scrollableRegions = scrollableRegions.toList(),
            sensitiveFlags = sensitiveFlags.distinct().take(MAX_FLAG_ITEMS)
        )

        private fun resolvedPackageName(): String = packageCounts
            .maxByOrNull { it.value }
            ?.key
            ?.ifBlank { packageName }
            ?: packageName

        private fun maybeFlagSensitive(value: String) {
            val lower = value.lowercase()
            sensitiveKeywords.firstOrNull { keyword -> lower.contains(keyword) }?.let { keyword ->
                addLimited(sensitiveFlags, keyword, MAX_FLAG_ITEMS)
            }
        }

        private fun captureSelectedText(node: AccessibilityNodeInfo, label: String) {
            if (selectedText.isNotBlank() || label.isBlank()) return
            val start = node.textSelectionStart
            val end = node.textSelectionEnd
            if (start < 0 || end <= start || start >= label.length) return
            selectedText = label.substring(start, end.coerceAtMost(label.length)).trim().take(240)
            if (selectedText.isNotBlank()) maybeFlagSensitive(selectedText)
        }

        private fun <T> addLimited(target: MutableList<T>, item: T, limit: Int) {
            if (target.size < limit) target.add(item)
        }

        private fun boundsOf(node: AccessibilityNodeInfo): String {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            return "${rect.left},${rect.top},${rect.right},${rect.bottom}"
        }
    }
}

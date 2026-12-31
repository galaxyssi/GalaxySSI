package com.galaxyssi.chat

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.security.MessageDigest

internal data class PhoneUiNode(
    val path: String, val text: String, val description: String, val viewId: String,
    val className: String, val bounds: String, val clickable: Boolean, val longClickable: Boolean,
    val editable: Boolean, val scrollable: Boolean, val enabled: Boolean,
    val checked: Boolean?, val password: Boolean, val textTruncated: Boolean = false,
    val clickHint: SkydivePhonePolicy.ClickHint = SkydivePhonePolicy.ClickHint.NONE,
    val editorHint: String = "",
    val offersClick: Boolean = false, val offersLongClick: Boolean = false,
    val drawingOrder: Int? = null
) {
    fun json(): Map<String, Any?> = linkedMapOf(
        "node_path" to path, "text" to text, "description" to description, "view_id" to viewId,
        "class_name" to className, "bounds" to bounds, "clickable" to clickable,
        "long_clickable" to longClickable, "editable" to editable, "scrollable" to scrollable,
        "enabled" to enabled, "checked" to checked, "password" to password,
        "text_truncated" to textTruncated
    )
}

internal data class PhoneUiSnapshot(
    val windowId: Int, val packageName: String, val revision: String,
    val nodes: List<PhoneUiNode>, val truncated: Boolean,
    val observedAt: Long = System.currentTimeMillis(),
    val viewport: String = "",
    val scan: SkydiveScan.Cursor? = null,
    val sliced: Boolean = false,
    val stablePaths: Set<String>? = null,
    val regional: Boolean = false
) {
    fun frame(): Map<String, Any?> = linkedMapOf(
        "window_id" to windowId, "package_name" to packageName, "revision" to revision
    )

    fun page(offset: Int = 0, limit: Int = 80): Map<String, Any?> {
        val start = offset.coerceAtLeast(0).coerceAtMost(nodes.size)
        val end = (start + limit.coerceIn(1, 100)).coerceAtMost(nodes.size)
        return linkedMapOf(
            // The codec sorts keys; keep action preconditions ahead of a truncated node page.
            "_frame" to frame(),
            "window_id" to windowId, "package_name" to packageName, "revision" to revision,
            "observed_at_epoch_ms" to observedAt, "total_nodes" to nodes.size,
            "truncated" to truncated, "nodes" to nodes.subList(start, end).map(PhoneUiNode::json),
            "next_offset" to end.takeIf { it < nodes.size },
            "source" to "accessibility_target_window"
        )
    }
}

/** Never selects an accessibility overlay or the IME as the application being observed. */
internal class PhoneUiTargetReader(private val service: GalaxySSIAccessibilityService,
        private val navigationHints: Boolean = false, private val scan: SkydiveScan.Cursor? = null,
        private val priority: String? = null) {
    suspend fun <T> read(block: () -> T): T = service.skydiveReads.read(block)

    suspend fun focusedSnapshot(previous: PhoneUiSnapshot? = null) =
        read { snapshot(focusedOnly = true, cursor = previous?.scan ?: scan) }

    fun focusedIdentity(): SkydiveScan.Window? {
        val window = targetWindow(true, focusedOnly = true) ?: return null
        val pkg = window.root?.packageName?.toString() ?: return null
        return SkydiveScan.Window(window.id, pkg, Rect().also(window::getBoundsInScreen).flattenToString())
    }

    fun targetWindow(externalOnly: Boolean, focusedOnly: Boolean = false,
                     budget: AccessibilityReadBudget? = if (focusedOnly) AccessibilityReadBudget() else null): AccessibilityWindowInfo? {
        val windows = service.windows
        budget?.check()
        if (focusedOnly) {
            // Never fall through to a background window behind GalaxySSI, the keyguard or a system dialog.
            val focus = windows.singleOrNull { it.isFocused } ?: return null
            if (focus.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
            val pkg = focus.root?.packageName?.toString() ?: return null
            budget?.check()
            return focus.takeIf { pkg.isNotBlank() && pkg != service.packageName && PhoneUiObservationPolicy.canMutatePackage(pkg) }
        }
        val candidates = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.map { window ->
            budget?.check()
            PhoneUiWindowCandidate(window.id, window.root?.packageName?.toString().orEmpty(),
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                window.isFocused, window.isActive, window.layer)
        }
        budget?.check()
        val id = PhoneUiObservationPolicy.select(candidates, service.packageName, externalOnly) ?: return null
        return windows.firstOrNull { it.id == id }
    }

    fun snapshot(externalOnly: Boolean = true, focusedOnly: Boolean = false,
                 cursor: SkydiveScan.Cursor? = scan, region: SkydiveScan.Region? = null): PhoneUiSnapshot? {
        val budget = AccessibilityReadBudget()
        val window = targetWindow(externalOnly, focusedOnly, budget) ?: return null
        val root = window.root ?: return null
        if (navigationHints && focusedOnly) {
            val viewport = Rect().also(window::getBoundsInScreen)
            val key = SkydiveScan.Window(window.id, root.packageName?.toString() ?: return null, viewport.flattenToString())
            if (viewport.isEmpty || root.windowId != window.id || !PhoneUiObservationPolicy.canMutatePackage(key.pkg))
                return null
            val started = SystemClock.elapsedRealtime()
            val slice = SkydiveScan.read(key, root, cursor, priority, region,
                child = { parent, index -> parent.getChild(index)?.takeIf { it.windowId == key.id } },
                count = { it.childCount },
                describe = { node, path ->
                    if (node.isVisibleToUser && Rect.intersects(viewport, Rect().also(node::getBoundsInScreen)))
                        describe(node, path) else null
                },
                expired = { budget.check(); SystemClock.elapsedRealtime() - started >= 360L })
            if (region != null && slice.incomplete || focusedIdentity() != key) return null
            val all = slice.nodes
            android.util.Log.i("GalaxySSIVoice", "Skydive scan: ms=${SystemClock.elapsedRealtime() - started}" +
                " visible=${all.size} controls=${slice.cursor.hot.size} partial=${slice.incomplete}")
            return PhoneUiSnapshot(key.id, key.pkg, revision(key.id, key.pkg, all), all,
                slice.clipped || all.any { it.textTruncated }, viewport = key.viewport, scan = slice.cursor,
                sliced = slice.incomplete, regional = region != null)
        }
        val nodes = mutableListOf<PhoneUiNode>()
        var visited = 0
        var truncated = false
        val stack = java.util.ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        stack.add(root to "0")
        while (stack.isNotEmpty() && visited < 5_000) {
            budget.check()
            val (node, path) = stack.removeLast()
            visited++
            val bounds = Rect().also(node::getBoundsInScreen)
            if (node.isVisibleToUser && !bounds.isEmpty) nodes += describe(node, path)
            if (path.count { it == '/' } >= 100) { truncated = true; continue }
            val children = budget.claimChildren(node.childCount)
            if (children < node.childCount) truncated = true
            for (index in children - 1 downTo 0) {
                budget.check()
                node.getChild(index)?.let { stack.add(it to "$path/$index") }
            }
        }
        budget.check()
        if (stack.isNotEmpty() || nodes.any { it.textTruncated }) truncated = true
        val viewport = if (navigationHints) Rect().also(window::getBoundsInScreen).flattenToString() else ""
        return PhoneUiSnapshot(window.id, root.packageName?.toString().orEmpty(), revision(window.id, root.packageName, nodes), nodes, truncated,
            viewport = viewport)
    }

    private fun revision(id: Int, pkg: CharSequence?, nodes: List<PhoneUiNode>) =
        MessageDigest.getInstance("SHA-256").digest(
            (id.toString() + pkg + nodes.joinToString("\n")).toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }

    fun act(windowId: Int, revision: String, path: String, operation: String, text: String): Map<String, Any?> {
        val before = snapshot() ?: error("No external application window is available")
        val accepted = dispatch(before, windowId, revision, path, operation, text)
        val deadline = SystemClock.elapsedRealtime() + 1_500L
        var after: PhoneUiSnapshot? = before
        while (accepted && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(80L)
            after = snapshot()
            if (after == null || after.revision != before.revision) break
        }
        return linkedMapOf("_frame" to after?.frame(),
            "accepted" to accepted, "ui_changed" to (after?.revision != before.revision),
            "business_success_verified" to false,
            "observation" to after?.page(), "instruction" to "Verify the requested outcome from a fresh observation; acceptance alone is not task completion.")
    }

    internal fun dispatch(before: PhoneUiSnapshot, windowId: Int, revision: String, path: String,
                          operation: String, text: String, focusedOnly: Boolean = false,
                          active: () -> Boolean = { true }): Boolean {
        require(PhoneUiObservationPolicy.canMutatePackage(before.packageName)) {
            "System security and permission dialogs must be operated by the user"
        }
        require(PhoneUiObservationPolicy.accepts(windowId, revision, before.windowId, before.revision)) {
            "The page changed. Read the target window again before acting."
        }
        val expected = before.nodes.singleOrNull { it.path == path } ?: error("The target node is unavailable")
        require(expected.enabled && !expected.password) { "The target is disabled or is a protected password field" }
        val budget = AccessibilityReadBudget()
        val root = targetWindow(true, focusedOnly, budget)?.takeIf { it.id == windowId }?.root
            ?.takeIf { it.packageName?.toString() == before.packageName } ?: error("Target window changed")
        var node = root
        val parts = path.split('/')
        require(parts.firstOrNull() == "0") { "Invalid node path" }
        for (part in parts.drop(1)) {
            budget.check()
            node = node.getChild(part.toInt()) ?: error("Target node changed")
        }
        budget.check()
        val actual = describe(node, path)
        require(actual == expected && node.isVisibleToUser) {
            val changed = expected.json().keys.filter { expected.json()[it] != actual.json()[it] }
            "Target node changed after observation (${changed.joinToString(",")}); inspect again"
        }
        require(when (operation) {
            "click" -> node.isClickable || navigationHints && actual.offersClick
            "long_click" -> node.isLongClickable || navigationHints && actual.offersLongClick
            "set_text" -> node.isEditable
            "scroll_forward", "scroll_backward" -> node.isScrollable
            else -> false
        }) { "The target does not support this operation" }
        val action = when (operation) {
            "click" -> AccessibilityNodeInfo.ACTION_CLICK
            "long_click" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
            "set_text" -> AccessibilityNodeInfo.ACTION_SET_TEXT
            "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> error("Unsupported UI operation")
        }
        val args = if (operation == "set_text") Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        } else null
        if (!active()) return false
        budget.check()
        return node.performAction(action, args)
    }

    private fun describe(node: AccessibilityNodeInfo, path: String): PhoneUiNode {
        val bounds = Rect().also(node::getBoundsInScreen)
        val secret = node.isPassword
        // Some virtual views expose ACTION_CLICK without setting the clickable flag.
        val actions = if (navigationHints && !secret && !node.isEditable) node.actionList else emptyList()
        val click = actions.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        val longClick = actions.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        val clickable = node.isClickable || click != null
        val icon = navigationHints && !secret && clickable && !node.isEditable && !node.isCheckable &&
            node.contentDescription.isNullOrBlank() && node.text.isNullOrBlank()
        val hint = if (icon) {
            val tooltip = if (android.os.Build.VERSION.SDK_INT >= 28) node.tooltipText else null
            SkydivePhonePolicy.clickHint(click?.label, tooltip)
        } else SkydivePhonePolicy.ClickHint.NONE
        // A separate, visible label is common for icon-only controls. Never read another window.
        val label = if (icon) node.labeledBy?.takeIf {
            it.windowId == node.windowId && it.isVisibleToUser && !it.isEditable && !it.isPassword
        }?.let { it.text?.takeIf(CharSequence::isNotBlank) ?: it.contentDescription } else null
        val description = if (secret) null else label ?: node.contentDescription
        val editor = navigationHints && node.isEditable && !secret
        val raw = if (secret) "[password]" else node.text?.toString().orEmpty()
        val placeholder = if (editor) node.hintText?.toString().orEmpty() else ""
        val text = if (editor) SkydiveScene.editorText(raw, placeholder, node.isShowingHintText) else raw
        return PhoneUiNode(path,
            text.take(1_000),
            description?.toString().orEmpty().take(500),
            node.viewIdResourceName.orEmpty(), node.className?.toString().orEmpty(),
            "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            clickable, node.isLongClickable || longClick, node.isEditable, node.isScrollable,
            node.isEnabled, node.isChecked.takeIf { node.isCheckable }, secret,
            !secret && (raw.length > 1_000 || (description?.length ?: 0) > 500 || placeholder.length > 500),
            hint, placeholder.take(500), click != null, longClick,
            if (navigationHints) node.drawingOrder else null)
    }
}

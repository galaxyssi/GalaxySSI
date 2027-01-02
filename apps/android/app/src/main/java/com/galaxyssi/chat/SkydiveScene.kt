package com.galaxyssi.chat

import com.galaxyssi.chat.SkydiveGesture.Area
import com.galaxyssi.chat.SkydiveGesture.Point

internal enum class SkydiveDispatch(val code: String, val sent: Boolean?) {
    NOT_SENT("gesture_rejected", false), CANCELLED("gesture_cancelled", true),
    TIMED_OUT("gesture_timeout", true), COMPLETED("gesture_completed", true),
    NODE_ACCEPTED("node_accepted", true), NODE_UNVERIFIED("node_unverified", null)
}

/** Match controls from the last issued observation, never a new node with the same p-number. */
internal object SkydiveScene {
    fun editorText(raw: String, hint: String, showingHint: Boolean) =
        if (showingHint && hint.isNotBlank() && raw == hint) "" else raw

    fun sameWindow(old: PhoneUiSnapshot, now: PhoneUiSnapshot) =
        old.windowId == now.windowId && old.packageName == now.packageName && old.viewport == now.viewport

    // A transient Binder stall may slice an otherwise small, complete page. Resume
    // the scan once before acting; never combine controls from separate samples.
    fun retrySlice(reference: PhoneUiSnapshot?, read: PhoneUiSnapshot) =
        reference != null && !reference.sliced && !reference.regional && read.sliced &&
            !read.regional && read.scan?.pending?.isNotEmpty() == true && sameWindow(reference, read)

    fun namedButton(old: PhoneUiSnapshot, now: PhoneUiSnapshot, label: String): PhoneUiNode? {
        if (!SkydiveVisualTap.eligible(old) || !SkydiveVisualTap.eligible(now) ||
            !SkydivePhonePolicy.ordinaryLabel(label)) return null
        val navigation = SkydivePhonePolicy.isBackName(label)
        fun unique(frame: PhoneUiSnapshot) = frame.nodes.singleOrNull { node ->
            node.clickable && !node.editable && if (navigation) {
                // Do not count a container a second time just because it inherits its child's label.
                (SkydivePhonePolicy.visible(node).isNotBlank() || node.clickHint == SkydivePhonePolicy.ClickHint.BACK ||
                    SkydivePhonePolicy.label(frame, node, navigation = false).isBlank()) &&
                    SkydivePhonePolicy.isBackName(SkydivePhonePolicy.label(frame, node))
            } else listOf(node.description, node.text).any { it.trim() == label.trim() }
        }
        val node = unique(old) ?: return null
        if (node != unique(now) || !node.offersClick || node.checked != null || node !in targets(old) ||
            !matches(old, now, node)) return null
        return node
    }

    fun exact(old: PhoneUiSnapshot, now: PhoneUiSnapshot) =
        !old.sliced && !now.sliced && !old.regional && !now.regional &&
            sameWindow(old, now) && old.revision == now.revision

    // A fresh window capture can safely be labelled when the control map still agrees.
    // Pixel dispatch itself is always tied to the newly captured frame.
    fun sameMap(old: PhoneUiSnapshot, now: PhoneUiSnapshot): Boolean {
        if (old.sliced || now.sliced || old.regional || now.regional ||
            old.stablePaths != null || now.stablePaths != null) return false
        if (exact(old, now)) return true
        if (!settled(old, now)) return false
        val controls = targets(old)
        return controls.isNotEmpty() && controls == targets(now) &&
            controls.all { SkydivePhonePolicy.label(old, it) == SkydivePhonePolicy.label(now, it) }
    }

    fun targets(frame: PhoneUiSnapshot) = frame.nodes.asSequence().filter {
        it.enabled && !it.password && frame.stablePaths?.contains(it.path) != false &&
            (it.clickable || it.editable || it.scrollable || it.longClickable)
    }.take(100).toList()

    // Publish only independently revalidated controls when the surrounding page is animated.
    // The nodes still come entirely from the latest pass, including all hit-test neighbours.
    fun stableControls(old: PhoneUiSnapshot, now: PhoneUiSnapshot): PhoneUiSnapshot? {
        if (!sameWindow(old, now)) return null
        if (settled(old, now) && sameMap(old, now)) return now
        val previous = targets(old).associateBy { it.path }
        val paths = targets(now).filter { node ->
            previous[node.path] == node && matches(old, now, node)
        }.mapTo(mutableSetOf()) { it.path }
        return now.copy(stablePaths = paths)
    }

    fun bounds(node: PhoneUiNode, window: Area): Area? {
        val n = node.bounds.split(',').map { it.toIntOrNull() ?: return null }
        if (n.size != 4) return null
        return Area(maxOf(n[0], window.left), maxOf(n[1], window.top), minOf(n[2], window.right),
            minOf(n[3], window.bottom)).takeIf { it.width > 0 && it.height > 0 }
    }

    fun hits(frame: PhoneUiSnapshot, window: Area, motion: SkydiveGesture) =
        frame.nodes.filter { node ->
            bounds(node, window)?.let { box ->
                motion.paths.any { box.contains(it.start) || box.contains(it.end) }
            } == true
        }

    // A list row's centre can be covered by a second button. Only adjust a named
    // target, never a caller-supplied pixel, and only within the original bounds.
    fun clearTap(frame: PhoneUiSnapshot, window: Area, selected: PhoneUiNode,
                 action: String, motion: SkydiveGesture): SkydiveGesture? {
        if (frame.truncated || action !in setOf("click", "select") || selected !in frame.nodes ||
            !selected.clickable || selected.textTruncated || SkydivePhonePolicy.visible(selected).isBlank()) return null
        val area = bounds(selected, window) ?: return null
        if (motion != SkydiveGesture.control(action, "", area)) return null
        val centerHits = hits(frame, window, motion)
        if (SkydivePhonePolicy.review(frame, centerHits, action).reason != "overlap") return null
        val offsets = listOf(250 to 500, 750 to 500, 500 to 250, 500 to 750,
            250 to 250, 750 to 250, 250 to 750, 750 to 750)
        for ((x, y) in offsets) {
            val candidate = SkydiveGesture.parse("click", "$x,$y", area) ?: continue
            val atPoint = hits(frame, window, candidate)
            if (atPoint.filter { it.clickable || it.longClickable || it.editable || it.checked != null }
                    .singleOrNull() != selected) continue
            if (SkydivePhonePolicy.review(frame, atPoint, action).decision == SkydivePhonePolicy.Decision.PROCEED)
                return candidate
        }
        return null
    }

    // An aligned visual tap may hit both a row and the smaller button it contains.
    // Match a unique leaf by ancestry AND geometry, never by z-order or smallest area alone.
    private fun visualLeaf(controls: List<PhoneUiNode>): PhoneUiNode? {
        val leaf = controls.maxByOrNull { it.path.length } ?: return null
        val screen = Area(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        val inner = bounds(leaf, screen) ?: return null
        if (inner.width < 2 || inner.height < 2) return null
        for (parent in controls) {
            if (parent === leaf) continue
            val outer = bounds(parent, screen) ?: return null
            if (!leaf.path.startsWith(parent.path + "/") || outer == inner ||
                outer.left > inner.left || outer.top > inner.top ||
                outer.right < inner.right || outer.bottom < inner.bottom) return null
        }
        return leaf
    }

    // An unnamed toolbar inherits up to four child labels. A separate button at the
    // other end of the row does not describe the tapped button. Only resolve a named,
    // independently invokable leaf, never a coordinate gesture or the toolbar itself.
    fun toolbarButton(frame: PhoneUiSnapshot, window: Area, requested: PhoneUiNode?,
                      hits: List<PhoneUiNode>, aligned: Boolean): PhoneUiNode? {
        if (frame.truncated || frame.sliced || frame.regional || frame.stablePaths != null ||
            requested == null && !aligned) return null
        val controls = hits.filter { it.clickable || it.longClickable || it.editable || it.checked != null }
        if (controls.size < 2 || controls.any { !it.enabled || it.password || it.editable ||
                it.checked != null || it.textTruncated || it.clickHint != SkydivePhonePolicy.ClickHint.NONE }) return null
        val leaf = visualLeaf(controls) ?: return null
        if (requested != null && leaf != requested || !leaf.clickable || !leaf.offersClick ||
            !SkydivePhonePolicy.ordinaryLabel(SkydivePhonePolicy.visible(leaf))) return null
        val box = bounds(leaf, window) ?: return null
        val parents = controls.filterNot { it == leaf }
        if (parents.any { it.text.isNotBlank() || it.description.isNotBlank() }) return null
        val siblings = frame.nodes.filter { other ->
            other.clickable && other.offersClick && other !in hits &&
                parents.any { other.path.startsWith(it.path + "/") } &&
                !other.path.startsWith(leaf.path + "/") && !leaf.path.startsWith(other.path + "/") &&
                bounds(other, window)?.let {
                    it.right <= box.left || it.left >= box.right || it.bottom <= box.top || it.top >= box.bottom
                } == true
        }
        if (siblings.isEmpty()) return null
        // Keep every ancestor's own ID, action hints and all non-button captions.
        val scoped = frame.copy(nodes = frame.nodes.filterNot { node ->
            siblings.any { node == it || node.path.startsWith(it.path + "/") }
        })
        val review = SkydivePhonePolicy.review(scoped, hits, "click", aligned)
        return nativeTarget(scoped, leaf, hits, "click", review, aligned)
    }

    // Layout stability is only for issuing a read. It never authorizes a write.
    fun settled(old: PhoneUiSnapshot, now: PhoneUiSnapshot): Boolean {
        if (!sameWindow(old, now) || old.sliced || now.sliced) return false
        if (old.revision == now.revision) return true
        if (old.truncated || now.truncated || old.nodes.size != now.nodes.size) return false
        return old.nodes.indices.all { i ->
            val a = old.nodes[i]
            val b = now.nodes[i]
            a == b || (!a.clickable && !a.longClickable && !a.editable && !a.scrollable && a.checked == null &&
                a.copy(text = b.text, description = b.description) == b)
        }
    }

    fun branchOf(frame: PhoneUiSnapshot, target: PhoneUiNode): String {
        val list = frame.nodes.filter { target.path.startsWith(it.path + "/") && it.scrollable }
            .maxByOrNull { it.path.length } ?: return target.path
        return list.path + "/" + target.path.removePrefix(list.path + "/").substringBefore('/')
    }

    fun region(frame: PhoneUiSnapshot, target: PhoneUiNode, window: Area, motion: SkydiveGesture) =
        SkydiveScan.Region(branchOf(frame, target), hits(frame, window, motion).mapTo(mutableSetOf()) { it.path })

    fun matches(old: PhoneUiSnapshot, now: PhoneUiSnapshot, target: PhoneUiNode): Boolean {
        if (!sameWindow(old, now) || !target.enabled || target.password || target !in old.nodes ||
            target !in now.nodes) return false
        if (exact(old, now)) return true
        if (old.truncated || now.truncated || target.textTruncated) return false
        // Include the row of a recycled list item and all labels belonging to the target.
        val ancestors = old.nodes.filter { target.path.startsWith(it.path + "/") }
        if (ancestors != now.nodes.filter { target.path.startsWith(it.path + "/") }) return false
        val branch = branchOf(old, target)
        if (old.sliced || now.sliced) {
            // An incomplete row may be recycled for another item. An unvisited descendant
            // can supply a control label, so it is not safe to assume the row is unchanged.
            for (view in listOf(old, now)) {
                if (!view.sliced) continue
                val todo = view.scan?.pending ?: return false
                if (todo.isEmpty() || todo.any { it == branch || it.startsWith("$branch/") }) return false
            }
        }
        fun subtree(frame: PhoneUiSnapshot) = frame.nodes.filter { it.path == branch || it.path.startsWith("$branch/") }
        if (subtree(old) != subtree(now)) return false
        // A duplicate button or editor may now belong to a different item or conversation.
        if (target.editable || target.clickable || target.longClickable) {
            val label = SkydivePhonePolicy.label(old, target)
            if (label.isBlank() && target.viewId.isBlank() && target.editorHint.isBlank()) return false
            if (now.nodes.any { it.path != target.path && it.className == target.className &&
                    it.viewId == target.viewId && it.editorHint == target.editorHint &&
                    SkydivePhonePolicy.label(now, it) == label }) return false
        }
        return true
    }

    fun sameTouch(old: PhoneUiSnapshot, now: PhoneUiSnapshot, target: PhoneUiNode?,
                  window: Area, motion: SkydiveGesture): Boolean =
        exact(old, now) || target != null && matches(old, now, target) &&
            hits(old, window, motion) == hits(now, window, motion)

    // A drawing surface need not expose a clickable accessibility node. Check both
    // finger corridors, not the entire animated page, and never use this for taps.
    fun sameSurface(old: PhoneUiSnapshot, now: PhoneUiSnapshot, window: Area,
                    motion: SkydiveGesture, action: String): Boolean {
        if (action != "pinch" && action != "swipe" || motion.hold != 0L ||
            motion.paths.size != (if (action == "pinch") 2 else 1) ||
            motion.paths.any { it.start == it.end || !window.contains(it.start) || !window.contains(it.end) } ||
            !sameWindow(old, now) || !SkydiveVisualTap.eligible(old) || !SkydiveVisualTap.eligible(now)) return false
        fun corridor(frame: PhoneUiSnapshot) = frame.nodes.filter { node ->
            bounds(node, window)?.let { obstructs(it, motion) } == true
        }
        val touched = corridor(old)
        if (touched != corridor(now)) return false
        // A small button is not a canvas even if it has a perfectly good label.
        if (touched.any { node ->
            if (!node.clickable && !node.longClickable && !node.editable && node.checked == null) false
            else {
                val box = bounds(node, window) ?: return@any true
                node.editable || node.checked != null || motion.paths.any {
                    box.contains(it.start) && !box.contains(it.end)
                }
            }
        }) return false
        val review = SkydivePhonePolicy.review(now, touched, action)
        if (review.decision == SkydivePhonePolicy.Decision.PROCEED) return true
        if (review.reason == "no_control") return true
        // A custom map or image view can itself be an unnamed gesture receiver.
        if (review.reason != "missing_label") return false
        return touched.filter { it.clickable || it.longClickable || it.checked != null }.all { node ->
            val box = bounds(node, window) ?: return@all false
            node.checked == null && motion.paths.all { box.contains(it.start) && box.contains(it.end) }
        }
    }

    /** A native action addresses the requested node, not the ancestor at its centre.
     * Siblings, unknown controls, sensitive targets and arbitrary pixels are never resolved here. */
    fun nativeTarget(frame: PhoneUiSnapshot, requested: PhoneUiNode?, hits: List<PhoneUiNode>,
                     action: String, review: SkydivePhonePolicy.Review, alignedImage: Boolean = false): PhoneUiNode? {
        if (frame.truncated || action !in setOf("select", "click", "long_click")) return null
        val controls = hits.filter { it.clickable || it.longClickable || it.editable || it.checked != null }
        val node = requested ?: controls.singleOrNull() ?:
            if (alignedImage && action != "long_click" && review.reason == "overlap")
                visualLeaf(controls) ?: return null else return null
        if (node !in controls || node !in frame.nodes || !node.enabled || node.password || node.editable ||
            node.checked != null || node.textTruncated) return null
        if (action == "long_click" && !node.offersLongClick || action != "long_click" && !node.offersClick) return null
        if (review.decision != SkydivePhonePolicy.Decision.PROCEED &&
            !(review.decision == SkydivePhonePolicy.Decision.REOBSERVE &&
              review.reason == "overlap")) return null
        if (controls.any { it != node && !node.path.startsWith(it.path + "/") }) return null
        if (SkydivePhonePolicy.label(frame, node, navigation = action != "long_click").isBlank()) return null
        return node
    }

    fun obstructs(box: Area, gesture: SkydiveGesture): Boolean = gesture.paths.any { path ->
        // Conservative screen-space corridor, including held and multi-finger gestures.
        minOf(path.start.x, path.end.x) < box.right && maxOf(path.start.x, path.end.x) >= box.left &&
            minOf(path.start.y, path.end.y) < box.bottom && maxOf(path.start.y, path.end.y) >= box.top
    }

    fun parkingSpot(box: Area, window: Area, gesture: SkydiveGesture): Area? {
        if (!obstructs(box, gesture)) return box
        if (window.width < box.width || window.height < box.height) return null
        val candidates = listOf(window.left, window.right - box.width).flatMap { x ->
            listOf(window.top, (window.top + window.bottom - box.height) / 2, window.bottom - box.height).map { y ->
                Area(x, y, x + box.width, y + box.height)
            }
        }
        return candidates.filterNot { obstructs(it, gesture) }.minByOrNull {
            kotlin.math.abs(it.left - box.left) + kotlin.math.abs(it.top - box.top)
        }
    }

    /** Suggestions for the next planner step only. Never snap or dispatch to a neighbour. */
    fun nearby(frame: PhoneUiSnapshot, window: Area, point: Point): List<String> {
        val radius = minOf(window.width, window.height) * .08f
        return targets(frame).mapIndexedNotNull { index, node ->
            val box = bounds(node, window) ?: return@mapIndexedNotNull null
            if (box.contains(point) || !node.clickable && !node.editable) return@mapIndexedNotNull null
            val dx = maxOf(0f, box.left - point.x, point.x - box.right)
            val dy = maxOf(0f, box.top - point.y, point.y - box.bottom)
            val distance = dx * dx + dy * dy
            if (distance <= radius * radius) "p$index" to distance else null
        }.sortedBy { it.second }.take(3).map { it.first }
    }
}

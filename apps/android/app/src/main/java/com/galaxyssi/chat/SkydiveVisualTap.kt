package com.galaxyssi.chat

import com.galaxyssi.chat.SkydiveGesture.Area
import com.galaxyssi.chat.SkydivePhonePolicy.Decision

/** Resolve text or an icon on the observed surface. No OCR text is sent back. */
internal object SkydiveVisualTap {
    data class Line(val text: String, val box: Area)
    data class Choice(val reason: String, val line: Line? = null)

    private fun key(text: String) = text.filterNot { it.isWhitespace() }
    fun eligible(view: PhoneUiSnapshot) = !view.sliced && !view.regional && !view.truncated &&
        !SkydivePhonePolicy.protectedPage(view)

    private fun actionable(node: PhoneUiNode) =
        node.clickable || node.longClickable || node.editable || node.checked != null

    // Validate the complete hit set before discarding covered branches. Within the foremost
    // branch only an actual, contained Android button can stand in for its parent.
    fun foregroundButton(view: PhoneUiSnapshot, window: Area, hits: List<PhoneUiNode>): PhoneUiNode? {
        if (!eligible(view) || hits.any { !it.enabled || it.textTruncated || it.checked != null }) return null
        val review = SkydivePhonePolicy.review(view, hits, "click")
        if (review.decision != Decision.PROCEED && review.reason !in setOf("overlap", "missing_label")) return null
        val chain = foreground(view, hits)?.filter(::actionable)?.sortedBy { it.path.length } ?: return null
        val leaf = chain.lastOrNull() ?: return null
        if (!leaf.clickable || !leaf.offersClick || leaf.editable || leaf.scrollable) return null
        val box = SkydiveScene.bounds(leaf, window) ?: return null
        for (parent in chain.dropLast(1)) {
            val outer = SkydiveScene.bounds(parent, window) ?: return null
            if (!leaf.path.startsWith(parent.path + "/") || outer.left > box.left || outer.top > box.top ||
                outer.right < box.right || outer.bottom < box.bottom ||
                outer == box && SkydivePhonePolicy.label(view, parent) != SkydivePhonePolicy.label(view, leaf))
                return null
        }
        return leaf
    }

    // An accessible description is not printed text. For a compact, semantically
    // identified icon, compare the pixels at the original point, not a nearby OCR line.
    fun describedIcon(view: PhoneUiSnapshot, window: Area, point: SkydiveGesture.Point): Area? {
        val hits = view.nodes.filter { SkydiveScene.bounds(it, window)?.contains(point) == true }
        val icon = foregroundButton(view, window, hits) ?: return null
        val label = SkydivePhonePolicy.label(view, icon)
        if (!SkydivePhonePolicy.ordinaryLabel(label) ||
            !SkydivePhonePolicy.isBackName(label) && (icon.description.isBlank() || icon.text.isNotBlank())) return null
        val area = SkydiveScene.bounds(icon, window) ?: return null
        if (!compactIcon(area, window)) return null
        return patchAt(area, point)
    }

    private fun compactIcon(area: Area, window: Area): Boolean {
        val size = maxOf(area.width, area.height)
        return size <= minOf(window.width, window.height) / 3 && size <= 2 * minOf(area.width, area.height)
    }

    // Without semantics require an image-addressed icon, no text in its bounds and contrast.
    fun iconPatch(view: PhoneUiSnapshot, window: Area, point: SkydiveGesture.Point, lines: List<Line>): Area? {
        if (!eligible(view) || !window.contains(point)) return null
        val hits = view.nodes.filter { SkydiveScene.bounds(it, window)?.contains(point) == true }
        val icon = foregroundButton(view, window, hits) ?: return null
        if (SkydivePhonePolicy.label(view, icon).isNotBlank()) return null
        val area = SkydiveScene.bounds(icon, window) ?: return null
        val type = icon.className.substringAfterLast('.')
        if (type !in setOf("ImageButton", "Button", "ImageView", "View") ||
            (type == "View" || hits.count(::actionable) > 1) && !compactIcon(area, window)) return null
        if (maxOf(area.width, area.height) > minOf(window.width, window.height) / 3 ||
            lines.any { it.box.left < area.right && it.box.right > area.left &&
                it.box.top < area.bottom && it.box.bottom > area.top }) return null
        return patchAt(area, point)
    }

    private fun patchAt(area: Area, point: SkydiveGesture.Point): Area? {
        val x = point.x.toInt()
        val y = point.y.toInt()
        val radius = minOf(x - area.left, area.right - x - 1, y - area.top, area.bottom - y - 1)
        if (radius < 6) return null
        return Area(x - radius, y - radius, x + radius + 1, y + radius + 1)
    }

    fun hasContrast(pixels: IntArray): Boolean {
        var low = 255
        var high = 0
        for (pixel in pixels) {
            val brightness = ((pixel shr 16 and 255) * 3 + (pixel shr 8 and 255) * 6 + (pixel and 255)) / 10
            low = minOf(low, brightness)
            high = maxOf(high, brightness)
            if (high - low >= 32) return true
        }
        return false
    }

    // Android drawingOrder is relative to siblings, not a global z-index. Compare
    // the first divergent branches, never the leaf indices or traversal order.
    private fun foreground(view: PhoneUiSnapshot, hits: List<PhoneUiNode>): List<PhoneUiNode>? {
        val controls = hits.filter(::actionable)
        if (controls.size < 2) return hits
        val leaves = controls.filter { parent -> controls.none { it.path.startsWith(parent.path + "/") } }
        if (leaves.size == 1) return hits
        val byPath = view.nodes.associateBy { it.path }
        fun above(front: PhoneUiNode, back: PhoneUiNode): Boolean {
            val a = front.path.split('/')
            val b = back.path.split('/')
            val i = (0 until minOf(a.size, b.size)).firstOrNull { a[it] != b[it] } ?: return false
            val left = byPath[a.take(i + 1).joinToString("/")]?.drawingOrder ?: return false
            val right = byPath[b.take(i + 1).joinToString("/")]?.drawingOrder ?: return false
            return left > right
        }
        val top = leaves.singleOrNull { leaf -> leaves.all { it == leaf || above(leaf, it) } } ?: return null
        return hits.filterNot { above(top, it) }
    }

    // For an existing p-ID/window request, do not substitute the closest OCR result.
    // A visible line must actually cover the requested point and resolve to the same hit chain.
    fun resolveAt(view: PhoneUiSnapshot, window: Area, point: SkydiveGesture.Point,
                  lines: List<Line>): Choice {
        if (!eligible(view) || !window.contains(point)) return Choice("incomplete")
        val atPoint = lines.filter { it.box.contains(point) }
        val line = atPoint.singleOrNull() ?: return Choice(if (atPoint.isEmpty()) "not_found" else "ambiguous")
        val choice = resolve(view, window, line.text, lines)
        if (choice.line == null) return choice
        fun controls(p: SkydiveGesture.Point): List<PhoneUiNode>? {
            val hits = view.nodes.filter { SkydiveScene.bounds(it, window)?.contains(p) == true }
            return foreground(view, hits)?.filter(::actionable)
        }
        val pointed = controls(point) ?: return Choice("overlap")
        if (pointed != controls(line.box.center)) return Choice("conflicting_label")
        return choice
    }

    /** A button edge can look like punctuation to the full-window recognizer. Use that
     * line only to select a crop. A fresh exact reading of the same pixels is required. */
    suspend fun resolveLabel(view: PhoneUiSnapshot, window: Area, requested: String, lines: List<Line>,
                             reread: suspend (Area) -> List<Line>?): Choice {
        val first = resolve(view, window, requested, lines)
        if (first.reason != "not_found" || !SkydivePhonePolicy.ordinaryLabel(requested)) return first
        val wanted = key(requested)
        val candidate = lines.singleOrNull { line ->
            val text = key(line.text)
            text.contains(wanted) && text.replaceFirst(wanted, "").none { it.isLetterOrDigit() }
        } ?: return first
        val checked = resolve(view, window, candidate.text, lines)
        if (checked.line == null) return checked
        val hits = view.nodes.filter { SkydiveScene.bounds(it, window)?.contains(candidate.box.center) == true }
        val region = (foreground(view, hits) ?: return Choice("overlap")).asSequence().filter {
            it.clickable && it.enabled && SkydivePhonePolicy.visible(it).isBlank()
        }.mapNotNull { SkydiveScene.bounds(it, window) }
            .filter { it.contains(candidate.box.center) && it.width >= 32 && it.height >= 32 &&
                it.width.toLong() * it.height <= 512_000L }
            .minByOrNull { it.width * it.height } ?: return first
        fun overlaps(a: Area, b: Area) =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
        if (lines.any { it !== candidate && overlaps(it.box, region) }) return Choice("ambiguous")
        val local = reread(region)?.singleOrNull() ?: return first
        if (!region.contains(local.box.center) || !candidate.box.contains(local.box.center) ||
            !local.box.contains(candidate.box.center)) return first
        return resolve(view, window, requested, lines.map { if (it === candidate) local else it })
    }

    fun resolve(view: PhoneUiSnapshot, window: Area, requested: String, lines: List<Line>): Choice {
        if (!eligible(view)) return Choice("incomplete")
        val wanted = key(requested)
        if (wanted.isBlank() || requested.length > 100) return Choice("invalid_label")
        val matches = lines.filter { key(it.text) == wanted }
        val line = matches.singleOrNull() ?: return Choice(if (matches.isEmpty()) "not_found" else "ambiguous")
        val box = line.box
        if (box.left < window.left || box.top < window.top || box.right > window.right ||
            box.bottom > window.bottom || box.width < 4 || box.height < 4 ||
            box.width.toLong() * box.height > 512_000L) return Choice("invalid_bounds")
        if (lines.any { it !== line && it.box.contains(box.center) }) return Choice("ambiguous")
        if (!SkydivePhonePolicy.ordinaryLabel(line.text) || !SkydivePhonePolicy.ordinaryLabel(wanted))
            return Choice("sensitive")
        val motion = SkydiveGesture.control("click", "", box) ?: return Choice("invalid_bounds")
        val hits = SkydiveScene.hits(view, window, motion)
        val review = SkydivePhonePolicy.review(view, hits, "click")
        if (review.decision != Decision.PROCEED && review.reason !in setOf("missing_label", "no_control", "overlap"))
            return Choice(review.reason)
        val front = foreground(view, hits) ?: return Choice("overlap")
        val controls = front.filter(::actionable).sortedBy { it.path.length }
        if (controls.zipWithNext().any { (parent, child) -> !child.path.startsWith(parent.path + "/") })
            return Choice("overlap")
        val leaf = controls.lastOrNull()
        if (leaf != null) {
            if (front.size != hits.size) {
                val area = SkydiveScene.bounds(leaf, window) ?: return Choice("invalid_bounds")
                if (box.left < area.left || box.top < area.top || box.right > area.right ||
                    box.bottom > area.bottom) return Choice("overlap")
            }
            if (!leaf.clickable || !leaf.enabled || leaf.checked != null || leaf.editable) return Choice("disabled")
            val title = SkydivePhonePolicy.visible(leaf)
            if (title.isNotBlank() && listOf(leaf.text, leaf.description, title).none { key(it) == wanted })
                return Choice("conflicting_label")
        }
        if (hits.any { !it.enabled || it.password || it.textTruncated }) return Choice("disabled")
        return Choice("visual_label", line)
    }

    /** Unlike a raw pixel tap, a visually verified target can tolerate unrelated animation.
     * Changes at the point or in its enclosing list row always invalidate it. */
    fun sameRegion(before: PhoneUiSnapshot, after: PhoneUiSnapshot, window: Area, motion: SkydiveGesture): Boolean {
        if (!SkydiveScene.sameWindow(before, after) || !eligible(before) || !eligible(after)) return false
        fun local(frame: PhoneUiSnapshot): List<PhoneUiNode>? {
            val hits = SkydiveScene.hits(frame, window, motion)
            val check = SkydivePhonePolicy.review(frame, hits, "click")
            if (check.decision == Decision.MANUAL || check.decision == Decision.CONFIRM) return null
            return foreground(frame, hits)
        }
        val hits = local(before) ?: return false
        if (hits != local(after)) return false
        val rows = hits.filter { node ->
            hits.any { it.scrollable && node.path.startsWith(it.path + "/") }
        }.map { SkydiveScene.branchOf(before, it) }.distinct()
        for (row in rows) {
            fun children(frame: PhoneUiSnapshot) = frame.nodes.filter { it.path == row || it.path.startsWith(row + "/") }
            if (children(before) != children(after)) return false
        }
        return true
    }
}

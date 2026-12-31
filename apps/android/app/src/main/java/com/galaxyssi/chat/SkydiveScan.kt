package com.galaxyssi.chat

import java.util.ArrayDeque

/**
 * A page cursor contains paths, not accessibility objects or prior screen contents.
 * Each pass reopens those paths from the current root. Slow branches cannot monopolise
 * the read deadline or move an old target ID to another window.
 */
internal object SkydiveScan {
    data class Window(val id: Int, val pkg: String, val viewport: String)
    data class Cursor(val window: Window, val hot: List<String>, val pending: List<String>)
    data class Slice(val nodes: List<PhoneUiNode>, val cursor: Cursor, val incomplete: Boolean, val clipped: Boolean)
    data class Region(val branch: String, val neighbours: Set<String>)
    private const val MAX_PATHS = 5000

    fun <T : Any> read(
        window: Window, root: T, previous: Cursor?, priority: String?, region: Region? = null,
        child: (T, Int) -> T?, count: (T) -> Int, describe: (T, String) -> PhoneUiNode?,
        expired: () -> Boolean
    ): Slice {
        val resume = previous?.takeIf { it.window == window }
        val found = LinkedHashMap<String, PhoneUiNode>()
        val opened = HashMap<String, T?>()
        val queue = ArrayDeque<String>()
        val scheduled = HashSet<String>()
        var clipped = false
        fun enqueue(path: String) {
            if (scheduled.size >= MAX_PATHS) { clipped = true; return }
            if (scheduled.add(path)) queue.addLast(path)
        }
        fun open(path: String): T? {
            if (opened.containsKey(path)) return opened[path]
            val node = if (path == "0") root else {
                val parent = open(path.substringBeforeLast('/')) ?: return null
                val index = path.substringAfterLast('/').toInt()
                if (expired() || index !in 0 until count(parent)) return null
                child(parent, index)
            }
            opened[path] = node
            if (node != null) describe(node, path)?.let { found[path] = it }
            return node
        }

        enqueue("0")
        if (region != null) {
            enqueue(region.branch)
            region.neighbours.forEach(::enqueue)
        } else if (resume != null) {
            priority?.let(::enqueue)
            // Interleave controls with new work, so a large toolbar cannot starve later pages.
            val hot = resume.hot.iterator()
            val pending = resume.pending.iterator()
            while (hot.hasNext() || pending.hasNext()) {
                if (hot.hasNext()) enqueue(hot.next())
                if (pending.hasNext()) enqueue(pending.next())
            }
        }
        // Alternate sibling order so trailing toolbars are visited ahead of long lists.
        while (queue.isNotEmpty() && !expired()) {
            val path = queue.first()
            val node = open(path)
            queue.removeFirst()
            if (expired()) {
                // Don't let the same slow Binder node block the front of every slice.
                queue.addLast(path)
                break
            }
            if (node == null) continue
            if (region != null && path != region.branch && !path.startsWith(region.branch + "/")) continue
            val size = count(node)
            if (size == 0) continue
            if (path.count { it == '/' } >= 100) { clipped = true; continue }
            for (step in 0 until size) {
                if (scheduled.size >= MAX_PATHS) { clipped = true; break }
                val i = if (step % 2 == 0) step / 2 else size - 1 - step / 2
                enqueue("$path/$i")
            }
        }
        // Canonical order keeps a different traversal order from changing target IDs or hashes.
        val nodes = found.values.sortedBy { it.path }
        val hot = nodes.asSequence().filter { it.enabled && !it.password &&
            (it.clickable || it.editable || it.longClickable || it.scrollable) }.map { it.path }.take(100).toList()
        return Slice(nodes, Cursor(window, hot, queue.toList()), clipped || queue.isNotEmpty(), clipped)
    }
}

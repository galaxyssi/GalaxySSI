package com.galaxyssi.chat

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Compose a rolling view, leaving the journal and pending translation identities intact. */
internal class FloatingCaptions(private val transcript: MeetingTranscript) {
    data class Block(val original: String, val translated: String)
    private val sentences by lazy { BreakIterator.getSentenceInstance(Locale.ROOT) }
    var first = 0
        private set
    private var previewId = ""
    var preview: MeetingTranscript.Line? = null
        private set

    fun newScene() {
        clearPreview()
        first = transcript.lines.size
    }

    fun clearPreview() {
        preview = null
        previewId = ""
    }

    fun delta(id: String, fragment: String, speaker: String = "") {
        if (id.isBlank() || fragment.isEmpty() || transcript.hasInput(id, speaker)) return
        if (id != previewId) {
            previewId = id
            preview = MeetingTranscript.Line("", "", 0)
        }
        preview?.let { it.original = (it.original + fragment).takeLast(1200) }
    }

    fun received(final: Boolean, id: String) {
        if (id == previewId) clearPreview()
        // Explicit ASR completion is stronger than the fallback punctuation/time-gap heuristic.
        if (final) transcript.boundary()
    }

    fun recentIndices(): List<Int> = (transcript.lines.lastIndex downTo first).asSequence()
        .filterNot { transcript.lines[it].written }.take(4).toList().asReversed()

    fun block(status: String, placeholder: String): Block {
        val lines = recentIndices().mapTo(ArrayList()) { transcript.lines[it] }
        preview?.let { lines.add(it) }
        val original = rollingText(lines.map { it.original })
        val translated = rollingText(lines.mapNotNull { it.displayTranslation })
        val latest = lines.lastOrNull()
        return Block(original, when {
            latest == null -> status
            translated.isNotBlank() -> translated
            latest.translation != null || MeetingTranscript.chineseSource(original) == null -> ""
            else -> placeholder
        })
    }

    // Each transcript row already begins after a pause, a speaker change or an ASR boundary.
    // Also split full sentences delivered together in a single recognition result.
    private fun rollingText(parts: List<String>): String {
        val tail = ArrayDeque<String>(4)
        for (part in parts) {
            sentences.setText(part)
            var begin = sentences.first()
            var end = sentences.next()
            while (end != BreakIterator.DONE) {
                val sentence = part.substring(begin, end).trim()
                if (sentence.isNotEmpty()) {
                    if (tail.size == 4) tail.removeFirst()
                    tail.addLast(sentence)
                }
                begin = end
                end = sentences.next()
            }
        }
        sentences.setText("")
        return tail.joinToString("\n")
    }
}

/** Lock to the initial drag axis so repositioning never turns into a swipe mid-gesture. */
internal class CaptionDrag(private val slop: Int, private val swipe: Int, private val phone: Boolean) {
    enum class Action { NONE, MOVE, COLLAPSE, EXPAND }
    private var horizontal: Boolean? = null

    fun reset() { horizontal = null }

    fun action(dx: Float, dy: Float, collapsed: Boolean, released: Boolean): Action {
        if (horizontal == null) {
            if (maxOf(abs(dx), abs(dy)) <= slop) return Action.NONE
            horizontal = phone && abs(dx) > abs(dy) * 1.25f
        }
        if (horizontal != true) return Action.MOVE
        if (!released) return Action.NONE
        return when {
            !collapsed && dx >= swipe -> Action.COLLAPSE
            collapsed && dx <= -swipe / 2f -> Action.EXPAND
            else -> Action.NONE
        }
    }
}

/** Fractional free space keeps the caption panel reachable after rotation and font changes. */
internal data class CaptionPosition(val x: Float = .5f, val y: Float = 1f) {
    fun left(space: Int) = (x.coerceIn(0f, 1f) * space.coerceAtLeast(0)).roundToInt()
    fun top(space: Int) = (y.coerceIn(0f, 1f) * space.coerceAtLeast(0)).roundToInt()

    fun moved(left: Int, top: Int, width: Int, height: Int) = CaptionPosition(
        if (width > 0) left.coerceIn(0, width).toFloat() / width else x,
        if (height > 0) top.coerceIn(0, height).toFloat() / height else y
    )
}

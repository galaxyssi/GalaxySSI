package com.galaxyssi.chat

import kotlin.math.roundToInt

/** Keep the transcript's line identity: a delayed translation must never fill the other slot. */
internal class FloatingCaptions(private val transcript: MeetingTranscript) {
    data class Pairing(val previous: Int?, val current: Int?)
    private var first = 0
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

    fun slots(): Pairing {
        val lines = transcript.lines
        val last = (lines.lastIndex downTo first).firstOrNull { !lines[it].written }
            ?: return Pairing(null, null)
        if (preview != null || !transcript.openSpeech || last != lines.lastIndex)
            return Pairing(last, null)
        return Pairing((last - 1 downTo first).firstOrNull { !lines[it].written }, last)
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

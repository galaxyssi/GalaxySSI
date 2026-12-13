package com.galaxyssi.chat

import java.util.Locale

internal class MeetingTranscript {
    class Line(val time: String, var original: String, var end: Long, var translation: String? = null)
    val lines = ArrayList<Line>()
    private val seen = linkedSetOf<String>()
    private var separate = true

    fun boundary() { separate = true }

    companion object {
        // Expand ambiguous terms for the offline translator, never for the transcript or minutes.
        private val pilot = Regex("""(?i)\bpilot\b(?!\s+\w)""")
        private val project = Regex("""(?i)\b(results?|rollout|launch|budget|feedback|trial|phase)\b""")
        private val aviation = Regex("""(?i)\b(plane|flight|crew|aircraft|pilot's|airline|cockpit)\b""")
        private val captions = Regex("""(?i)\bcaptions\b""")
        private val media = Regex("""(?i)\b(larger|smaller|font|size|live|closed|video|screen|demo|enable|disable)\b""")

        fun translationInput(original: String): String {
            var text = original.trim()
            if (project.containsMatchIn(text) && !aviation.containsMatchIn(text)) {
                text = pilot.replace(text, "pilot project")
            }
            if (media.containsMatchIn(text)) text = captions.replace(text, "subtitles")
            return text
        }
    }

    fun append(fragment: String, start: Long, end: Long, id: String): Boolean {
        if (fragment.isEmpty() || id.isNotBlank() && !seen.add(id)) return false
        if (seen.size > 128) seen.remove(seen.first())
        val last = lines.lastOrNull()
        // V3 can put the previous sentence's punctuation on the next speech fragment.
        val prefix = if (last == null) "" else fragment.takeWhile { it in ".?!。！？" }
        val splitAfterPrefix = prefix.isNotEmpty() && (fragment.getOrNull(prefix.length)?.isWhitespace() == true ||
            prefix.last() in "。！？" || last != null && start - last.end >= 900)
        val text = if (splitAfterPrefix) {
            requireNotNull(last).original += prefix
            last.translation = null
            fragment.drop(prefix.length)
        } else fragment
        if (separate || splitAfterPrefix || last == null || start - last.end >= 900 || last.original.length >= 160 ||
            last.original.trimEnd().lastOrNull() in listOf('。', '！', '？', '!', '?') ||
            last.original.endsWith('.') && text.first().isWhitespace()) {
            if (text.isBlank()) return splitAfterPrefix
            val time = String.format(Locale.ROOT, "%02d:%02d", start / 60000, start / 1000 % 60)
            lines.add(Line(time, text.trimStart(), end))
            separate = false
        } else {
            last.original += text
            last.end = maxOf(last.end, end)
            last.translation = null
        }
        return true
    }
}

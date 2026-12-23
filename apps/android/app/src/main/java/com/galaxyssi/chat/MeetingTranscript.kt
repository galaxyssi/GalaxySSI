package com.galaxyssi.chat

import java.util.Locale

/** Task receipts update in place; a first reply occupies its own arrival slot among captions. */
internal class MeetingTaskSlots(private val transcript: MeetingTranscript) {
    private val positions = linkedMapOf<Pair<String, Boolean>, Int>()
    val size get() = transcript.lines.size + positions.size
    fun position(token: String, reply: Boolean = false) = positions[token to reply]
    fun put(token: String, reply: Boolean): Int = positions.getOrPut(token to reply) {
        transcript.boundary()
        size
    }
    fun captionPosition(index: Int) = positions.values.fold(index) { position, task ->
        if (task <= position) position + 1 else position
    }
    fun captionIndex(position: Int) = position - positions.values.count { it < position }
}

internal class MeetingTranscript {
    class Line(val time: String, var original: String, var end: Long, val speaker: String = "",
               translation: String? = null, val written: Boolean = false) {
        val heading get() = if (speaker.isBlank()) time else "$speaker · $time"
        private var translatedSource = original
        private var preview = translation

        // The journal and exports must never pair a partial translation with a longer original.
        var translation: String?
            get() = preview.takeIf { translatedSource == original }
            set(value) {
                translatedSource = original
                preview = value
            }

        val displayTranslation: String?
            get() = preview?.takeIf {
                it.isNotBlank() && it != translatedSource && it != original &&
                    (translatedSource == original || original.startsWith(translatedSource) &&
                        chineseSource(translatedSource) == chineseSource(original))
            }

        fun acceptTranslation(source: String, result: String): Boolean {
            if (source == original) {
                translation = result
                return true
            }
            if (source.isBlank() || !original.startsWith(source) || chineseSource(source) != chineseSource(original) ||
                result.isBlank() || source == result || (preview != null && translatedSource.length >= source.length))
                return false
            translatedSource = source
            preview = result
            return true
        }
    }
    val lines = ArrayList<Line>()
    private val seen = linkedSetOf<String>()
    fun hasInput(id: String, speaker: String) = "$speaker:$id" in seen
    private var separate = true
    // A caption is still revisable until a turn boundary or the next segment.
    val openSpeech get() = !separate && lines.lastOrNull()?.written == false
    private var lastWritten = -1
    private val currentWritten = ArrayList<Written>()
    // Identity, not matching text, binds review to this connection and this exact row.
    class Written(val time: String, val text: String, val fromMinutes: Boolean = false)

    fun writtenChoices(): List<Written> = currentWritten.toList()

    /** Only the local picker sees these candidates. They are not spoken messages or remembered context. */
    fun offerMinutes(label: String, text: String): Boolean {
        if (text.isBlank() || text.toByteArray().size > VoiceInlineInput.MAX_BYTES ||
            currentWritten.any { it.fromMinutes }) return false
        val rows = text.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.take(129).toList()
        if (rows.size > 128) return false
        rows.forEachIndexed { index, row -> currentWritten.add(Written("$label " + (index + 1), row, true)) }
        return true
    }

    fun reviewedText(selected: List<Written>): String? {
        if (selected.isEmpty()) return null
        val allowed = selected.toHashSet()
        val ordered = currentWritten.filter { it in allowed }
        if (ordered.size != selected.size) return null
        return ordered.joinToString("\n\n") { it.text }
    }

    private var revisableId: String? = null
    private var revisablePrefix = ""
    fun boundary() {
        separate = true
        revisableId = null
    }
    fun newConnection() {
        boundary()
        seen.clear()
        currentWritten.clear()
        lastWritten = -1
    }

    /** A complete display item must never merge into a spoken fragment or be translated in place. */
    fun addWritten(raw: String, start: Long, speaker: String): Int? {
        if (raw.length !in 1..6000 || raw.isBlank()) return null
        val text = raw.replace("\r\n", "\n").trim()
        if (lastWritten >= 0 && lines[lastWritten].original == text &&
            start - lines[lastWritten].end in 0L..10000L) return lastWritten
        val time = String.format(Locale.ROOT, "%02d:%02d", start / 60000, start / 1000 % 60)
        lines.add(Line(time, text, start, speaker, written = true))
        currentWritten.add(Written(time, text))
        lastWritten = lines.lastIndex
        boundary()
        return lastWritten
    }

    companion object {
        // Count words rather than letters so a product name does not outweigh a Chinese sentence.
        private val latinWord = Regex("[A-Za-z]+")
        private val link = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        fun chineseSource(text: String): Boolean? {
            val speech = link.replace(text, "")
            val han = speech.count { it in '\u3400'..'\u9fff' }
            val words = latinWord.findAll(speech).count()
            return if (han + words == 0) null else han >= words
        }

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

    fun append(fragment: String, start: Long, end: Long, id: String, speaker: String = "",
               partial: Boolean = false): Boolean {
        if (fragment.isEmpty()) return false
        val key = "$speaker:$id"
        // Only explicitly unfinished transcript snapshots can revise their own last fragment.
        if (id.isNotBlank() && key == revisableId && openSpeech) {
            val line = lines.last()
            line.original = revisablePrefix + if (revisablePrefix.isEmpty()) fragment.trimStart() else fragment
            line.end = maxOf(line.end, end)
            if (!partial) revisableId = null
            return true
        }
        if (id.isNotBlank() && !seen.add(key)) return false
        revisableId = null
        if (seen.size > 128) seen.remove(seen.first())
        val last = lines.lastOrNull()
        // V3 can put the previous sentence's punctuation on the next speech fragment.
        val prefix = if (last == null || separate || last.speaker != speaker) "" else fragment.takeWhile { it in ".?!。！？" }
        val splitAfterPrefix = prefix.isNotEmpty() && (fragment.getOrNull(prefix.length)?.isWhitespace() == true ||
            prefix.last() in "。！？" || last != null && start - last.end >= 900)
        val text = if (splitAfterPrefix) {
            requireNotNull(last).original += prefix
            fragment.drop(prefix.length)
        } else fragment
        if (separate || splitAfterPrefix || last == null || last.speaker != speaker ||
            start - last.end >= 900 || last.original.length >= 160 ||
            last.original.trimEnd().lastOrNull() in listOf('。', '！', '？', '!', '?') ||
            last.original.endsWith('.') && text.first().isWhitespace()) {
            if (text.isBlank()) return splitAfterPrefix
            val time = String.format(Locale.ROOT, "%02d:%02d", start / 60000, start / 1000 % 60)
            lines.add(Line(time, text.trimStart(), end, speaker))
            separate = false
        } else {
            if (partial) revisablePrefix = last.original
            last.original += text
            last.end = maxOf(last.end, end)
        }
        if (partial && id.isNotBlank()) {
            if (lines.last() !== last) revisablePrefix = ""
            revisableId = key
        }
        return true
    }
}

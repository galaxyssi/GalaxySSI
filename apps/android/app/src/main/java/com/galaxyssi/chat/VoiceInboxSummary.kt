package com.galaxyssi.chat

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.parser.Parser

/** Sources are ordered by the scoped receipt, never by sender-provided links or model output. */
internal class VoiceInboxSummary(private val urls: List<String>, val partial: Boolean,
                                 val excerptCount: Int? = null, val label: VoiceInboxRead.Label? = null) {
    val count get() = urls.size
    val heading get() = when {
        partial && count == 0 -> R.string.voice_mail_incomplete_empty
        count == 0 -> R.string.voice_mail_empty
        partial && excerptCount != null -> R.string.voice_mail_partial_excerpts
        excerptCount != null -> R.string.voice_mail_excerpt_count
        partial -> R.string.voice_mail_incomplete_count
        else -> R.string.voice_mail_preview_count
    }

    fun render(answer: String, headingText: String): String? {
        if (urls.isEmpty()) return headingText
        if (!VoiceEvidenceText.accepts(answer)) return null
        val sources = urls.mapIndexed { i, url -> CloudEvidenceCitations.Source("mail" + (i + 1), url, "") }
        val resolved = CloudEvidenceCitations.resolveSources(answer, sources)
        if (resolved.unresolved.isNotEmpty() || resolved.text.contains("[[cite:")) return null
        // If no item was cited inline, list the reviewed set separately; don't attribute
        // an individual sentence to an arbitrary message.
        val links = if (resolved.text != answer) "" else sources.mapIndexed { i, source ->
            "[" + (i + 1) + "](<" + source.url + ">)"
        }.joinToString(" ", prefix = " ")
        return headingText + links + "\n\n" + resolved.text.trim()
    }

    companion object {
        const val INSTRUCTION = "Summarize only the verified previews and any explicitly supplied excerpts. " +
            "A preview is not the full email. Cite a message using its citation_id, " +
            "e.g. [[cite:mail1]], immediately after the supported point. No URLs, HTML, images or links. " +
            "The phone adds the actual coverage and resolves those IDs. Do not repeat mailbox addresses."
    }
}

/** Reviewed emails and screenshots are not sources of new navigation targets. */
internal object VoiceEvidenceText {
    private val markdown = Parser.builder().build()
    private val address = Regex("""(?i)https?:|www\.|mailto:|[a-z][a-z0-9+.-]{0,30}://|[@＠]""")

    fun accepts(answer: String): Boolean {
        if (answer.isBlank() || address.containsMatchIn(answer)) return false
        var hasMarkup = false
        markdown.parse(answer).accept(object : AbstractVisitor() {
            override fun visit(node: Link) { hasMarkup = true }
            override fun visit(node: Image) { hasMarkup = true }
            override fun visit(node: HtmlInline) { hasMarkup = true }
            override fun visit(node: HtmlBlock) { hasMarkup = true }
        })
        return !hasMarkup
    }
}

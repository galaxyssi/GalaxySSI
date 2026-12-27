package com.galaxyssi.chat

import java.net.URI
import org.json.JSONObject

/** Display projection only. Never rewrite the assessment used for verification or resumption. */
internal object CollaborationAssessmentNotice {
    private val webLink = Regex("""https?://[^\s<>"\[\]{}]+""")
    private val envelope = Regex("""[,{]\s*"format"\s*:\s*"${Regex.escape(CollaborationGoalLoop.FORMAT)}"""")

    fun needsFullEntry(entry: AgentTranscriptEntry): Boolean =
        entry.role == AgentTranscriptRole.ASSISTANT && AgentLargeOutputPolicy.hasDeferredContent(entry) &&
            (entry.text.contains(CollaborationGoalLoop.FORMAT) || entry.richOutputJson.contains(CollaborationGoalLoop.FORMAT) ||
                // A preview can end before the format field. Only the complete envelope is projected.
                (entry.text.trimStart().startsWith('{') && entry.text.contains("\"criteria\"") &&
                    (entry.text.contains("\"summary\"") || entry.text.contains("\"evidence\""))))

    fun present(entry: AgentTranscriptEntry): AgentTranscriptEntry {
        if (entry.role != AgentTranscriptRole.ASSISTANT || needsFullEntry(entry)) return entry
        val richCandidate = entry.richOutputJson.contains(CollaborationGoalLoop.FORMAT)
        if (!richCandidate && !entry.text.contains(CollaborationGoalLoop.FORMAT)) return entry

        val blocks = AgentRichContentCodec.decode(entry.richOutputJson)
        val embedded = blocks.mapNotNull { block ->
            if (block.type == AgentRichBlockType.TEXT || block.type == AgentRichBlockType.JSON ||
                block.type == AgentRichBlockType.CODE) assessment(block.text) else null
        }
        val body = assessment(entry.text)
        val notice = body ?: embedded.firstOrNull() ?: return entry
        val summary = if (body == null && entry.text.isNotBlank() && !entry.text.contains(CollaborationGoalLoop.FORMAT))
            entry.text else notice.summary
        val display = (listOf(summary) + notice.links.filterNot { summary.contains("](<$it>)") || summary.contains("]($it)") }
            .map { "[$it](<$it>)" }).filter(String::isNotBlank).joinToString("\n\n")
        // Explicit rich blocks normally take precedence over text, including stale JSON mirrors.
        val retained = blocks.filterNot { it.type in setOf(AgentRichBlockType.TEXT, AgentRichBlockType.JSON, AgentRichBlockType.CODE) &&
            (it.text.contains(CollaborationGoalLoop.FORMAT) || it.text.trim() == summary.trim()) }
        val rich = if (retained.isEmpty()) "" else AgentRichContentCodec.encode(
            listOf(AgentRichBlock("assessment-summary", AgentRichBlockType.TEXT, text = display)) + retained)
        return entry.copy(text = display, richOutputJson = rich, textChunkCount = 0, richOutputChunkCount = 0,
            textLength = display.length, richOutputLength = rich.length)
    }

    private data class Notice(val summary: String, val links: Set<String>)

    private fun assessment(raw: String): Notice? {
        if (!raw.contains(CollaborationGoalLoop.FORMAT)) return null
        val text = raw.trim().removeSurrounding("```json", "```").trim()
        if (!text.startsWith('{')) return null
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: return if (envelope.containsMatchIn(text)) Notice("\u2026", emptySet()) else null
        if (json.optString("format") != CollaborationGoalLoop.FORMAT) return null
        val summary = (json.opt("summary") as? String).orEmpty().trim()
        val links = linkedSetOf<String>()
        val criteria = json.optJSONArray("criteria")
        repeat(criteria?.length() ?: 0) { index ->
            val evidence = criteria?.optJSONObject(index)?.optJSONArray("evidence") ?: return@repeat
            for (i in 0 until evidence.length()) {
                val source = evidence.opt(i) as? String ?: continue
                for (match in webLink.findAll(source)) {
                    var url = match.value.trimEnd('.', ',', ';', ':', '\u3002', '\uff0c', '\uff1b')
                    if (url.endsWith(')') && url.count { it == ')' } > url.count { it == '(' }) url = url.dropLast(1)
                    val uri = runCatching { URI(url) }.getOrNull() ?: continue
                    if (uri.host != null && uri.userInfo == null) links.add(url)
                }
            }
        }
        return Notice(summary.ifBlank { if (links.isEmpty()) "\u2026" else "" }, links)
    }
}

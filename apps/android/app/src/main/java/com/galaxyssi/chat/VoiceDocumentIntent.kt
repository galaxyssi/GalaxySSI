package com.galaxyssi.chat

import java.text.Normalizer
import java.util.Locale
import org.json.JSONObject

/** Apply the caller's constraints independently of what the planner inferred from an untrusted document. */
internal class VoiceDocumentIntent(goal: String) {
    val format = VoiceDelegationLexicon.requestedFormat(goal)
    val reference = VoiceDelegationLexicon.requestedReference(goal)
    val document = format != null || VoiceDelegationLexicon.documentTask.containsMatchIn(goal)
    private val requiresFinal = VoiceDelegationLexicon.finalDocument.containsMatchIn(goal)
    private val excludeDrafts = requiresFinal || VoiceDelegationLexicon.skipDrafts.containsMatchIn(goal)
    val delivery = (VoiceDelegationLexicon.toSelf.containsMatchIn(goal) ||
        VoiceDelegationLexicon.returnDocument.containsMatchIn(goal)) &&
        !VoiceDelegationLexicon.otherRecipient.containsMatchIn(goal) &&
        !VoiceDelegationLexicon.avoidReturn.containsMatchIn(goal) &&
        !VoiceDelegationLexicon.noFinal.containsMatchIn(goal)
    private val version = VoiceDelegationLexicon.versionOrder.containsMatchIn(goal)
    private val modified = VoiceDelegationLexicon.modifiedOrder.containsMatchIn(goal)
    private val rule = when {
        version == modified || VoiceDelegationLexicon.avoidFileOrder.containsMatchIn(goal) -> null
        version -> "highest_version"
        else -> "latest_modified"
    }
    val needsComparison get() = excludeDrafts || version || modified || reference != null

    // Compare constraints, not transcript similarity. A lookup cannot become a transfer
    // or lose its ranking rule in a model-generated paraphrase.
    fun preserves(spoken: VoiceDocumentIntent): Boolean =
        format == spoken.format && reference == spoken.reference &&
            (!delivery || spoken.delivery) && (!spoken.excludeDrafts || excludeDrafts) &&
            (!spoken.requiresFinal || requiresFinal) && version == spoken.version &&
            modified == spoken.modified && rule == spoken.rule

    private fun terms(input: JSONObject, key: String): List<String> {
        val list = input.optJSONArray(key) ?: return emptyList()
        return (0 until list.length()).map { list.getString(it).trim().lowercase(Locale.ROOT) }
    }

    fun permitsCheck(input: JSONObject): Boolean {
        if (input.opt("selection") != rule || (version && modified)) return false
        if (reference != null && (reference == CLARIFY || reference !in terms(input, "required_terms"))) return false
        if (!excludeDrafts) return true
        val excluded = terms(input, "excluded_terms")
        if (!excluded.containsAll(draftTerms)) return false
        if (!requiresFinal) return true
        return terms(input, "required_terms").any { VoiceDelegationLexicon.finalDocument.matches(it) }
    }

    fun permitsReturn(path: String, checked: JSONObject?): Boolean {
        if (!delivery || format != null && !hasFormat(path, format)) return false
        if (reference != null && !VoiceFileClue.matchesName(reference, path)) return false
        if (checked == null) return !needsComparison
        if (!permitsCheck(checked)) return false
        val name = Normalizer.normalize(path, Normalizer.Form.NFKC).replace('_', ' ').replace('-', ' ')
        return !excludeDrafts || !VoiceDelegationLexicon.negativeDocument.containsMatchIn(name)
    }

    fun guidance(): String = buildString {
        if (needsComparison) append("Compare content even for one result. ")
        if (excludeDrafts) append("Include these literal excluded_terms: ").append(draftTerms.joinToString(", "))
            .append(". Skip draft paths in search. ")
        if (requiresFinal) append("Require an explicit final marker in required_terms (e.g. 定稿 or final). " +
            "A marker is a text match, not proof of approval. If unsupported, ask for a distinguishing clue. ")
        if (version && modified) append("Ask which ranking rule takes precedence before comparing. ")
        else if (rule != null) append("Use selection=").append(rule).append(". ")
        else append("No approved ranking rule. Omit selection. ")
        if (!delivery) append("No explicit return to the initiating phone. Never transfer or ask to pick a file to send.")
    }

    companion object {
        const val FORMAT_BINDING = "document_format_v1"
        const val REFERENCE_BINDING = "document_reference_digest_v1"
        const val CLARIFY = "clarify"
        private val draftTerms = listOf("草稿", "初稿", "未定稿", "非定稿", "draft", "not final")

        private fun hasFormat(path: String, format: String) = format in VoiceDelegationLexicon.documentFormats &&
            path.substringAfterLast('.', "").equals(format, ignoreCase = true)

        fun formatStep(tool: String) = tool in setOf(AgentDesktopRemoteNativeTools.FILE_SEARCH,
            AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS, AgentDesktopRemoteNativeTools.FILE_COMPARE,
            AgentDesktopRemoteNativeTools.FILE_RETURN)

        fun referenceDigest(reference: String) =
            if (reference == CLARIFY) CLARIFY else AgentNativeJsonCodec.sha256(reference.lowercase(Locale.ROOT))

        fun permitsReference(digest: String?, tool: String, input: JSONObject): Boolean {
            if (digest == null || !formatStep(tool)) return true
            if (digest == CLARIFY) return false
            return when (tool) {
                AgentDesktopRemoteNativeTools.FILE_SEARCH -> referenceDigest(input.optString("query")) == digest
                AgentDesktopRemoteNativeTools.FILE_COMPARE -> {
                    val terms = input.optJSONArray("required_terms") ?: return false
                    (0 until terms.length()).any { referenceDigest(terms.optString(it)) == digest }
                }
                AgentDesktopRemoteNativeTools.FILE_RETURN ->
                    VoiceFileClue.matchesNameDigest(digest, input.optString("relative_path"))
                // Gmail derives its clue from the scoped search. The comparison must
                // also include the caller's number.
                else -> true
            }
        }

        // The route carries only the requested suffix, not the original private query.
        fun permitsFormat(format: String?, tool: String, input: JSONObject): Boolean {
            if (format == null || !formatStep(tool)) return true
            if (format !in VoiceDelegationLexicon.documentFormats) return false
            return when (tool) {
                AgentDesktopRemoteNativeTools.FILE_SEARCH -> {
                    val extensions = input.optJSONArray("extensions") ?: return false
                    extensions.length() == 1 && extensions.optString(0).removePrefix(".").equals(format, true)
                }
                AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS -> input.opt("extension") == format
                AgentDesktopRemoteNativeTools.FILE_COMPARE -> {
                    val files = input.optJSONArray("files") ?: return false
                    files.length() in 1..4 && (0 until files.length()).all {
                        hasFormat(files.optJSONObject(it)?.optString("relative_path").orEmpty(), format)
                    }
                }
                AgentDesktopRemoteNativeTools.FILE_RETURN -> hasFormat(input.optString("relative_path"), format)
                else -> false
            }
        }
    }
}

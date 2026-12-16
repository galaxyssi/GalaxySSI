package com.galaxyssi.chat

/** Local corroboration, not a grant. Do not concatenate OCR lines or match part of a reference number. */
internal object VoiceFileClue {
    private val version = Regex("""[ ._-](?:v|rev|版本)\d{1,8}(?:\.\d{1,8}){0,3}$""", RegexOption.IGNORE_CASE)

    private fun nameForms(path: String): List<String> {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val stem = if (name.substringAfterLast('.', "").lowercase() in VoiceDelegationLexicon.documentFormats)
            name.substringBeforeLast('.') else name
        return listOf(stem, stem.replace(version, "")).distinct()
    }

    fun matchesName(reference: String, path: String) = matches(reference, nameForms(path))

    fun matchesNameDigest(digest: String, path: String): Boolean {
        val names = nameForms(path)
        return names.any { name ->
            VoiceDelegationLexicon.documentNumbers(name).any { number ->
                matches(number, names) && VoiceDocumentIntent.referenceDigest(number) == digest
            }
        }
    }

    private fun Char.identifier() = this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z' ||
        this == '-' || this == '_'

    fun matches(query: String, lines: List<String>): Boolean {
        if (query.length !in 3..100 || query != query.trim() || query.count { it.isLetterOrDigit() } < 3 ||
            query.any { !it.isLetterOrDigit() && it !in " -_.()（）" } ||
            !VoiceDelegationLexicon.distinctiveDocumentClue(query)) return false
        return lines.any { line ->
            var start = line.indexOf(query, ignoreCase = true)
            while (start >= 0) {
                val end = start + query.length
                val left = line.getOrNull(start - 1)
                val right = line.getOrNull(end)
                if ((!query.first().identifier() || left?.identifier() != true) &&
                    (!query.last().identifier() || right?.identifier() != true) &&
                    !continuesReference(line, end) &&
                    !(left == '.' && line.getOrNull(start - 2)?.identifier() == true)) return@any true
                start = line.indexOf(query, start + 1, ignoreCase = true)
            }
            false
        }
    }

    private fun continuesReference(line: String, end: Int): Boolean {
        if (line.getOrNull(end) != '.' || line.getOrNull(end + 1)?.identifier() != true) return false
        val tail = line.substring(end + 1).takeWhile { it.identifier() || it == '.' }
        return tail.removeSuffix(".").lowercase() !in VoiceDelegationLexicon.documentFormats
    }
}

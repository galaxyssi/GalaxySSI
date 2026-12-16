package com.galaxyssi.chat

import org.json.JSONObject

/** Untrusted names describe candidates; only the verified replacement handle may travel back. */
internal class DesktopSourceSelection private constructor(
    private val clue: String,
    private val candidates: Set<File>,
    private val modified: Map<String, Long>,
    private val direct: Boolean
) {
    private data class File(val id: String, val root: String, val path: String, val size: Long)
    val singleDirect get() = direct && candidates.size == 1

    fun permits(action: AgentAction, comparison: AgentAction?, intent: VoiceDocumentIntent? = null): Boolean = runCatching {
        val input = JSONObject(action.parameters.getValue("input_json"))
        if (comparison == null && action.parameters["tool_id"] == AgentDesktopRemoteNativeTools.FILE_RETURN) {
            singleDirect && intent?.permitsReturn(candidates.single().path, null) != false && file(input) == candidates.single()
        } else if (comparison == null) {
            val terms = input.getJSONArray("required_terms")
            val files = input.getJSONArray("files")
            intent?.permitsCheck(input) != false && (intent?.delivery != false || input.opt("offer_pick") != true) &&
                (input.opt("selection") != "latest_modified" || modified.size == candidates.size) &&
                files.length() == candidates.size &&
                (0 until files.length()).map { file(files.getJSONObject(it)) }.toSet() == candidates &&
                terms.length() > 0 && (direct || (0 until terms.length()).any { terms.getString(it) == clue })
        } else {
            val output = JSONObject(comparison.evidence)
            val chosen = file(output.getJSONObject("return_file"))
            val checked = JSONObject(comparison.parameters.getValue("input_json"))
            val rule = checked.opt("selection")
            intent?.permitsReturn(chosen.path, checked) != false &&
                output.opt("return_eligible") == true && rule == output.opt("selection") &&
                (!output.has("phone_picked") || (checked.opt("offer_pick") == true &&
                    output.opt("phone_picked") == true && reviewedPick(output, chosen))) &&
                (rule != "latest_modified" || agreesWithSearch(output, chosen)) && chosen == file(input) &&
                candidates.none { it.id == chosen.id } && candidates.any { it.copy(id = chosen.id) == chosen }
        }
    }.getOrDefault(false)

    private fun reviewedPick(output: JSONObject, chosen: File): Boolean {
        if (output.opt("partial") != false || integer(output, "matched") < 2) return false
        val rows = output.getJSONArray("files")
        val picked = (0 until rows.length()).map { rows.getJSONObject(it) }
            .singleOrNull { it.has("candidate_id") } ?: return false
        val original = candidates.singleOrNull { it.id == picked.opt("checked_id") } ?: return false
        return picked.opt("status") == "matches_text" && picked.opt("candidate_id") == chosen.id &&
            original.copy(id = chosen.id) == chosen
    }

    private fun agreesWithSearch(output: JSONObject, chosen: File): Boolean {
        val rows = output.getJSONArray("files")
        val seen = mutableSetOf<String>()
        val matches = mutableMapOf<String, Long>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val id = row.getString("checked_id")
            if (!seen.add(id)) return false
            if (row.opt("status") != "matches_text") continue
            val time = integer(row, "modified_at")
            if (modified[id] != time) return false
            matches[id] = time
        }
        if (seen != modified.keys || seen.size != candidates.size) return false
        val latest = matches.values.maxOrNull() ?: return false
        val winners = matches.filterValues { it == latest }.keys
        if ((winners.size > 1) != (output.opt("phone_picked") == true)) return false
        return candidates.any { it.id in winners && it.copy(id = chosen.id) == chosen }
    }

    companion object {
        private val token = Regex("[a-f0-9]{32}")
        private val source = Regex("https://mail\\.google\\.com/mail/#all/[A-Za-z0-9_-]{1,96}")

        private fun integer(row: JSONObject, key: String): Long = when (val value = row.get(key)) {
            is Int -> value.toLong()
            is Long -> value
            else -> error("Invalid file count or size")
        }

        private fun file(row: JSONObject, root: String = row.getString("root")) =
            File(row.getString("candidate_id"), root, row.getString("relative_path"), integer(row, "size_bytes"))
                .also { require(token.matches(it.id) && it.path.isNotBlank() && it.size in 1L..16_777_216L) }

        fun parse(evidence: String, mail: Boolean, direct: Boolean = false): DesktopSourceSelection? = runCatching {
            val result = JSONObject(evidence)
            val root = result.getString("root")
            val files = result.getJSONArray("files")
            val clue = result.getJSONObject("filters").getString("query")
            require(root in AgentDesktopRemoteNativeTools.searchFolders && clue.isNotBlank() &&
                (!mail || source.matches(result.getString("mail_source"))) && result.opt("truncated") == false &&
                (!result.has("depth_limited") || result.opt("depth_limited") == false) &&
                integer(result, "unreadable") == 0L && (!result.has("omitted") || integer(result, "omitted") == 0L) &&
                files.length() in 1..4 && files.length().toLong() == integer(result, "count"))
            val rows = (0 until files.length()).map { file(files.getJSONObject(it), root) }
            require(rows.distinctBy { it.id }.size == rows.size)
            val times = rows.mapIndexedNotNull { i, row ->
                val data = files.getJSONObject(i)
                if (!data.has("modified_at")) null else
                    integer(data, "modified_at").takeIf { it > 0 }?.let { row.id to it }
            }.toMap()
            DesktopSourceSelection(clue, rows.toSet(), times, direct && !mail)
        }.getOrNull()
    }
}

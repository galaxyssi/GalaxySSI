package com.galaxyssi.chat

import android.content.Context
import org.json.JSONObject

/** Only the reviewed task can reuse a verified selection; a new search is not a content check. */
internal object DesktopDocumentComparison {
    private val candidate = Regex("[a-f0-9]{32}")
    private val digest = Regex("[a-f0-9]{64}")
    private val version = Regex("""(.+[ ._-])([vV]|[rR][eE][vV]|版本)([0-9]{1,8}(?:\.[0-9]{1,8}){0,3})(\.[a-zA-Z0-9]+)""")
    private val statuses = setOf("matches_text", "missing_terms", "conflict", "unavailable",
        "unsupported", "partial_text", "unreadable", "interrupted")
    private val extracted = setOf("matches_text", "missing_terms", "conflict", "partial_text")

    data class Proof(val permitted: Boolean, val sha256: String? = null, val description: String? = null,
                     val pickedGroup: String? = null)
    data class Match(val id: String, val index: Int, val sha256: String, val hits: List<Int>)
    data class Resolution(val matches: List<Match>, val chosen: Match?, val pickedGroup: String? = null)

    private fun scope(call: AgentNativeToolInvocation, desktop: String) =
        "compare:" + AgentNativeJsonCodec.sha256(listOf(desktop, call.context.conversationId, call.context.turnId))

    // Search IDs are single-use. A new selection supersedes earlier checks, even on decline.
    private fun batch(call: AgentNativeToolInvocation) = AgentNativeJsonCodec.sha256(call.input)

    private fun current(db: AgentEncryptedDatabase, scope: String): String? =
        JSONObject(db.readString(scope, "{}")).takeIf { it.optLong("expires") > System.currentTimeMillis() }
            ?.optString("batch")?.takeIf(digest::matches)

    fun isCurrent(context: Context, call: AgentNativeToolInvocation, desktop: String) =
        current(DesktopDocumentInbox.database(context), scope(call, desktop)) == batch(call)

    private fun identity(file: Map<*, *>) =
        AgentNativeJsonCodec.sha256(listOf(file["root"], file["relative_path"], file["size_bytes"]))

    private fun files(input: AgentNativeJsonObject) =
        (input["files"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()

    private fun terms(input: AgentNativeJsonObject, field: String) =
        (input[field] as? List<*>).orEmpty().filterIsInstance<String>()

    private fun ruleText(input: AgentNativeJsonObject) = when (input["selection"]) {
        "highest_version" -> R.string.desktop_compare_version
        "latest_modified" -> R.string.desktop_compare_modified
        else -> null
    }

    fun review(context: Context, call: AgentNativeToolInvocation, desktop: String): Boolean {
        val items = files(call.input)
        val required = terms(call.input, "required_terms")
        val excluded = terms(call.input, "excluded_terms")
        if (call.context.turnId.isBlank() || required.isEmpty() || items.size !in 1..4) return false
        val rule = ruleText(call.input)
        if ("selection" in call.input && rule == null) return false
        val ids = items.map { it["candidate_id"].toString() }
        if (!DesktopDocumentInbox.reserve(context, ids, scope(call, desktop) to batch(call))) return false
        val detail = buildString {
            appendLine(context.getString(R.string.desktop_compare_require, required.joinToString(" / ")))
            if (excluded.isNotEmpty()) appendLine(context.getString(R.string.desktop_compare_exclude, excluded.joinToString(" / ")))
            if (rule != null) appendLine(context.getString(rule))
            if (call.input["offer_pick"] == true) appendLine(context.getString(R.string.desktop_compare_pick_scope))
            items.forEachIndexed { index, file ->
                appendLine()
                append(index + 1).append(". ").append(file["root"]).append('/').appendLine(file["relative_path"])
                appendLine(AgentInputAttachment.humanSize((file["size_bytes"] as Number).toLong()))
            }
            appendLine()
            append(context.getString(R.string.desktop_compare_scope))
        }
        return AgentWindowReview.confirmRead(context, call, desktop, R.string.desktop_compare_title, detail,
            if (rule == null) R.string.desktop_compare_once else R.string.desktop_compare_apply)
    }

    private fun integer(value: Any?) = when (value) {
        is Int -> value
        is Long -> value.toInt().takeIf { it.toLong() == value }
        else -> null
    }

    fun matches(input: AgentNativeJsonObject, output: AgentNativeJsonObject): List<Match>? {
        val initial = files(input)
        val rows = files(output)
        if (initial.size !in 1..4 || rows.size != initial.size ||
            (output["files"] as? List<*>)?.size != rows.size ||
            integer(output["checked"]) != rows.size) return null
        val required = terms(input, "required_terms")
        val excluded = terms(input, "excluded_terms")
        val matches = mutableListOf<Match>()
        val ids = initial.map { (it["candidate_id"] as? String)?.takeIf(candidate::matches) ?: return null }.toMutableSet()
        if (required.isEmpty() || ids.size != initial.size) return null
        var incomplete = false
        rows.forEachIndexed { index, row ->
            val status = row["status"] as? String ?: return null
            if (status !in statuses || row["checked_id"] != initial[index]["candidate_id"]) return null
            if (status !in extracted) {
                if (row["candidate_id"] != null) return null
                incomplete = true
                return@forEachIndexed
            }
            val units = integer(row["units"]) ?: return null
            val hits = (row["required_hits"] as? List<*>)?.map { integer(it) ?: return null } ?: return null
            val reject = (row["excluded_hits"] as? List<*>)?.map { integer(it) ?: return null } ?: return null
            if (units !in 0..64 || hits.size != required.size || reject.size != excluded.size ||
                (hits + reject).any { it !in 0..units } || (status == "conflict") != reject.any { it > 0 } ||
                (status == "missing_terms" && (units == 0 || 0 !in hits)) ||
                (status == "matches_text" && 0 in hits)) return null
            if (status != "matches_text" || row["candidate_id"] == null) {
                if (row["candidate_id"] != null) return null
                if (status == "partial_text" || status == "matches_text") incomplete = true
                return@forEachIndexed
            }
            val fresh = row["candidate_id"] as? String ?: return null
            val sha = row["sha256"] as? String ?: return null
            if (!candidate.matches(fresh) || !ids.add(fresh) || !digest.matches(sha)) return null
            matches.add(Match(fresh, index, sha, hits))
        }
        if (integer(output["matched"]) != matches.size || output["partial"] != incomplete) return null
        if ("selection" in input) {
            if (ruleText(input) == null || output["selection"] != input["selection"]) return null
            val expected = if (incomplete) -1 else leaders(input, rows, matches).singleOrNull()?.index ?: -1
            if (integer(output["selected_index"]) != expected) return null
        } else if ("selection" in output || "selected_index" in output) return null
        return matches
    }

    // Recompute the winner from reviewed paths or Desktop's snapshot times; never accept an index alone.
    private fun leaders(input: AgentNativeJsonObject, rows: List<Map<*, *>>, matches: List<Match>): List<Match> {
        if ("selection" !in input) return matches
        val items = files(input)
        var family: List<Any?>? = null
        val ranks = matches.associate { match ->
            val item = items[match.index]
            val rank = when (input["selection"]) {
                "latest_modified" -> {
                    val stamp = when (val value = rows[match.index]["modified_at"]) {
                        is Int -> value.toLong()
                        is Long -> value
                        else -> return emptyList()
                    }
                    if (stamp <= 0L) return emptyList()
                    stamp.toString().padStart(19, '0')
                }
                "highest_version" -> {
                    val path = item["relative_path"] as? String ?: return emptyList()
                    val (prefix, marker, number, suffix) = version.matchEntire(path)?.destructured ?: return emptyList()
                    val current = listOf(item["root"], prefix, marker.lowercase(), suffix.lowercase())
                    if (family != null && family != current) return emptyList()
                    family = current
                    val parts = number.split('.')
                    (0..3).joinToString("") { parts.getOrElse(it) { "0" }.padStart(8, '0') }
                }
                else -> return emptyList()
            }
            match.index to rank
        }
        val top = ranks.values.maxOrNull() ?: return emptyList()
        return matches.filter { ranks[it.index] == top }
    }

    fun canReturn(output: AgentNativeJsonObject) = output["partial"] == false &&
        "selection" !in output && integer(output["matched"]) == 1

    // The callback returns a position in the local shortlist, never an index supplied by the model.
    fun resolve(input: AgentNativeJsonObject, output: AgentNativeJsonObject,
                pick: (List<Match>) -> Int = { -1 }): Resolution? {
        val matches = matches(input, output) ?: return null
        val winners = if (output["partial"] == false) leaders(input, files(output), matches) else emptyList()
        if ("pick_group" !in output) return Resolution(matches, winners.singleOrNull())
        val group = (output["pick_group"] as? String)?.takeIf(candidate::matches) ?: return null
        if (input["offer_pick"] != true || winners.size < 2 || matches.any { it.id == group } ||
            files(input).any { it["candidate_id"] == group }) return null
        val chosen = winners.getOrNull(pick(winners)) ?: return Resolution(matches, null)
        return Resolution(matches, chosen, group)
    }

    /** Keep the checked path and its replacement ID together even when earlier search history expires. */
    fun returnFile(input: AgentNativeJsonObject, output: AgentNativeJsonObject): AgentNativeJsonObject? =
        resolve(input, output)?.let { returnFile(input, it) }

    fun returnFile(input: AgentNativeJsonObject, resolution: Resolution): AgentNativeJsonObject? {
        val match = resolution.chosen ?: return null
        val file = files(input)[match.index]
        return mapOf("root" to file["root"], "relative_path" to file["relative_path"],
            "size_bytes" to file["size_bytes"], "candidate_id" to match.id)
    }

    fun remember(context: Context, call: AgentNativeToolInvocation, desktop: String, route: String,
                 task: String, output: AgentNativeJsonObject): Resolution? {
        if (!isCurrent(context, call, desktop)) return null
        val items = files(call.input)
        val terms = terms(call.input, "required_terms")
        val resolution = resolve(call.input, output) { choices ->
            if (!VoiceTaskRoute.owns(call.context.turnId) || !AgentTurnReceipt.allowDesktopDispatch(
                    context, call.context.conversationId, call.context.turnId, desktop, route,
                    AgentDesktopRemoteNativeTools.FILE_COMPARE)) return@resolve -1
            val rows = files(output)
            val labels = choices.map { match ->
                val file = items[match.index]
                val path = file["relative_path"] as? String ?: return@resolve -1
                if (path.any { it.category == CharCategory.FORMAT }) return@resolve -1
                val time = when (val stamp = rows[match.index]["modified_at"]) {
                    is Long -> stamp
                    is Int -> stamp.toLong()
                    else -> null
                }
                buildString {
                    append(file["root"]).append('/').appendLine(path)
                    append(AgentInputAttachment.humanSize((file["size_bytes"] as Number).toLong()))
                    if (time != null && time > 0L) {
                        val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time))
                        append(" · ").append(context.getString(R.string.desktop_compare_time, date))
                    }
                    append("\nSHA-256 · ").append(match.sha256.take(12))
                }
            }
            AgentWindowReview.chooseDocument(context, call, desktop, labels)
        } ?: return null
        call.checkpoint()
        if (!isCurrent(context, call, desktop)) return null
        val chosen = resolution.chosen ?: return resolution
        val saved = chosen.let { match ->
            val file = items[match.index]
            val unit = when (file["relative_path"].toString().substringAfterLast('.').lowercase()) {
                "pdf" -> R.string.desktop_compare_page
                "xlsx" -> R.string.desktop_compare_sheet
                "pptx" -> R.string.desktop_compare_slide
                else -> null
            }
            val summary = buildString {
                appendLine(context.getString(R.string.desktop_compare_result, resolution.matches.size, items.size))
                ruleText(call.input)?.let { appendLine(context.getString(it)) }
                if (resolution.pickedGroup != null) {
                    appendLine(context.getString(R.string.voice_step_by_phone))
                    append("SHA-256 · ").appendLine(match.sha256.take(12))
                }
                if (call.input["selection"] == "latest_modified") {
                    val time = (files(output)[match.index]["modified_at"] as Number).toLong()
                    val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time))
                    appendLine(context.getString(R.string.desktop_compare_time, date))
                }
                terms.forEachIndexed { index, term ->
                    append(term)
                    if (unit != null) append(" · ").append(context.getString(unit, match.hits[index]))
                    appendLine()
                }
            }.trimEnd()
            val row = JSONObject().put("scope", scope(call, desktop)).put("route", route).put("task", task)
                .put("batch", batch(call))
                .put("picked_group", resolution.pickedGroup)
                .put("identity", identity(file)).put("sha256", match.sha256).put("description", summary)
                .put("expires", System.currentTimeMillis() + 600_000L)
            "checked:" + match.id to row.toString()
        }
        DesktopDocumentInbox.database(context).mutateStrings(mapOf(saved))
        return resolution
    }

    fun proof(context: Context, call: AgentNativeToolInvocation, desktop: String, route: String, task: String): Proof {
        val db = DesktopDocumentInbox.database(context)
        val scope = scope(call, desktop)
        val key = "checked:" + call.input["candidate_id"]
        if (!db.contains(key)) return Proof(!db.contains(scope))
        val row = JSONObject(db.readString(key, "{}"))
        if (row.optLong("expires") <= System.currentTimeMillis() || row.optString("scope") != scope ||
            row.optString("batch") != current(db, scope) ||
            row.optString("route") != route || row.optString("task") != task ||
            row.optString("identity") != identity(call.input) || !digest.matches(row.optString("sha256"))) return Proof(false)
        val group = if (!row.has("picked_group")) null else {
            (row.opt("picked_group") as? String)?.takeIf(candidate::matches) ?: return Proof(false)
        }
        return Proof(true, row.getString("sha256"), row.getString("description"), group)
    }
}

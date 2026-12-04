package com.galaxyssi.chat

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

internal fun canonicalTeamLoopback(endpoint: String): URI? = runCatching { URI(endpoint) }.getOrNull()?.takeIf {
    it.scheme in setOf("http", "https") && it.host in setOf("127.0.0.1", "[::1]") &&
        it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null &&
        it.rawPath == "/v1/chat/completions" && (it.port == -1 || it.port in 1..65535) &&
        !it.rawAuthority.endsWith(':')
}

/** A successful plan may advertise a local decoder. Never share its capability with a second team run. */
internal class TeamWriterFormatSession {
    @Volatile private var confirmed: URI? = null

    fun observe(endpoint: String, responseUrl: String, server: String?) {
        confirmed = canonicalTeamLoopback(endpoint)?.takeIf {
            it == canonicalTeamLoopback(responseUrl) && server != null && llamaServer.matches(server.trim())
        }
    }

    fun format(system: String, endpoint: String, stage: String): JSONObject? {
        val known = confirmed ?: return null
        if (known != canonicalTeamLoopback(endpoint)) return null
        val audit = stage == "audit" && system == independentTextAuditSystem
        val recheck = stage == "recheck" && system == independentTextRecheckSystem
        val plain = (stage == "synthesis" && (system == synthesisSystem || system == independentTextWriterSystem)) ||
            (stage == "rewrite" && (system == rewriteSystem || system == independentTextRewriteSystem))
        val contrast = stage in setOf("synthesis", "rewrite") && system == contrastWriterSystem
        val member = stage in setOf("role", "role_retry") && system == independentTextMemberSystem
        val stock = stage in setOf("synthesis", "rewrite") && system == stockNoteWriterSystem
        if (!plain && !contrast && !audit && !recheck && !member && !stock) return null
        val text = JSONObject().put("type", "string")
        fun record(vararg fields: Pair<String, JSONObject>): JSONObject {
            val properties = JSONObject()
            fields.forEach { (name, value) -> properties.put(name, value) }
            return JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(fields.map { it.first })).put("additionalProperties", false)
        }
        fun format(name: String, schema: JSONObject) = JSONObject().put("type", "json_schema").put("json_schema",
            JSONObject().put("name", name).put("strict", true).put("schema", schema))
        if (stock) {
            val action = JSONObject().put("type","string").put("enum", JSONArray(listOf("confirm_receipt","inspect_unusable","recount_stock")))
            return format("team_stock_note", JSONObject().put("anyOf", JSONArray().put(record("next_check" to action))
                .put(record("objection" to text))))
        }
        if (member) {
            val terms = JSONObject().put("type", "array").put("maxItems", TEAM_SUM_TERMS)
                .put("items", JSONObject().put("type", "integer").put("minimum", -TEAM_SUM_MAGNITUDE).put("maximum", TEAM_SUM_MAGNITUDE))
            return format("team_member_report", record("finding" to text, "dissent" to JSONObject()
                .put("anyOf", JSONArray().put(JSONObject().put("type", "null")).put(text)), "sum_terms" to terms))
        }
        if (audit || recheck) {
            fun verdict(vararg options: String) = JSONObject().put("type", "string").put("enum", JSONArray(options.toList()))
            val reason = JSONObject().put("type", "string").put("minLength", 1)
            val shapes = JSONArray().put(record("verdict" to verdict("accept")))
                .put(record("verdict" to verdict("withhold"), "objection" to reason))
            if (audit) shapes.put(record("verdict" to verdict("request_changes"), "objection" to reason,
                "source_quote" to JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 240),
                "draft_quote" to JSONObject().put("type", "string").put("maxLength", 240)))
            return format("team_verdict", JSONObject().put("anyOf", shapes))
        }
        if (plain) return format("team_answer", record("answer" to text))
        val direction = JSONObject().put("type", "string").put("enum", JSONArray(listOf("higher", "lower")))
        val claim = record("purpose" to text, "input" to text, "input_direction" to direction,
            "readout" to text, "expected_direction" to direction, "alternative" to text, "gap" to text)
        val schema = if (stage == "rewrite") claim else
            JSONObject().put("anyOf", JSONArray().put(claim).put(record("answer" to text)))
        return format("team_prediction", schema)
    }

    private companion object {
        val llamaServer = Regex("""llama\.cpp(?:/[A-Za-z0-9._-]+)?""", RegexOption.IGNORE_CASE)
    }
}

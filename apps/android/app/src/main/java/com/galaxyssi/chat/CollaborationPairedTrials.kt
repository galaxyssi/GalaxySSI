package com.galaxyssi.chat

import java.math.BigDecimal
import org.json.JSONObject

/** Pair by registered repetition, never by arrival order. Only observed pairs enter the comparisons. */
internal class CollaborationPairedTrials(private val case: JSONObject) {
    private data class Path(val key: String, val fallback: Boolean)
    private val paths = mutableMapOf<Pair<String, Int>, Path>()
    private val caseKeys = mutableSetOf<Pair<String, String>>()
    private val suite = if (case.has(FIELD)) case.getJSONObject(FIELD).getString("test_suite_sha256") else null

    fun record(sample: JSONObject, key: Pair<String, Int>, value: BigDecimal) {
        if (suite == null) return
        require(value.compareTo(BigDecimal.ZERO) == 0 || value.compareTo(BigDecimal.ONE) == 0) {
            "Paired acceptance needs binary 0/1 tool results"
        }
        val item = sample.getString("case_key")
        require(item.isNotBlank() && caseKeys.add(key.first to item)) { "Missing or duplicate paired case key" }
        val tested = sample.getString("tested_sha256")
        val path = sample.getString("acceptance_path")
        require(sample.getString("test_suite_sha256") == suite && digest.matches(tested) &&
            path in setOf("direct", "fallback") && (tested == sample.getString("variant_sha256")) == (path == "direct")) {
            "Test suite, tested revision or acceptance path mismatch"
        }
        paths[key] = Path(item, path == "fallback")
    }

    fun summarize(values: Map<Pair<String, Int>, BigDecimal>): JSONObject {
        var improved = 0
        var worsened = 0
        var same = 0
        var baselineFallback = 0
        var candidateFallback = 0
        var directWins = 0
        var directLosses = 0
        val maximize = case.getString("direction") == "maximize"
        for ((key, before) in values) {
            if (key.first != "baseline") continue
            val other = "candidate" to key.second
            val after = values[other] ?: continue
            val difference = if (maximize) after.compareTo(before) else before.compareTo(after)
            when {
                difference > 0 -> improved++
                difference < 0 -> worsened++
                else -> same++
            }
            if (suite == null) continue
            val left = paths.getValue(key)
            val right = paths.getValue(other)
            require(left.key == right.key) { "Compared results refer to different paired cases" }
            if (left.fallback && before.signum() > 0) baselineFallback++
            if (right.fallback && after.signum() > 0) candidateFallback++
            val leftPassed = !left.fallback && before.signum() > 0
            val rightPassed = !right.fallback && after.signum() > 0
            if (leftPassed && !rightPassed) directLosses++
            if (!leftPassed && rightPassed) directWins++
        }
        val pairs = improved + worsened + same
        return JSONObject().put("paired", pairs).put("unknown", case.getInt("repetitions") - pairs)
            .put("improved", improved).put("worsened", worsened).put("unchanged", same).apply {
                if (suite != null) {
                    put("test_suite_sha256", suite)
                    put("baseline_fallback_passes", baselineFallback)
                    put("candidate_fallback_passes", candidateFallback)
                    put("direct_wins", directWins)
                    put("direct_losses", directLosses)
                }
            }
    }

    companion object {
        const val FIELD = "paired_acceptance"
        private val digest = Regex("[a-f0-9]{64}")
        fun validate(case: JSONObject) {
            if (case.has(FIELD)) require(case.getString("direction") == "maximize" &&
                digest.matches(case.getJSONObject(FIELD).getString("test_suite_sha256"))) {
                "Paired acceptance needs maximize and the fixed test suite SHA-256"
            }
        }
    }
}

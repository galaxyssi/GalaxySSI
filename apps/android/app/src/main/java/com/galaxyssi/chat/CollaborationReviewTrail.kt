package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Content-free host audit. A bound review records a version relationship, not proof of actual reading. */
internal class CollaborationReviewTrail {
    private val rows = JSONArray()

    fun bind(criterion: String, delivery: JSONObject, review: JSONObject, check: JSONObject): JSONObject {
        fun pointer(saved: JSONObject) = JSONObject().put("object_id", saved.getString("object_id"))
            .put("revision", saved.getInt("revision")).put("sha256", saved.getString("sha256"))
            .put("person_id", saved.getString("person_id")).put("kind", saved.getString("kind"))
        val row = JSONObject().put("criterion_id", criterion).put("delivery", pointer(delivery))
            .put("review", pointer(review)).put("selected_verdict", check.getString("verdict"))
            .put("criterion_checks_passed", false)
        rows.put(row)
        return row
    }

    fun encode(total: Int?) = JSONObject().put("version", 1)
        .put("expected_criteria", total ?: JSONObject.NULL).put("bound_reviews", rows).toString()
}

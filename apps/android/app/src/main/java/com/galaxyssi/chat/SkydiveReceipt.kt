package com.galaxyssi.chat

import org.json.JSONObject

internal object SkydiveReceipt {
    // Allow space for base64, Signal and envelope metadata before opaque padding.
    const val COMPACT_JPEG_BYTES = 27_000

    fun attachReference(compact: Boolean, view: JSONObject) = !compact || view.optBoolean("visual_only")

    // A successful tool is not necessarily a successful interaction. Keep the
    // original action separate from a recovery observation and never infer a tap
    // from cursor position, a new revision, or a changed screen.
    fun describe(action: String, result: JSONObject): String {
        val status = result.optString("status")
        val positionOnly = action == "move" || action == "highlight"
        if (positionOnly) result.put("dispatched", false).put("state_verified", false)
        val phase = when {
            positionOnly && result.optBoolean("ok") -> "positioned"
            action == "observe" || action == "verify" || action == "device" ->
                if (result.optBoolean("ok")) "observation" else "read_failed"
            result.optBoolean("ok") && result.opt("state_verified") == true -> "state_verified"
            result.opt("dispatched") == false -> "not_dispatched"
            result.opt("dispatched") == true -> "dispatched"
            result.optBoolean("ok") && status == "accepted_verify_foreground" -> "dispatched"
            else -> "unknown"
        }
        result.put("step_v1", JSONObject().put("action", action).put("phase", phase))
        return phase
    }

    // Never resend a gesture or a stale companion image. The original token is
    // consumed only once on Desktop even when the first publication did arrive.
    fun retry(result: JSONObject): JSONObject {
        if (result.has("jpeg") && result.optString("status") == "shared_once")
            return JSONObject().put("ok", false).put("error", "window_image_unavailable")
        if (result.optBoolean("visual_only"))
            return JSONObject().put("ok", false).put("error", "controls_timeout")
        val copy = JSONObject()
        for (key in result.keys()) {
            if (key !in setOf("live_frame_v1", "phone_queue_ms", "jpeg")) copy.put(key, result.get(key))
        }
        if (copy.optJSONObject("observation")?.optBoolean("visual_only") == true) {
            copy.remove("observation")
            copy.put("observation_error", "controls_timeout")
        }
        return copy
    }
}

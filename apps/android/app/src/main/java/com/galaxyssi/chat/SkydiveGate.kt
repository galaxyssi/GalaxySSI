package com.galaxyssi.chat

/** A revision is a single-use lease on a particular foreground screen, not an index into a future list. */
internal class SkydiveGate {
    private var serial = 0L
    private var revision = ""
    private val seen = HashSet<String>()
    private var busy = false

    fun begin(id: String, ageMs: Long, action: String, observed: String, hasTarget: Boolean = false): String? {
        if (!id.matches(Regex("[0-9a-f]{32}")) || seen.size >= 4096 || !seen.add(id)) return "duplicate_or_invalid"
        if (ageMs !in -5000L..10000L) return "expired"
        if (action == "stop") return null
        if (busy) return "busy"
        if (action == "back") return "observe_and_click_visible_back_control"
        if (action !in setOf("observe", "verify", "navigate", "scroll", "highlight", "input", "select", "click",
                "long_click", "device", "system", "ask") && action !in SkydiveGesture.actions)
            return "unsupported"
        val independent = action in setOf("verify", "device", "system", "ask") || (action == "observe" && !hasTarget)
        if (!independent && (revision.isEmpty() || revision != observed))
            return "observe_again"
        busy = true
        revision = ""
        return null
    }

    fun complete(): String {
        busy = false
        revision = (++serial).toString()
        return revision
    }

    fun invalidate() {
        busy = false
        revision = ""
    }
}

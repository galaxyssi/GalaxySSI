package com.galaxyssi.chat

/** Conservative Samsung adapter; other Clock apps remain unverified for model-driven inspection. */
internal object AgentTimerObservation {
    const val PACKAGE = "com.sec.android.app.clockpackage"
    data class Sample(val label: String, val remaining: Int, val paused: Boolean, val observedAt: Long)
    data class Timing(val elapsed: Int, val remaining: Int)

    // Count only active timer time, not wall-clock time spent paused or awaiting permission.
    fun verifiedTiming(a: Sample?, b: Sample?, duration: Int, minimumRemaining: Int): Timing? {
        if (a == null || b == null || a.remaining !in minimumRemaining..duration || b.remaining <= 0) return null
        if (!provesRunning(a, b, duration, minimumRemaining) && !provesPaused(a, b)) return null
        return Timing(duration - b.remaining, b.remaining)
    }

    private data class Row(val sample: Sample, val nodes: List<PhoneUiNode>)

    // Use the largest accessibility subtree exclusive to each name. Never pair a name with
    // a neighbouring timer's clock or with a global cancel button by screen order.
    private fun rows(frame: PhoneUiSnapshot): Map<String, Row>? {
        if (frame.packageName != PACKAGE || frame.truncated) return null
        val nodes = frame.nodes.filter { it.viewId.startsWith(PACKAGE + ":id/timer_") }
        val names = nodes.filter { it.viewId.endsWith(":id/timer_name_view") }
        if (names.any { it.text.isBlank() || it.textTruncated } ||
            names.distinctBy { it.text }.size != names.size ||
            nodes.count { it.viewId.endsWith(":id/timer_time_view") } != names.size) return null
        fun PhoneUiNode.isToggle() = enabled && (viewId.endsWith(":id/timer_pause_button") ||
            viewId.endsWith(":id/timer_resume_button"))
        if (nodes.count { it.isToggle() } != names.size) return null
        val result = mutableMapOf<String, Row>()
        for (name in names) {
            val row = if (names.size == 1) nodes else {
                var prefix = name.path.substringBeforeLast('/', "")
                if (prefix.isEmpty() || names.any { it !== name && it.path.startsWith(prefix + "/") }) return null
                while ('/' in prefix) {
                    val parent = prefix.substringBeforeLast('/')
                    if (names.any { it !== name && it.path.startsWith(parent + "/") }) break
                    prefix = parent
                }
                nodes.filter { it.path.startsWith(prefix + "/") }
            }
            val clock = row.singleOrNull { it.viewId.endsWith(":id/timer_time_view") } ?: return null
            val toggle = row.singleOrNull { it.isToggle() } ?: return null
            if (clock.textTruncated) return null
            val seconds = AgentDeviceIntent.seconds(clock.description.ifBlank { clock.text }) ?: return null
            result[name.text] = Row(Sample(name.text, seconds,
                toggle.viewId.endsWith(":id/timer_resume_button"), frame.observedAt), row)
        }
        return result
    }

    fun read(frame: PhoneUiSnapshot?, label: String): Sample? = frame?.let { rows(it)?.get(label)?.sample }

    fun provesRunning(a: Sample?, b: Sample?, duration: Int, minimumRemaining: Int = 0): Boolean = a != null && b != null &&
        a.label == b.label && !a.paused && !b.paused && b.observedAt > a.observedAt &&
        a.remaining in minimumRemaining..duration && b.remaining < a.remaining && b.remaining > 0 &&
        a.remaining - b.remaining <= (b.observedAt - a.observedAt) / 1000 + 2

    fun provesPaused(a: Sample?, b: Sample?): Boolean = a != null && b != null &&
        a.label == b.label && a.paused && b.paused && a.remaining == b.remaining &&
        b.observedAt - a.observedAt >= 1000

    fun provesRemoved(frame: PhoneUiSnapshot?, label: String, before: PhoneUiSnapshot? = null): Boolean {
        if (frame == null || frame.nodes.any { it.text == label }) return false
        val after = rows(frame) ?: return false
        if (before != null) {
            val prior = rows(before) ?: return false
            if (before.windowId != frame.windowId || label !in prior || prior.keys - label != after.keys) return false
            if (after.isNotEmpty() && (before.nodes.any { it.scrollable } || frame.nodes.any { it.scrollable }))
                return false
        } else if (after.isNotEmpty()) return false
        return after.isNotEmpty() || frame.nodes.any { it.viewId == PACKAGE + ":id/timer_start_button" }
    }

    fun control(frame: PhoneUiSnapshot, label: String, operation: String): PhoneUiNode? {
        val row = rows(frame)?.get(label) ?: return null
        val suffix = when (operation) {
            "pause" -> "timer_pause_button"
            "start", "resume" -> "timer_resume_button"
            "cancel", "replace" -> "timer_cancel_button"
            else -> return null
        }
        return row.nodes.singleOrNull { it.enabled && it.clickable && it.viewId.endsWith(":id/$suffix") }
    }
}

package com.galaxyssi.chat

/** Per-call, short-lived evidence. Admission never approves an operation or shares the draft. */
internal class VoiceTaskAdmission {
    enum class Decision { DIRECT, REVIEW, DUPLICATE }
    enum class DesktopBlock { NO_INPUT, EXPIRED, INCOMPLETE, SCOPE }

    private var spokenAt: Long? = null
    private var waitingSegment: String? = null
    private var waitingSince = 0L
    private var finalSpeech: String? = null
    private var desktopCaption: String? = null
    private var delegatedFromCaption = false
    private var spokenTimer: VoiceTimerIntent? = null
    private var timerControl: String? = null
    private var spokenClock: VoiceClockIntent? = null
    private var scheduledRequest: String? = null
    private val submitted = mutableSetOf<String>()

    // A clean local interval can retire a spent/expired turn, but it is not a
    // transcript. Do not discard a still-current caption across a natural pause.
    fun pendingInput(segment: String, now: Long): Boolean {
        if (segment.length !in 1..16 || !segment.all { it in '0'..'9' } || segment == waitingSegment) return false
        if (spokenAt?.let { now - it in 0L..SPEECH_WINDOW_MS } == true && submitted.isEmpty()) return false
        clear()
        waitingSince = now
        waitingSegment = segment
        return true
    }

    val waitingForCaption get() = waitingSegment != null

    // Only the matching near-end + ASR pair may release an already waiting proposal.
    fun spoken(now: Long, segment: String = ""): Boolean {
        val matches = if (waitingSegment != null) segment == waitingSegment && now - waitingSince in 0L..8_000L
            else spokenAt == null
        clear()
        spokenAt = now
        return matches
    }

    fun clear() {
        spokenAt = null
        waitingSegment = null
        finalSpeech = null
        desktopCaption = null
        delegatedFromCaption = false
        spokenTimer = null
        timerControl = null
        spokenClock = null
        scheduledRequest = null
        submitted.clear()
    }

    fun clockFinal(text: String) {
        if (spokenAt == null || finalSpeech != null) return
        finalSpeech = text
        desktopCaption = null
        scheduledRequest = VoiceDelegationLexicon.scheduleRequest(text)
        if (scheduledRequest != null) return
        spokenTimer = VoiceTimerIntent.parse("phone", text, false)
        timerControl = text.trim().takeIf { spokenTimer?.seconds != null && spokenTimer?.operation != "start" }
        spokenClock = VoiceClockIntent.parse("phone", text, false)
        if (spokenTimer == null && spokenClock == null) {
            // Only the phone operation needs local binding. Other clauses belong to Codex.
            spokenTimer = VoiceDelegationLexicon.independentTasks.split(text)
                .mapNotNull { VoiceTimerIntent.parse("phone", it, false) }
                .singleOrNull()?.takeIf { it.operation == "start" }
        }
    }

    private fun timerIdentity(timer: VoiceTimerIntent) = "timer:" + timer.operation + ":" + timer.seconds

    fun desktopCaption(text: String) {
        if (spokenAt == null || finalSpeech != null) return
        desktopCaption = text.takeIf { it.isNotBlank() && it.length <= 480 && it.none { c -> c.isISOControl() } }
    }

    // A plain proposal goes to the paired executor, not to any phone tool. An unmarked
    // native caption must never grant approval or silently change a project or schedule.
    fun ordinaryDesktop(item: VoiceProposal, now: Long) = finalSpeech == null && desktopBlock(item, now) == null

    // This is only the question, never authority to attach a reply. Don't let the model
    // smuggle excerpts into the question itself, or reuse an already delegated utterance.
    fun followupText(now: Long): String? {
        val at = spokenAt ?: return null
        if (now - at !in 0L..SPEECH_WINDOW_MS || submitted.isNotEmpty()) return null
        return (finalSpeech ?: desktopCaption)?.trim()?.takeIf {
            it.length in 1..480 && it.none { c -> c.isISOControl() || c in '\u2028'..'\u202e' || c in '\u2066'..'\u2069' } &&
                AgentObservationRedaction.redact(it) == it
        }
    }

    fun desktopBlock(item: VoiceProposal, now: Long): DesktopBlock? {
        val at = spokenAt ?: return DesktopBlock.NO_INPUT
        if (now - at !in 0L..SPEECH_WINDOW_MS) return DesktopBlock.EXPIRED
        if (item.target !in setOf("desktop", "agent") || item.needsDisplay || item.resultOf != null)
            return DesktopBlock.SCOPE
        if (!finalSpeech.isNullOrBlank()) return null
        val caption = desktopCaption ?: return DesktopBlock.INCOMPLETE
        for (value in listOf(caption, item.goal)) {
            // Ignore the transport phrase for review only. Send the original goal unchanged.
            val scope = VoiceDelegationLexicon.desktopReviewScope(value)
            if (VoiceDelegationLexicon.review.containsMatchIn(scope) ||
                VoiceDelegationLexicon.mentionsDraft.containsMatchIn(scope) ||
                VoiceDelegationLexicon.projectWork.containsMatchIn(scope) ||
                VoiceDelegationLexicon.scheduleRequest(scope) != null) return DesktopBlock.SCOPE
        }
        return null
    }

    // Use the caller's actual correction, never a rewritten replacement supplied by the realtime model.
    fun takeCorrection(now: Long): String? {
        val at = spokenAt ?: return null
        val text = finalSpeech?.trim() ?: return null
        if (submitted.isNotEmpty() || now - at !in 0L..15_000L || scheduledRequest != null ||
            spokenTimer != null || spokenClock != null || text.length !in 1..480 ||
            text.any { it.isISOControl() } || VoiceDelegationLexicon.review.containsMatchIn(text) ||
            VoiceDelegationLexicon.mentionsDraft.containsMatchIn(text) ||
            AgentObservationRedaction.redact(text) != text) return null
        clear()
        return text
    }

    // A spoken selector may be omitted in the model's shorthand. Restore it only for
    // the exact same control, never for a different duration, device or new request.
    fun bindTimerControl(item: VoiceProposal, now: Long): VoiceProposal {
        val original = timerControl ?: return item
        val at = spokenAt ?: return item
        if (now - at !in 0L..SPEECH_WINDOW_MS || item.resultOf != null || item.needsDisplay)
            return item
        val proposed = VoiceTimerIntent.parse(item.target, item.goal, false) ?: return item
        if (proposed.operation != spokenTimer?.operation || proposed.seconds != null) return item
        return item.copy(goal = original)
    }

    // A recurring command cannot become an immediate action if the proposal loses its time.
    // Only the original schedule can be reviewed; never carry it across speech events.
    fun schedule(item: VoiceProposal): String? = if (item.resultOf == null)
        scheduledRequest ?: VoiceDelegationLexicon.scheduleRequest(item.goal) else null

    fun decide(item: VoiceProposal, now: Long, hasDraft: Boolean, focused: Boolean): Decision {
        val at = spokenAt ?: return Decision.REVIEW
        if (schedule(item) != null) return Decision.REVIEW
        if (now - at !in 0L..SPEECH_WINDOW_MS || !focused || item.resultOf != null || item.needsDisplay ||
            item.target !in setOf("agent", "phone", "desktop")) return Decision.REVIEW
        val goal = item.goal.trim().replace(whitespace, " ")
        if (item.target != "phone") {
            if (desktopBlock(item, now) != null ||
                hasDraft && VoiceDelegationLexicon.mentionsDraft.containsMatchIn(goal))
                return Decision.REVIEW
            if (delegatedFromCaption || finalSpeech == null && submitted.isNotEmpty()) return Decision.DUPLICATE
            delegatedFromCaption = finalSpeech == null
            return if (submitted.add("desktop:" + goal.lowercase())) Decision.DIRECT else Decision.DUPLICATE
        }
        val timer = VoiceTimerIntent.parse(item.target, goal, false)
        if (spokenTimer != null && timer != spokenTimer) return Decision.REVIEW
        val clock = spokenClock
        if (clock != null && VoiceClockIntent.parse(item.target, goal, false, clock.created) != clock)
            return Decision.REVIEW
        val intent = goal
        if (VoiceDelegationLexicon.review.containsMatchIn(intent.replace(VoiceDelegationLexicon.toSelf, "")) ||
            hasDraft && VoiceDelegationLexicon.mentionsDraft.containsMatchIn(goal)) return Decision.REVIEW
        // Independent tasks in one utterance can be dispatched separately, not redeliveries.
        val identity = if (timer != null) {
            // Different phrasings of the same action share a single claim, not different tool IDs.
            if (spokenTimer != timer) return Decision.REVIEW
            timerIdentity(timer)
        } else if (clock != null) {
            // A single parsed utterance can authorize only one equivalent clock operation.
            "clock:" + clock.due
        } else if (VoiceClockIntent.parse(item.target, goal, false) != null) {
            return Decision.REVIEW
        } else if (item.target == "phone" && AgentDeviceIntent.isTimerRequest(goal)) {
            // A rejected countdown (including a repeated duration) is not a generic phone grant.
            return Decision.REVIEW
        } else intent.lowercase()
        return if (submitted.add(identity)) Decision.DIRECT else Decision.DUPLICATE
    }

    companion object {
        private const val SPEECH_WINDOW_MS = 45_000L
        private val whitespace = Regex("\\s+")
    }
}

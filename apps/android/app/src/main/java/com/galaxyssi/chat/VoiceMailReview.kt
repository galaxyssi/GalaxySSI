package com.galaxyssi.chat

import com.galaxyssi.chat.VoiceMailReview.Decision
import com.galaxyssi.chat.VoiceMailReview.Stage
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One live call, one waiting native invocation. Neither a model proposal nor a task receipt is a vote. */
internal class VoiceMailReview(
    turn: String,
    destination: InboxDestination,
    val scope: Scope,
    question: String,
    deadline: Long,
    phraseLanguage: String? = null,
    timing: Timing? = null
) : VoiceTurnQuestion(turn, destination, question, deadline, phraseLanguage, timing) {
    // One private, local observation per boundary. Only fixed names and relative milliseconds leave here.
    enum class Stage { SCOPED, SLOT, CALL, CLOCK_WAIT, QUEUED, SYNTHESIS, AUDIO_READY, PEER_WAIT, RESUMED,
        INTERRUPTED, PLAYED, LISTENING, ANSWER, RECHECKED }

    class Timing(private val now: () -> Long) {
        private val start = now()
        private val offsets = linkedMapOf<Stage, Long>()

        @Synchronized fun mark(stage: Stage) {
            if (stage !in offsets) offsets[stage] = (now() - start).coerceAtLeast(0L)
        }

        @Synchronized fun summary(): String = buildString {
            append("elapsed_ms=").append((now() - start).coerceAtLeast(0L))
            for ((stage, ms) in offsets) append(' ').append(stage.name).append("_ms=").append(ms)
        }
    }

    enum class Scope(val questionId: Int, val phraseId: Int, val answers: Set<String>) {
        PREVIEWS(R.string.voice_mail_previews, R.string.voice_mail_yes_previews,
            VoiceDelegationLexicon.mailPreviews),
        EXCERPTS(R.string.voice_mail_excerpts, R.string.voice_mail_yes_excerpts,
            VoiceDelegationLexicon.mailExcerpts),
        DOCUMENTS(R.string.voice_mail_documents, R.string.voice_mail_yes_documents,
            VoiceDelegationLexicon.mailDocuments)
    }

    enum class Decision(val message: Int) {
        REPLIED(R.string.voice_caller_replied),
        APPROVE(R.string.voice_mail_approved),
        DECLINE(R.string.voice_mail_declined),
        UNCLEAR(R.string.voice_mail_unclear),
        EXPIRED(R.string.voice_mail_expired),
        NOT_VISIBLE(R.string.voice_mail_not_visible),
        MIC_OFF(R.string.voice_mail_mic_off),
        OUTPUT_OFF(R.string.voice_mail_output_off),
        BUSY(R.string.voice_mail_busy),
        CALL_CHANGED(R.string.voice_mail_call_changed),
        TARGET_CHANGED(R.string.voice_mail_target_changed),
        READOUT_RESTRICTED(R.string.voice_mail_readout_restricted),
        NO_OFFLINE_VOICE(R.string.voice_mail_offline_voice),
        ANSWER_UNAVAILABLE(R.string.voice_mail_answer_unavailable),
        PLAYBACK_FAILED(R.string.voice_mail_playback_failed),
        UNAVAILABLE(R.string.voice_mail_unavailable)
    }

    // Only these fixed outcomes can travel back to the live voice agent. No addresses,
    // search terms, utterances or connector messages are part of a status receipt.
    enum class Issue(val wire: String, val message: Int) {
        DECLINED("mail_declined", R.string.voice_mail_declined),
        UNCLEAR("mail_unclear", R.string.voice_mail_unclear),
        EXPIRED("mail_expired", R.string.voice_mail_expired),
        PLAYBACK("mail_playback_failed", R.string.voice_mail_playback_failed),
        NO_OFFLINE_VOICE("mail_offline_voice_missing", R.string.voice_mail_offline_voice),
        ANSWER_UNAVAILABLE("mail_answer_unavailable", R.string.voice_mail_answer_unavailable),
        NOT_VISIBLE("mail_not_visible", R.string.voice_mail_not_visible),
        MIC_OFF("mail_mic_off", R.string.voice_mail_mic_off),
        OUTPUT_OFF("mail_output_off", R.string.voice_mail_output_off),
        BUSY("mail_busy", R.string.voice_mail_busy),
        CALL_CHANGED("mail_call_changed", R.string.voice_mail_call_changed),
        TARGET_CHANGED("mail_target_changed", R.string.voice_mail_target_changed),
        READOUT_RESTRICTED("mail_readout_restricted", R.string.voice_mail_readout_restricted),
        NO_DECISION("mail_no_decision", R.string.voice_mail_unavailable),
        LOGIN("mail_login_required", R.string.voice_mail_login),
        INTERACTION("mail_interaction_required", R.string.voice_mail_interaction),
        ACCOUNT("mail_account_mismatch", R.string.voice_mail_account_mismatch),
        CONNECTION("mail_connection_unverified", R.string.voice_mail_connection),
        TOOL("mail_tool_unavailable", R.string.voice_mail_tool_unavailable),
        FILTER("mail_scope_invalid", R.string.voice_mail_scope_invalid),
        PARTIAL("mail_scope_partial", R.string.voice_mail_scope_partial),
        NO_REFERENCE("mail_clue_missing", R.string.voice_mail_clue_missing),
        AMBIGUOUS("mail_clue_ambiguous", R.string.voice_mail_clue_ambiguous),
        LOOKUP_STOPPED("mail_lookup_stopped", R.string.voice_mail_lookup_stopped),
        READ("mail_read_unverified", R.string.voice_mail_read_unverified),
        REVIEW("mail_review_invalid", R.string.voice_mail_review_invalid);

        companion object {
            fun local(decision: Decision): Issue? = when (decision) {
                Decision.APPROVE -> null
                Decision.DECLINE -> DECLINED
                Decision.UNCLEAR -> UNCLEAR
                Decision.EXPIRED -> EXPIRED
                Decision.PLAYBACK_FAILED -> PLAYBACK
                Decision.NO_OFFLINE_VOICE -> NO_OFFLINE_VOICE
                Decision.ANSWER_UNAVAILABLE -> ANSWER_UNAVAILABLE
                Decision.NOT_VISIBLE -> NOT_VISIBLE
                Decision.MIC_OFF -> MIC_OFF
                Decision.OUTPUT_OFF -> OUTPUT_OFF
                Decision.BUSY -> BUSY
                Decision.CALL_CHANGED -> CALL_CHANGED
                Decision.TARGET_CHANGED -> TARGET_CHANGED
                Decision.READOUT_RESTRICTED -> READOUT_RESTRICTED
                Decision.UNAVAILABLE, Decision.REPLIED -> NO_DECISION
            }

            fun remote(code: String?): Issue? = when (code) {
                "mail_sign_in_required" -> LOGIN
                "mail_interaction_required" -> INTERACTION
                "mail_account_mismatch" -> ACCOUNT
                "mail_review_required" -> REVIEW
                "mail_range_invalid", "mail_address_invalid", "mail_filter_invalid", "mail_scope_required" -> FILTER
                "mail_scope_partial" -> PARTIAL
                "mail_clue_missing" -> NO_REFERENCE
                "mail_clue_ambiguous" -> AMBIGUOUS
                "mail_lookup_stopped", "mail_pair_changed" -> LOOKUP_STOPPED
                // Older Desktops also reported a declined interaction as "login required".
                "mail_login_required", "mail_apps_disabled", "mail_connector_unavailable", "mail_inventory_partial",
                "mail_session_unavailable", "mail_service_unavailable" -> CONNECTION
                "mail_response_invalid", "mail_identity_changed", "mail_read_unavailable", "mail_timeout",
                "mail_source_invalid", "mail_sender_invalid" -> READ
                else -> null
            }
        }
    }

    override fun interpret(text: String, words: String) =
        if (words in scope.answers) Decision.APPROVE else Decision.UNCLEAR

    companion object {
        const val ARM_TIMEOUT_MS = 4_000L
        const val NOT_APPROVED = "voice_mail_not_approved"
        fun stopsPlanning(turn: String, result: AgentActionResult?): Boolean =
            VoiceTaskRoute.owns(turn) && result?.success == false &&
                result.metadata["native_tool_error"].let { it == NOT_APPROVED || Issue.remote(it) != null } &&
                result.metadata["native_tool_id"] in setOf(AgentDesktopRemoteNativeTools.CONNECTED_INBOX,
                    AgentDesktopRemoteNativeTools.MAIL_DOCUMENTS)
    }
}

/** The nonce is armed only after local playback finishes. A factual reply is never an approval. */
internal sealed class VoiceTurnQuestion(
    val turn: String,
    val destination: InboxDestination,
    val question: String,
    val deadline: Long,
    val phraseLanguage: String? = null,
    val timing: VoiceMailReview.Timing? = null
) {
    protected abstract fun interpret(text: String, words: String): Decision
    protected open fun decline(words: String) = Decision.DECLINE
    val id = UUID.randomUUID().toString().replace("-", "")
    private val ready = CountDownLatch(1)
    @Volatile var result: Decision? = null
        private set
    private var playedAt: Long? = null
    private var listeningAt: Long? = null
    private var listeningUntil: Long? = null
    private var waitUntil: Long? = null

    // Called only from the native tool worker. Contention shares the foreground recovery budget.
    fun acquire(slot: AtomicBoolean, checkpoint: () -> Unit, now: () -> Long,
                pause: () -> Unit = { Thread.sleep(120) }): Boolean {
        var waiting = false
        while (result == null) {
            checkpoint()
            val time = now()
            if (result != null || expired(time) || waiting && !defer(Decision.BUSY, time)) return false
            if (slot.compareAndSet(false, true)) return true
            if (!defer(Decision.BUSY, time)) return false
            waiting = true
            pause()
        }
        return false
    }

    // Only wait before queuing the question. Never retry speech or reuse a previous response.
    @Synchronized fun defer(reason: Decision, now: Long): Boolean {
        if (result != null || playedAt != null || reason !in transient) return false
        val limit = waitUntil ?: minOf(deadline - 20_000L, now + 12_000L).also { waitUntil = it }
        return now < limit
    }

    @Synchronized fun played(now: Long): Boolean {
        if (result != null || playedAt != null || now >= deadline) return false
        playedAt = now
        timing?.mark(Stage.PLAYED)
        return true
    }

    @Synchronized fun listenerReady(now: Long) {
        val end = playedAt ?: return
        if (result != null || listeningAt != null) return
        if (now >= deadline) return finish(Decision.EXPIRED)
        if (now - end !in 0L until ARM_TIMEOUT_MS) return finish(Decision.ANSWER_UNAVAILABLE)
        timing?.mark(Stage.LISTENING)
        listeningAt = now
        listeningUntil = minOf(deadline, now + 20_000)
    }

    @Synchronized fun expired(now: Long) = now >= (listeningUntil ?: deadline)

    @Synchronized fun answer(nonce: String, text: String, now: Long) {
        val start = listeningAt ?: return
        if (nonce != id || result != null || now < start) return
        timing?.mark(Stage.ANSWER)
        val words = text.trim().trimEnd('。', '.', '！', '!').trim().lowercase()
            .replace(spacesBetweenHan, "")
        finish(when {
            expired(now) -> Decision.EXPIRED
            words in VoiceDelegationLexicon.refusals -> decline(words)
            else -> interpret(text.trim(), words)
        })
    }

    fun abort() = finish(Decision.UNAVAILABLE)

    fun abort(reason: Decision) {
        require(reason != Decision.APPROVE && reason != Decision.REPLIED)
        finish(reason)
    }

    @Synchronized private fun finish(decision: Decision) {
        if (result != null) return
        result = decision
        ready.countDown()
    }

    @Synchronized private fun checkDeadline(now: Long) {
        if (result != null) return
        if (expired(now)) return finish(Decision.EXPIRED)
        // The WebView callback and its watchdog share the UI thread. Bound the wait independently here.
        val end = playedAt ?: return
        if (listeningAt == null && now - end >= ARM_TIMEOUT_MS) finish(Decision.ANSWER_UNAVAILABLE)
    }

    fun await(checkpoint: () -> Unit, now: () -> Long): Decision {
        while (!ready.await(100, TimeUnit.MILLISECONDS)) {
            checkpoint()
            checkDeadline(now())
        }
        checkpoint()
        return checkNotNull(result)
    }

    companion object {
        private const val ARM_TIMEOUT_MS = VoiceMailReview.ARM_TIMEOUT_MS
        private val transient = setOf(Decision.NOT_VISIBLE, Decision.MIC_OFF, Decision.OUTPUT_OFF, Decision.BUSY)
        private val spacesBetweenHan = Regex("(?<=[\\u3400-\\u9fff])\\s+(?=[\\u3400-\\u9fff])")

    }
}

/** A fresh, locally heard choice after the prompt, never a selector supplied by the model. */
internal class VoiceExcerptQuestion(
    turn: String, destination: InboxDestination, question: String, deadline: Long,
    val item: VoiceProposal, val source: VoiceResultSelection
) : VoiceTurnQuestion(turn, destination, question, deadline) {
    val parent = requireNotNull(item.resultOf)
    var manual = false
        private set
    private var selected = emptyList<MeetingTranscript.Written>()

    override fun interpret(text: String, words: String): Decision {
        if (words in VoiceDelegationLexicon.manualExcerpt) {
            manual = true
            return Decision.REPLIED
        }
        selected = if (words in VoiceDelegationLexicon.wholeExcerpt) source.rows else {
            val number = VoiceDelegationLexicon.excerptNumber(words) ?: return Decision.UNCLEAR
            listOf(source.rows.getOrNull(number - 1) ?: return Decision.UNCLEAR)
        }
        return if (selected.isEmpty()) Decision.UNCLEAR else Decision.REPLIED
    }

    fun resolve(current: String?): String? =
        if (result == Decision.REPLIED && !manual) source.resolve(parent, current, selected) else null

}

internal class VoiceTaskClarification(
    turn: String, destination: InboxDestination, question: String, deadline: Long,
    val token: String, val requestId: String
) : VoiceTurnQuestion(turn, destination, question, deadline) {
    var reply: String? = null
        private set
    var withdraw: Boolean = false
        private set
    var closedByDesktop: Boolean = false
        private set

    fun closeFromDesktop() {
        closedByDesktop = true
        abort()
    }

    override fun decline(words: String): Decision {
        withdraw = words in VoiceDelegationLexicon.withdrawals
        return Decision.DECLINE
    }

    override fun interpret(text: String, words: String): Decision {
        if (words.isBlank() || text.length > 96 || text.any { it.isISOControl() } ||
            AgentObservationRedaction.redact(text) != text) return Decision.UNCLEAR
        reply = text
        return Decision.REPLIED
    }
}

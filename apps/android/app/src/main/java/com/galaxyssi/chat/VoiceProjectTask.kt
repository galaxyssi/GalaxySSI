package com.galaxyssi.chat

import android.content.Context
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Only compare the final spoken command with a proposal. Never execute a caption or model-supplied path. */
internal class VoiceProjectAdmission {
    private var spoken: Long? = null
    private var final: String? = null
    private var consumed = false
    private val separators = Regex("[\\s,.:!?，。？！：]+")

    fun reset(now: Long? = null) {
        spoken = now
        final = null
        consumed = false
    }

    fun finish(text: String) {
        if (spoken != null && final == null && text.length in 1..480) final = text.trim()
    }

    private fun coding(text: String) = VoiceDelegationLexicon.projectReference.containsMatchIn(text) &&
        VoiceDelegationLexicon.projectWork.containsMatchIn(text)

    fun applies(item: VoiceProposal) = item.resultOf == null && item.target != "phone" &&
        (coding(item.goal) || final?.let(::coding) == true)

    // A shortened proposal can arrive before ASR finishes. Missing final speech
    // cannot authorize a code action through a less restrictive executor.
    fun unsafeFallback(item: VoiceProposal) = item.resultOf == null && (
        item.target == "phone" && (coding(item.goal) || final?.let(::coding) == true) ||
            final == null && VoiceDelegationLexicon.projectWork.containsMatchIn(item.goal))

    val hasInput get() = spoken != null
    val awaitingFinal get() = final == null && !consumed

    fun take(item: VoiceProposal, now: Long): Boolean {
        val at = spoken ?: return false
        val text = final ?: return false
        if (consumed || now - at !in 0L..30_000L || !applies(item) || !coding(text) || item.needsDisplay) return false
        fun plain(value: String) = value.lowercase(Locale.ROOT).replace(separators, "")
        if (plain(text) != plain(item.goal) || listOf(text, item.goal).any {
            VoiceDelegationLexicon.scheduleRequest(it) != null ||
                VoiceDelegationLexicon.review.containsMatchIn(it) || VoiceDelegationLexicon.projectUnsafe.containsMatchIn(it) ||
                VoiceDelegationLexicon.mentionsDraft.containsMatchIn(it)
        }) return false
        consumed = true
        return true
    }
}

/** Per authenticated invocation. Broker redelivery must not keep an offline project alive. */
internal class VoiceProjectPulse {
    private var sequence = 0L
    private var legacyTime = 0.0
    private var stage = 0

    fun accept(payload: JSONObject): Boolean {
        val next = when (payload.opt("stage")) {
            "received" -> 1
            "project_waiting" -> 2
            "executing" -> 3
            else -> return false
        }
        if (next < stage) return false
        when (val pulse = payload.opt("project_pulse_v1")) {
            null -> {
                // Older Desktop versions timestamp each heartbeat in their own clock domain.
                if (sequence != 0L) return false
                val at = (payload.opt("time") as? Number)?.toDouble() ?: return false
                if (!at.isFinite() || at <= legacyTime) return false
                legacyTime = at
            }
            is Int, is Long -> {
                val n = (pulse as Number).toLong()
                if (n <= sequence) return false
                sequence = n
            }
            else -> return false
        }
        stage = next
        return true
    }
}

/** Separate from the model's tool catalog. A voice grant never becomes part of a planner prompt. */
internal object VoiceProjectTask {
    const val TOOL = "galaxyssi.desktop.codex.continue"
    const val PREFIX = "rtvoice-project-"
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<String, AgentNativeToolCancellationSource>()
    val listeners = CopyOnWriteArraySet<(String, String, Result) -> Unit>()
    data class Result(val text: String, val label: Int, val recovering: Boolean = false) {
        val answered get() = label == R.string.voice_task_reply
    }

    val recoveredErrors = mapOf(
        "project_record_failed" to R.string.voice_project_record_failed,
        "project_record_interrupted" to R.string.voice_project_record_interrupted
    )

    fun observedFailure(result: JSONObject): Int? {
        val error = result.optJSONObject("error") ?: return null
        val output = result.optJSONObject("output") ?: return null
        val verification = result.optJSONObject("verification") ?: return null
        val evidence = verification.optJSONObject("evidence") ?: return null
        if (result.opt("status") != "failed" || error.opt("retryable") != false ||
            output.length() != 1 || output.opt("proposal") !is String ||
            verification.opt("status") != "passed" || evidence.opt("matched_user_turn") != true ||
            evidence.opt("project_reconciled_v1") != true) return null
        return recoveredErrors[error.optString("code")]
    }

    fun scope(chat: String) = MessageDigest.getInstance("SHA-256").digest(chat.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

    internal fun workCounts(value: Any?): List<Int>? {
        val fields = listOf("patches", "commands_zero", "failed", "unverified")
        val size = when (value) {
            is Map<*, *> -> value.size
            is JSONObject -> value.length()
            else -> return null
        }
        if (size != fields.size) return null
        return fields.map { key ->
            val n = if (value is JSONObject) value.opt(key) else (value as Map<*, *>)[key]
            if (n !is Int && n !is Long) return null
            (n as Number).toLong().takeIf { it in 0L..9999L }?.toInt() ?: return null
        }.takeIf { it.sum() <= 9999 }
    }

    private fun formatReply(app: Context, body: String, truncated: Boolean, work: Any?, reconciled: Boolean): String {
        val reply = if (truncated) app.getString(R.string.voice_project_excerpt, body) else body
        val note = workCounts(work)?.let { counts ->
            if (counts.sum() == 0) app.getString(R.string.voice_project_no_steps)
            else app.getString(R.string.voice_project_steps, *counts.toTypedArray())
        }
        val origin = if (reconciled) app.getString(R.string.voice_project_reconciled) else null
        return listOfNotNull(reply, note, origin).joinToString("\n\n")
    }

    // Called after DesktopStepReceipt reconciled the call, request digest and return route.
    fun recordLate(app: Context, chat: String, turn: String, row: JSONObject, result: JSONObject): Boolean {
        val output = result.optJSONObject("output") ?: return false
        val verification = result.optJSONObject("verification") ?: return false
        val evidence = verification.optJSONObject("evidence") ?: return false
        val proposal = output.opt("proposal") as? String ?: return false
        if (!turn.startsWith(PREFIX) || result.optJSONObject("provenance")?.opt("tool_id") != TOOL ||
            row.opt("project_proposal_digest") != AgentNativeJsonCodec.sha256(proposal) ||
            verification.opt("status") != "passed" || evidence.opt("matched_user_turn") != true) return false
        val store = DesktopReceiptReconciler.owner(app, chat, turn) ?: return false
        val context = AppLanguage.wrap(app)
        val outcome = if (result.opt("status") == "failed") {
            val reason = observedFailure(result) ?: return false
            Result(context.getString(reason), R.string.agent_status_failed)
        } else {
            val body = output.opt("answer") as? String ?: return false
            if (result.opt("status") != "succeeded" || body.isBlank() || body.length > 16_000 ||
                output.opt("truncated") !is Boolean) return false
            Result(formatReply(context, body, output.optBoolean("truncated"), evidence.opt("project_work_v1"),
                evidence.opt("project_reconciled_v1") == true), R.string.voice_task_reply)
        }
        val key = if (outcome.answered) AgentFinalResponseIdentity.dedupeKey(turn) else "delivery-failed:$turn"
        if (!store.upsert(AgentTranscriptRole.ASSISTANT, outcome.text, key,
                conversationId = chat, turnId = turn, taskId = turn)) return false
        if (outcome.answered) runCatching { store.deleteByDedupeKey(chat, "delivery-failed:$turn") }
        refresh(chat)
        workers.launch(Dispatchers.Main) { listeners.forEach { it(chat, turn, outcome) } }
        return true
    }

    private fun refresh(chat: String) {
        AppForegroundTracker.singleAgentHost()?.requestAgentTranscriptWindowRefresh(chat)
    }

    fun stop(context: Context, chat: String, turn: String) {
        val app = context.applicationContext
        val source = running[turn]
        workers.launch {
            source?.cancel()
            // Registration disposal may race the last heartbeat timeout.
            AgentTurnReceipt.stopDetachedProject(app, chat, turn)
        }
    }

    // A lease is extended only by evidence from this invocation, never by a local polling timer.
    fun awaitReceipt(evidence: () -> Long, wait: (Long) -> Boolean, lookup: () -> Unit, clock: () -> Long): Boolean {
        val begin = clock()
        while (true) {
            val elapsed = clock() - maxOf(begin, evidence())
            if (elapsed >= 90_000L) return wait(0)
            if (wait(minOf(30_000L, 90_000L - elapsed))) return true
            if (clock() - maxOf(begin, evidence()) >= 30_000L) lookup()
        }
    }

    fun run(context: Context, store: AgentTranscriptStore, chat: String, turn: String, route: VoiceTaskRoute,
            item: VoiceProposal, ticket: String) {
        val app = AppLanguage.wrap(context.applicationContext)
        val cancel = AgentNativeToolCancellationSource()
        check(running.putIfAbsent(turn, cancel) == null)
        workers.launch {
            val unknown = Result(app.getString(R.string.voice_project_unknown), R.string.voice_desktop_unknown)
            val recorded = runCatching {
                store.append(AgentTranscriptRole.USER, item.goal, turn, conversationId = chat, turnId = turn, taskId = turn)
            }.getOrDefault(false)
            if (recorded) refresh(chat)
            val answer = try {
                if (!recorded) Result(app.getString(R.string.voice_project_blocked), R.string.agent_status_blocked)
                else execute(app, chat, turn, route, item, ticket, cancel.token)
            } catch (_: Exception) {
                unknown
            } finally {
                running.remove(turn, cancel)
            }
            val saved = recorded && runCatching {
                check(store.conversation(chat)?.let { VoicePriorTask.allowed(it) } == true)
                check(store.firstEntryForTurn(chat, turn)?.role == AgentTranscriptRole.USER)
                // An observation can arrive before the waiter writes its provisional notice.
                val key = if (answer.answered) AgentFinalResponseIdentity.dedupeKey(turn) else "delivery-failed:$turn"
                val written = if (answer.label == R.string.voice_desktop_unknown)
                    store.append(AgentTranscriptRole.ASSISTANT, answer.text, key,
                        conversationId = chat, turnId = turn, taskId = turn)
                else store.upsert(AgentTranscriptRole.ASSISTANT, answer.text, key,
                    conversationId = chat, turnId = turn, taskId = turn)
                if (!answer.answered && written && store.previewByKey(chat,
                        AgentFinalResponseIdentity.dedupeKey(turn))?.let { VoicePriorTask.validReply(it, chat, turn) } == true)
                    store.deleteByDedupeKey(chat, "delivery-failed:$turn")
                written
            }.getOrDefault(false)
            val outcome = if (answer.answered && !saved) unknown else answer
            if (outcome.label != R.string.voice_desktop_unknown) AgentTurnReceipt.voicePhase(app, chat, turn, when (outcome.label) {
                R.string.voice_task_reply -> AgentPhase.COMPLETED
                R.string.agent_status_blocked -> AgentPhase.BLOCKED
                else -> AgentPhase.FAILED
            })
            if (saved) refresh(chat)
            withContext(Dispatchers.Main) { listeners.forEach { it(chat, turn, outcome) } }
        }
    }

    private fun execute(app: Context, chat: String, turn: String, route: VoiceTaskRoute, item: VoiceProposal,
                        ticket: String, cancel: AgentNativeToolCancellationToken): Result {
        fun failure(message: Int, label: Int = R.string.agent_status_blocked) = Result(app.getString(message), label)
        if (cancel.isCancellationRequested || !VoiceTaskRoute.allowsPlanner(app, chat, turn, route.contact))
            return failure(R.string.voice_project_blocked)
        val disclosure = AgentDataDisclosureLedger.beginDesktopRequest(app, route.contact, item.goal,
            emptyList(), chat, turn, turn)
        if (!disclosure.allowed) return failure(R.string.voice_project_blocked)
        val descriptor = AgentNativeToolDescriptor(
            id = TOOL, version = AgentDesktopRemoteNativeTools.VERSION,
            title = "Linked Codex conversation", description = "One scoped follow-up in an existing project",
            location = AgentNativeToolLocation.DESKTOP, risk = AgentNativeToolRisk.HIGH,
            inputSchema = AgentNativeJsonSchema.objectSchema(additionalProperties = true),
            outputSchema = AgentNativeJsonSchema.objectSchema(additionalProperties = true),
            requiredConsents = listOf(AgentNativeConsentRequirement("galaxyssi.consent.desktop.project",
                "Linked project", "Single-use ticket for an existing conversation")),
            timeoutMillis = 60_000L, effect = AgentNativeToolEffect.MUTATION,
            idempotency = AgentNativeToolIdempotency.IDEMPOTENCY_KEY_REQUIRED)
        val request = AgentNativeToolInvocationContext(invocationId = UUID.randomUUID().toString(), turnId = turn,
            sessionId = chat, conversationId = chat, callerId = "galaxyssi.mobile.voice", idempotencyKey = turn,
            attributes = mapOf("task_id" to turn, "confirmation_id" to item.token))
        val args = mapOf("goal" to item.goal, "ticket" to ticket, "proposal" to item.token)
        val receipt = DesktopToolTransport.invoke(app, AgentNativeToolInvocation(descriptor, args, request,
            Long.MAX_VALUE, null, cancel, AgentNativeClock.SYSTEM, progressReporter = { _, _ -> }),
            disclosure = disclosure)
        val error = receipt.error
        if (error != null) return when (error.code) {
            "project_changed", "project_stale", "project_unavailable", "desktop_tool_unavailable" ->
                failure(R.string.voice_project_link_missing)
            "project_policy", "project_stopped", "dispatch_expired", "desktop_access_revoked" ->
                failure(R.string.voice_project_blocked)
            "project_checkpoint_unavailable" -> failure(R.string.voice_project_checkpoint_unavailable)
            "desktop_tool_busy" -> failure(R.string.voice_project_capacity)
            "project_incomplete" -> failure(R.string.voice_project_incomplete, R.string.agent_status_failed)
            in recoveredErrors -> failure(recoveredErrors.getValue(error.code), R.string.agent_status_failed)
            "desktop_tool_timeout", "project_receipt_pending" -> Result(app.getString(R.string.voice_project_unknown),
                R.string.voice_desktop_unknown, recovering = true)
            else -> failure(R.string.voice_project_unknown, R.string.voice_desktop_unknown)
        }
        val body = receipt.output["answer"] as? String
        val evidence = receipt.metadata["remote_verification_evidence"] as? Map<*, *>
        if (body.isNullOrBlank() || body.length > 16_000 || receipt.output["truncated"] !is Boolean ||
            receipt.output["proposal"] != item.token ||
            receipt.metadata["remote_verification_status"] != "passed" || evidence?.get("matched_user_turn") != true)
            return failure(R.string.voice_project_unknown, R.string.voice_desktop_unknown)
        return Result(formatReply(app, body, receipt.output["truncated"] == true, evidence["project_work_v1"],
            evidence["project_reconciled_v1"] == true), R.string.voice_task_reply)
    }
}

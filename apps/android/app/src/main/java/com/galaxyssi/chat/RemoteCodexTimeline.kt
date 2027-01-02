package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

internal const val DOT = "@dot"

internal object RemoteCodexPolling {
    const val ACTIVE_MS = 1000L
    const val SIDEBAR_MS = 4000L
    const val IDLE_MS = 8000L

    fun active(state: String) = when (state) {
        "sent", "received", "queued", "running", "input", "approval" -> true
        else -> false
    }

    fun historyDelay(busy: Boolean, state: String) =
        if (busy || active(state)) ACTIVE_MS else 2000L

    fun threads(visible: List<String>, full: Boolean, state: (String) -> String) =
        visible.distinct().filter { full || active(state(it)) }.take(24)
}

internal data class CodexEntry(val key: String, val role: String, val text: String)

internal enum class DraftMode(val wire: String) {
    PHONE("phone"), MERGE("merge"), SEPARATE("separate");

    fun applyTo(data: JSONObject): JSONObject =
        if (this == PHONE) data else data.put("draft_mode", wire)
}

// Compatibility with older Desktop versions which send the native envelope verbatim.
private fun publicCodexReply(text: String): String {
    val start = "<send_user_message_question_reply>"
    val end = "</send_user_message_question_reply>"
    val value = text.trim()
    if (!value.startsWith(start)) return text
    if (!value.endsWith(end)) return ""
    return runCatching {
        val replies = JSONArray(value.removePrefix(start).removeSuffix(end))
        (0 until replies.length()).mapNotNull { replies.optJSONObject(it)?.opt("answer") as? String }
            .filter { it.isNotBlank() }.joinToString("\n\n")
    }.getOrDefault("")
}

/** An outstanding mobile request must not hide a prompt on the owning computer. */
internal fun remoteCodexState(observed: String, phase: String?): String = when {
    observed == "input" || observed == "approval" -> observed
    phase == "sent" -> "sent"
    phase == "received" -> "received"
    phase == "queued" -> "queued"
    phase == "running" || phase == "stream" -> "running"
    else -> observed
}

internal class RemoteCodexTimeline {
    private var headRevision = ""
    private var missedReads = 0
    fun readFailed(): Boolean = ++missedReads >= 2 || revision.isEmpty()
    val retryDelay get() = if (missedReads == 1) 1500L else RemoteCodexPolling.IDLE_MS
    fun availableHint(empty: Boolean, pending: Boolean): String =
        if (empty && !pending && promptHint.isNotBlank()) promptHint else ""
    var promptHint = ""
        private set
    var items: List<CodexEntry> = emptyList()
        private set
    var revision = ""
        private set
    private var cursor = ""
    private var before = ""
    val hasOlder get() = cursor.isNotEmpty() || before.isNotEmpty()
    var busy = false
        private set
    var activeTurn = ""
        private set
    var state = ""
        private set

    private fun position(older: Boolean): JSONObject = JSONObject().apply {
        if (older) put("cursor", cursor).put("before", before)
        else put("revision", revision)
    }

    fun query(
        older: Boolean, wantHint: Boolean = true, turn: RemoteCodexTurn? = null
    ) = position(older).put("page_size", 30).apply {
        if (!older) {
            if (wantHint) put("prompt_hint", true)
            if (turn != null && turn.needsProof) put("verify_request", turn.request)
            if (headRevision.isNotEmpty()) put("head_rev", headRevision)
        }
    }

    var dotTarget = ""
        private set
    val canSendDot get() = dotTarget.isNotEmpty() && revision.isNotEmpty()
    var openingDot = false
        private set
    private var requestedDraft: Pair<String, DraftMode>? = null
    val requestedMode get() = requestedDraft?.second ?: DraftMode.PHONE
    val waitingToSendDot get() = requestedDraft != null

    // The tap belongs to this one explicit open, not a future poll or a new draft.
    fun awaitDot(draft: String, mode: DraftMode = DraftMode.PHONE) {
        if (!canSendDot && draft.isNotBlank()) requestedDraft = draft to mode
    }

    fun editDot(draft: String) {
        if (requestedDraft?.first != draft) requestedDraft = null
    }

    fun finishDotOpen(draft: String, previousRevision: String): Boolean {
        val requested = openingDot && requestedDraft?.first == draft
        requestedDraft = null
        openingDot = false
        return requested && canSendDot && (previousRevision.isEmpty() || previousRevision == revision)
    }

    var dotWindow = false
        private set
    var dotPartial = false
        private set
    private var dotParts: Array<JSONArray?>? = null
    private var partIdentity = emptyList<String>()
    var dotProgress = 0
        private set

    fun dotReadFailed() {
        requestedDraft = null
        openingDot = false
        promptHint = ""
        dotParts = null
    }

    fun dotQuery(older: Boolean, activate: Boolean = false, wantHint: Boolean = false) =
        position(older).put("activate", activate && !older).put("page_size", 30).apply {
            openingDot = activate && !older
            dotParts = null
            if (older && before.startsWith("row:")) put("revision", revision).put("pull", true)
            if (wantHint && !older) put("prompt_hint", true)
            if (dotTarget.isNotEmpty()) put("dot_target", dotTarget)
        }

    // A page may span several small Link packets. The Activity already checks
    // the request ID. Prepend only once, after all parts have arrived.
    fun dotPage(event: JSONObject): JSONObject? {
        if (dotTarget.isNotEmpty() && event.optString("dot_target") != dotTarget) return null
        if (!event.has("parts")) {
            if (dotParts != null || event.has("part")) return null
            return checkedPage(event)
        }
        val count = event.optInt("parts")
        val index = event.optInt("part", -1)
        val rev = event.optString("revision")
        if (count !in 2..512 || index !in 0 until count || rev.isBlank() || event.optBoolean("unchanged")) return null
        val identity = listOf("revision", "dot_target", "before", "dot_count", "dot_partial", "dot_window")
            .map { event.optString(it) }
        val pages = dotParts ?: arrayOfNulls<JSONArray>(count).also {
            dotParts = it
            partIdentity = identity
        }
        if (pages.size != count || partIdentity != identity || pages[index] != null) return null
        pages[index] = event.optJSONArray("items") ?: return null
        dotProgress++
        if (pages.any { it == null }) return null
        val joined = JSONArray()
        pages.filterNotNull().forEach { block ->
            for (i in 0 until block.length()) joined.put(block.optJSONObject(i) ?: return null)
        }
        return checkedPage(event.put("items", joined))?.also { dotParts = null }
    }

    private fun checkedPage(event: JSONObject): JSONObject? {
        if (event.optBoolean("unchanged")) return event.takeIf { revision.isNotEmpty() }
        val data = event.optJSONArray("items") ?: return null
        if (event.optString("revision").isBlank()) return null
        val counted = event.has("dot_count")
        if (counted && event.optInt("dot_count", -1) != data.length()) return null
        val keys = hashSetOf<String>()
        var row = ""
        var position = 0
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: return null
            val key = item.optString("key")
            if (key.isBlank() || !keys.add(key) || item.opt("text") !is String ||
                item.optString("role") !in setOf("user", "assistant", "dotTable")) return null
            if (counted) {
                val current = key.substringBefore(':')
                if (current != row) {
                    row = current
                    position = 0
                }
                if (row.length != 32 || key != "$row:$position") return null
                position++
            }
        }
        return event
    }

    fun dotMessage(prompt: String): JSONObject? {
        if (!canSendDot || prompt.isBlank() || prompt.length > 16000) return null
        return JSONObject().put("text", prompt).put("dot_target", dotTarget).put("reopen", true)
    }

    /** A Dot snapshot is not an append-only project thread. Never join two different snapshots. */
    fun mergeDot(event: JSONObject, older: Boolean): Boolean {
        val target = event.optString("dot_target")
        if (dotTarget.isNotEmpty() && target != dotTarget) return false
        if (!older && target.isNotBlank()) dotTarget = target
        if (event.optBoolean("unchanged")) {
            merge(event, older)
            return false
        }
        val next = event.getString("revision")
        if (older && revision != next) return false
        dotPartial = event.optBoolean("dot_partial") || (older && dotPartial)
        if (!older) {
            dotWindow = event.optBoolean("dot_window")
            if (!dotWindow) items = emptyList()
        }
        merge(event, older)
        return true
    }

    fun merge(event: JSONObject, older: Boolean) {
        missedReads = 0
        if (!older && (event.has("prompt_hint") || !event.optBoolean("unchanged"))) {
            promptHint = (event.opt("prompt_hint") as? String)?.takeIf { it.length <= 16000 }.orEmpty()
        }
        if (event.optBoolean("unchanged")) return
        val data = event.getJSONArray("items")
        // A single Dot message can cross transport blocks, even inside a
        // link or code fence. Join only adjacent blocks of the same native row.
        val window = event.optBoolean("dot_window")
        val page = mutableListOf<CodexEntry>()
        var i = 0
        while (i < data.length()) {
            val item = data.getJSONObject(i)
            val key = item.getString("key")
            val role = item.getString("role")
            var raw = item.getString("text")
            i++
            if (window && role != "dotTable" && key.indexOf(':') == 32) {
                val prefix = key.substring(0, 33)
                val joined = StringBuilder(raw)
                while (i < data.length()) {
                    val part = data.getJSONObject(i)
                    if (!part.getString("key").startsWith(prefix) || part.getString("role") != role) break
                    joined.append(part.getString("text"))
                    i++
                }
                raw = joined.toString()
            }
            val text = if (!window && role == "user") publicCodexReply(raw) else raw
            if (text.isNotEmpty() || raw.isEmpty()) page.add(CodexEntry(key, role, text))
        }
        if (!older) {
            revision = event.getString("revision")
            headRevision = event.optString("head_rev")
            busy = event.optBoolean("busy")
            activeTurn = if (busy) event.optString("active_turn") else ""
            state = event.optString("state")
        }
        // Keep previously fetched history only when the new page has a common anchor.
        val overlap = items.indexOfFirst { old -> page.any { it.key == old.key } }
        if (older || overlap <= 0) {
            cursor = event.optString("cursor")
            before = event.optString("before")
        }
        items = when {
            older -> (page + items).distinctBy { it.key }
            overlap > 0 -> items.take(overlap) + page
            else -> page
        }
    }
}

/** Keep the ongoing answer and each independent send receipt, including across NEW -> thread. */
internal class RemoteCodexTurns {
    private val requests = linkedMapOf<String, MutableList<RemoteCodexTurn>>()
    fun all(thread: String): List<RemoteCodexTurn> = requests[thread].orEmpty()
    fun parent(thread: String) = all(thread).firstOrNull { it.pending && !it.followup }
    operator fun get(thread: String) = parent(thread) ?: all(thread).firstOrNull { it.pending }
        ?: all(thread).lastOrNull()
    operator fun contains(thread: String) = thread in requests
    fun threadFor(id: String) = requests.entries.firstOrNull { (_, list) -> list.any { it.request == id } }?.key
    fun add(thread: String, turn: RemoteCodexTurn) {
        val list = requests.getOrPut(thread) { mutableListOf() }
        list.removeAll { !it.pending && !it.uncertain && it.phase != "steered" }
        list.add(turn)
    }
    fun move(from: String, to: String) {
        requests.remove(from)?.let { requests.getOrPut(to) { mutableListOf() }.addAll(it) }
    }
    fun remove(thread: String, turn: RemoteCodexTurn) {
        requests[thread]?.also {
            it.remove(turn)
            if (it.isEmpty()) requests.remove(thread)
        }
    }
    fun clear() = requests.clear()

    fun steering(thread: String, timeline: RemoteCodexTimeline): JSONObject? {
        if (thread == DOT) return null
        val parent = parent(thread)
        if (parent == null && !timeline.busy) return null
        return JSONObject().apply {
            if (parent != null) put("parent_request", parent.request)
            // A previous history page can still describe the preceding turn.
            val expected = parent?.turnId ?: timeline.activeTurn
            if (expected.isNotEmpty()) put("expected_turn", expected)
        }
    }
}

internal class RemoteCodexTurn(
    val request: String, val prompt: String, private val dotTarget: String = "", val followup: Boolean = false,
    private val mode: DraftMode = DraftMode.PHONE
) {
    fun matchesEditor(thread: String, target: String) = thread != DOT || (dotTarget.isNotEmpty() && dotTarget == target)
    fun draftKey(thread: String) = if (thread == DOT) DOT + dotTarget else thread

    var phase = "sent"
        private set
    var reply = ""
        private set
    private var version = 0
    var turnId = ""
        private set
    var progress = 0L
        private set
    var restoreDraft = false
        private set
    fun unsentDraft(existing: CharSequence?): String? =
        prompt.takeIf { restoreDraft && existing.isNullOrEmpty() }
    var failureCode: String? = null
        private set
    fun owns(item: CodexEntry): Boolean {
        if (turnId.isEmpty() || !item.key.startsWith("$turnId:")) return false
        if (!followup) return true
        if (item.role != "user") return false
        val actual = item.text.replace("\r\n", "\n").trimEnd()
        val phone = prompt.replace("\r\n", "\n").trimEnd()
        return if (mode == DraftMode.MERGE) actual.endsWith("\n\n" + phone) else actual == phone
    }
    val pending get() = phase !in setOf("done", "limits", "error", "unknown", "steered")
    val uncertain get() = phase == "unknown" || failureCode == "native_verify" || failureCode == "project_unconfirmed"
    val needsProof get() = !followup && turnId.isEmpty() && (pending || uncertain)

    // A successful read alone cannot clear a send error. Only a receipt for
    // this request or a previously confirmed turn can own a history row.
    fun reconcile(event: JSONObject, timeline: RemoteCodexTimeline): Boolean {
        if (needsProof && event.optString("verified_request") == request) {
            val id = event.opt("verified_turn") as? String
            if (!id.isNullOrBlank() && ':' !in id && timeline.items.any { it.role == "user" && it.key.startsWith("$id:") })
                turnId = id
        }
        return when {
            uncertain || phase == "steered" -> timeline.items.any { owns(it) && it.role == "user" }
            phase == "done" && !timeline.busy -> timeline.items.any { owns(it) && it.role == "assistant" }
            else -> false
        }
    }

    fun accept(event: JSONObject): Boolean {
        val op = event.optString("op")
        if (event.optString("request_id") != request || phase in setOf("done", "limits", "error", "steered")) return false
        val id = event.optString("turn_id")
        if (id.isNotEmpty() && turnId.isNotEmpty() && turnId != id) return false
        when (op) {
            "steered" -> if (id.isBlank()) return false
            "stream" -> {
                val next = event.optInt("version")
                if (next <= version) return false
                version = next
                reply = event.optString("text")
            }
            "done", "limits" -> reply = event.optString("text")
            "running" -> if (version > 0) return false
            "received" -> if (phase != "sent") return false
            "queued" -> if (phase !in setOf("sent", "received", "queued")) return false
            "error" -> {
                failureCode = event.optString("code")
                restoreDraft = id.isEmpty() && turnId.isEmpty() && failureCode !in setOf(
                    "project_unconfirmed", "project_incomplete", "project_interrupted", "native_verify"
                )
            }
            "unknown" -> Unit
            else -> return false
        }
        if (id.isNotEmpty()) turnId = id
        if (op != "error") failureCode = if (op == "unknown") "project_unconfirmed" else null
        progress++
        phase = op
        return true
    }
}

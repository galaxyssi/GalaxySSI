package com.galaxyssi.chat

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.Executors

/** Connect a delayed encrypted artifact to its review, even after the waiting process exits. */
internal object DesktopDocumentInbox {
    private val waiting = mutableSetOf<String>()
    private val worker by lazy { Executors.newSingleThreadExecutor() }
    private val candidate = Regex("[a-f0-9]{32}")
    fun database(context: Context) = AgentEncryptedDatabase(context, "desktop_document_inbox_v1")

    private fun consumed() = JSONObject().put("expires", System.currentTimeMillis() + 86_400_000L).toString()

    // Reserve before displaying the prompt. A decline, crash or parallel retry must not reopen it.
    @Synchronized fun reserve(context: Context, ids: List<String>, comparison: Pair<String, String>? = null): Boolean {
        if (ids.isEmpty() || ids.distinct().size != ids.size || ids.any { !candidate.matches(it) || it in waiting }) return false
        val db = database(context)
        if (ids.any(db::contains)) return false
        val claims = ids.associateWithTo(mutableMapOf()) { consumed() }
        comparison?.let { (scope, batch) ->
            claims[scope] = JSONObject(consumed()).put("batch", batch).toString()
        }
        db.mutateStrings(claims)
        return true
    }

    @Synchronized fun start(context: Context, call: AgentNativeToolInvocation, desktop: String, task: String,
                            route: String, fingerprint: String, expectedSha: String? = null,
                            invocationId: String = call.context.invocationId) {
        val id = call.input.getValue("candidate_id").toString()
        val chat = call.context.conversationId
        check(candidate.matches(id) && id !in waiting && chat.isNotBlank() && route.isNotBlank() && fingerprint.isNotBlank())
        val row = JSONObject().put("desktop", desktop).put("route", route).put("task", task)
            .put("peer_digest", AgentNativeJsonCodec.sha256(fingerprint))
            .put("chat", chat).put("turn", call.context.turnId)
            .put("invocation", invocationId)
            .put("checked_sha256", expectedSha.orEmpty())
            .put("name_hash", AgentNativeJsonCodec.sha256(call.input.getValue("relative_path").toString().substringAfterLast('/')))
            .put("size", (call.input.getValue("size_bytes") as Number).toLong())
            .put("expires", System.currentTimeMillis() + 86_400_000L)
        val db = database(context)
        check(db.contains(id))
        db.writeString(id, row.toString())
        waiting.add(id)
    }

    @Synchronized fun finish(context: Context, id: String, handled: Boolean) {
        if (!waiting.remove(id)) return
        val db = database(context)
        val row = JSONObject(db.readString(id, "{}"))
        if (handled && !VoiceTaskRoute.owns(row.optString("turn"))) db.writeString(id, consumed())
        else if (row.has("card")) resume(context, id)
    }

    fun selection(payload: JSONObject): String? {
        if (payload.optString("type") != "artifact_chunk") return null
        val path = payload.optString("artifact_uri").substringAfter("://", "").substringAfter('/', "")
        if (!path.startsWith("return/")) return null
        return path.removePrefix("return/").substringBefore('/').takeIf(candidate::matches)
    }

    private fun output(payload: JSONObject) = listOf(
        "artifact_id", "artifact_uri", "task_id", "name", "mime_type", "size_bytes", "sha256"
    ).associateWith { payload.opt(it) }

    /** Persist the manifest before ingestion. A crash after the final chunk must not orphan the file. */
    @Synchronized fun admit(context: Context, desktop: String, fingerprint: String, payload: JSONObject, id: String): Boolean {
        val db = database(context)
        val row = JSONObject(db.readString(id, "{}"))
        if (selection(payload) != id || payload.optBoolean("peer_chat") || !VoiceTaskRoute.samePeer(row, fingerprint) ||
            row.optString("desktop") != desktop || desktop.isBlank() ||
            row.optString("route") != payload.optString("client_route_id") ||
            row.optString("chat") != payload.optString("conversation_id") ||
            row.optString("task") != payload.optString("task_id") ||
            row.optString("task") != payload.optString("turn_id")) return false
        return pin(db, id, row, output(payload))
    }

    @Synchronized fun verified(context: Context, call: AgentNativeToolInvocation, task: String, desktop: String,
                               output: AgentNativeJsonObject): Boolean {
        val id = call.input.getValue("candidate_id").toString()
        val db = database(context)
        val row = JSONObject(db.readString(id, "{}"))
        return row.optString("chat") == call.context.conversationId && row.optString("turn") == call.context.turnId &&
            row.optString("task") == task && row.optString("desktop") == desktop && authorized(context, row) &&
            pin(db, id, row, output)
    }

    private fun authorized(context: Context, row: JSONObject): Boolean {
        val link = GalaxySSILinkProtocol.serverLink(context, row.getString("desktop"), row.getString("route"))
        return link != null && link.paired && link.fullDesktopExecutor && VoiceTaskRoute.samePeer(row, link.desktopFingerprint)
    }

    internal fun matches(row: JSONObject, id: String, output: AgentNativeJsonObject): Boolean {
        val name = output["name"] as? String ?: return false
        if (row.optLong("expires") <= System.currentTimeMillis() ||
            row.optString("checked_sha256").let { it.isNotEmpty() && it != output["sha256"] } ||
            row.optString("name_hash") != AgentNativeJsonCodec.sha256(name) ||
            (row.has("artifact") && row.opt("artifact") != output["artifact_id"])) return false
        val input = mapOf("candidate_id" to id, "relative_path" to name, "size_bytes" to row.optLong("size"))
        return DesktopDocumentReceipt.matches(input, row.optString("task"), output)
    }

    private fun pin(db: AgentEncryptedDatabase, id: String, row: JSONObject, output: AgentNativeJsonObject): Boolean {
        if (!matches(row, id, output)) return false
        if (row.has("artifact")) return true
        row.put("artifact", output.getValue("artifact_id"))
        row.put("card", AgentRichContentCodec.encode(listOf(DesktopDocumentReceipt.block(output))))
        db.writeString(id, row.toString())
        return true
    }

    @Synchronized fun stored(context: Context, id: String) {
        val row = JSONObject(database(context).readString(id, "{}"))
        if (row.has("card") && (id !in waiting || VoiceTaskRoute.owns(row.optString("turn")))) resume(context, id)
    }

    fun resume(context: Context, selected: String? = null) {
        val app = context.applicationContext
        worker.execute {
            val db = database(app)
            val ids = selected?.let { listOf(it) } ?: db.keys()
            ids.forEach { id -> runCatching { deliver(app, db, id) } }
        }
    }

    private fun deliver(context: Context, db: AgentEncryptedDatabase, id: String) {
        val row = synchronized(this) {
            val current = JSONObject(db.readString(id, "{}"))
            if (id in waiting && !VoiceTaskRoute.owns(current.optString("turn"))) return
            if (current.optLong("expires") <= System.currentTimeMillis()) {
                db.remove(id)
                return
            }
            current
        }
        val rich = row.optString("card").takeIf { it.isNotBlank() } ?: return
        val chat = row.getString("chat")
        val turn = row.getString("turn")
        val card = AgentRichContentCodec.decode(rich).single()
        val file = AgentDesktopArtifactStore.localFile(context, card) ?: return
        if (!AgentDesktopArtifactStore.verifyReturn(file, card) || !authorized(context, row)) return
        val transcript = AgentTranscriptStore(context)
        if (transcript.conversation(chat) == null || transcript.firstEntryForTurn(chat, turn) == null) {
            db.remove(id)
            return
        }
        val key = "desktop-return:$id"
        val task = row.getString("task")
        transcript.append(AgentTranscriptRole.ASSISTANT, context.getString(R.string.desktop_document_received),
            dedupeKey = key, conversationId = chat, turnId = turn, taskId = task, richOutputJson = rich)
        val saved = transcript.entryByKey(chat, key) ?: return
        if (saved.turnId != turn || saved.taskId != task || saved.role != AgentTranscriptRole.ASSISTANT ||
            saved.conversationId != chat || saved.sourceConversationId.isNotBlank()) return
        val local = AgentRichContentCodec.decode(saved.richOutputJson).singleOrNull() ?: return
        if (!DesktopDocumentReceipt.matchesSaved(card, local) ||
            LocalAttachmentUris.resolve(context, android.net.Uri.parse(local.uri))?.canonicalFile != file.canonicalFile) return
        if (VoiceTaskRoute.owns(turn)) {
            AgentTurnReceipt.desktopStep(context, chat, turn, row.optString("invocation"),
                AgentDesktopRemoteNativeTools.FILE_RETURN, DesktopStepReceipt.Event.STORED)
            VoiceDesktopProgress.stored(saved)
        }
        // Keep the scoped artifact digest until expiry so a lost transport ACK can be retried.
        synchronized(this) {
            row.put("artifact", card.metadata.getValue("artifact_id"))
            row.remove("card")
            db.writeString(id, row.toString())
        }
    }
}

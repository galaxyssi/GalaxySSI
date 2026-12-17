package com.galaxyssi.chat

import android.content.Context
import com.galaxyssi.chat.DesktopStepReceipt.Event
import org.json.JSONObject

/** Runs only on the receipt writer, ordered with cancellation, retirement and conversation deletion. */
internal object DesktopReceiptReconciler {
    fun scan(app: Context, db: AgentEncryptedDatabase): Long? {
        val keys = db.keysAfter(DesktopReceiptRecovery.PREFIX, "", 64)
        if (keys.isEmpty()) return null
        var next: Long? = null
        for (key in keys) {
            val wake = runCatching { checkOne(app, db, key) }.getOrNull() ?: continue
            next = minOf(wake, next ?: Long.MAX_VALUE)
        }
        return next
    }

    private fun checkOne(app: Context, db: AgentEncryptedDatabase, key: String): Long? {
        fun discard(): Long? { db.remove(key); return null }
        val ticket = DesktopReceiptRecovery.decode(key, db.readString(key, "")) ?: return discard()
        if (ticket.live) return null
        val prefix = AgentNativeJsonCodec.sha256(ticket.chat) + ":"
        if (db.contains(prefix + "deleted") || db.contains(prefix + "stop:" + ticket.callKey)) return discard()
        val rowKey = prefix + AgentNativeJsonCodec.sha256(ticket.turn)
        val row = JSONObject(db.readString(rowKey, "{}"))
        val route = row.optJSONObject("voice_route") ?: return discard()
        val desktop = route.optString("desktop")
        val channel = route.optString("route")
        val link = GalaxySSILinkProtocol.serverLink(app, desktop, channel) ?: return discard()
        if (!link.paired || !link.fullDesktopExecutor || link.routes.clientRouteId != channel ||
            link.desktopId != desktop) return discard()
        val peer = InboxDestination(desktop, channel, link.desktopFingerprint)
        val tool = ticket.pending(row, peer) ?: return discard()
        if (owner(app, ticket.chat, ticket.turn) == null) return discard()
        val now = System.currentTimeMillis()
        DesktopStepReceipt.markRecovering(row, ticket.callKey)
        if (ticket.expired(now)) {
            DesktopStepReceipt.add(row, ticket.callKey, tool, Event.UNKNOWN, now)
            db.mutateStrings(mapOf(rowKey to row.toString()), listOf(key))
            report(app, ticket.chat, ticket.turn, row, ticket.callKey)
            return null
        }
        val (reserved, query) = ticket.probe(now) ?: return ticket.next
        if (!GalaxySSIMqttClient.isDesktopControlReady(link) ||
            !DesktopToolCapabilityStore.canRecover(app, link, tool)) return ticket.expires
        // Charge attempts before publish, even if a second process death races the network.
        db.mutateStrings(mapOf(rowKey to row.toString(), key to reserved.encode()))
        runCatching {
            GalaxySSIMqttClient.publishDesktopControlPayload(desktop, query, durable = false,
                clientRouteId = channel, transient = true)
        }
        return reserved.next
    }

    internal fun owner(app: Context, chat: String, turn: String): AgentTranscriptStore? {
        val workspace = AgentTaskRuntime.supervisor(app).findWorkspace(turn)
        if (workspace != null && (workspace.cancellationRequested || workspace.conversationId != chat ||
                workspace.status == AgentWorkspaceStatus.CANCELLED || workspace.status == AgentWorkspaceStatus.COMPLETED))
            return null
        val store = AgentTranscriptStore(app)
        val conversation = store.conversation(chat) ?: return null
        if (conversation.id != chat || !VoicePriorTask.allowed(conversation)) return null
        val request = store.firstEntryForTurn(chat, turn) ?: return null
        if (request.turnId != turn || request.taskId != turn || request.conversationId != chat ||
            request.role != AgentTranscriptRole.USER || request.sourceConversationId.isNotBlank() ||
            request.collaborationJson.isNotBlank()) return null
        val answer = store.previewByKey(chat, AgentFinalResponseIdentity.dedupeKey(turn))
        return if (answer != null && VoicePriorTask.validReply(answer, chat, turn)) null else store
    }

    fun report(app: Context, chat: String, turn: String, row: JSONObject, callKey: String) {
        val label = DesktopStepReceipt.recoveryLabel(row, callKey) ?: return
        val store = owner(app, chat, turn) ?: return
        val context = AppLanguage.wrap(app)
        store.upsert(AgentTranscriptRole.PROCESS, context.getString(R.string.voice_desktop_recheck,
            context.getString(label)), "desktop-recheck:$callKey", conversationId = chat, turnId = turn, taskId = turn)
        VoiceDesktopProgress.notify(chat, turn, label)
    }
}

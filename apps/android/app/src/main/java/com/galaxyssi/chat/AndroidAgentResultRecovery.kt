package com.galaxyssi.chat

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

internal object AndroidAgentResultRecovery {
    private val client = AgentResultRecoveryClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AgentRecoveryTransferRegistry()
    private val transfers = Semaphore(2)

    fun dispatchAuthenticatedRead(context: Context, payload: JSONObject, desktop: String): Boolean {
        when (payload.optString("type")) {
            "codex_remote_event" -> RemoteCodexLink.receive(context, desktop, payload)
            "codex_voice_event" -> CodexVoiceLink.receive(context, desktop, payload)
            "agent_task_result_receipt_confirmed" -> AndroidAgentResultReceipts.receive(context, payload, desktop)
            "agent_task_result_page" -> receive(context, payload, desktop)
            "agent_task_recovery_result" -> AndroidAgentRemoteRecovery.receive(context, payload, desktop)
            "agent_task_evidence" -> AndroidCollaborationRemoteEvidence.receive(context, payload, desktop)
            "collaboration_recall_request" -> AndroidCollaborationRemoteRecall.receive(context, payload, desktop)
            "collaboration_publish_request" -> AndroidCollaborationRemoteMilestone.receive(context, payload, desktop)
            CollaborationSavedToolTest.REQUEST -> AndroidCollaborationSavedToolTest.receive(context, payload, desktop)
            else -> return false
        }
        return true
    }

    fun receive(context: Context, payload: JSONObject, desktopId: String) {
        if (paired(context, desktopId, payload)) client.receive(payload, desktopId)
    }

    fun request(context: Context, desktopId: String, fields: JSONObject, firstPage: JSONObject? = null) {
        val app = context.applicationContext
        val generation = AgentRemoteOutcomeCodec.version(fields)?.generation ?: return
        val key = listOf(desktopId) + AgentResultRecoveryClient.identity(fields)
        if (key.any { it.isBlank() || it.length > 200 }) return
        val lease = active.begin(key, generation) ?: return
        scope.launch {
            try {
                transfers.withPermit {
                    val payload = AgentResultPageDatabase(app).use { pages ->
                        client.fetch(desktopId, fields, checkpoint = pages.checkpoint(desktopId, fields),
                            timing = com.galaxyssi.chat.metrics.AgentLatencyTelemetry.recovery(app),
                            firstPage = firstPage,
                            stillPending = { eligible(app, desktopId, fields) },
                            publish = { publish(app, desktopId, it) })
                    } ?: return@withPermit
                    if (!eligible(app, desktopId, fields)) return@withPermit
                    val response = AgentRemoteOutcomeCodec.decode(payload, AgentRemoteOutcomeCodec.content(app, payload),
                        CodexStyleResponsePolicy.filterAssistantRichOutput(AgentRichContentCodec.fromEnvelope(payload)))
                        ?: return@withPermit
                    captureEvidence(app, payload, desktopId)
                    // The bus commits to the encrypted inbox before notifying the UI.
                    com.galaxyssi.chat.metrics.AgentLatencyTelemetry.recovery(app)
                        .begin(fields.optString("task_id"), "publish").use { span ->
                            publishResult(app, payload, response)
                            // Return value means consumer handling, not whether persistence succeeded.
                            span.outcome = "completed"
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("GalaxySSIRecovery", "Final reply recovery deferred: ${error.javaClass.simpleName}")
            }
        }.invokeOnCompletion {
            if (active.finish(lease)) {
                runCatching { AndroidAgentRecoveryWake.request(app) }.onFailure { error ->
                    Log.w("GalaxySSIRecovery", "Deferred recovery wake failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    internal fun deferAutomaticDiscovery(context: Context, desktop: String, fields: JSONObject): Boolean =
        active.deferDiscovery(listOf(desktop) + AgentResultRecoveryClient.identity(fields)) { generation ->
            eligible(context, desktop, JSONObject(fields.toString()).put("execution_generation", generation))
        }

    fun publishResult(context: Context, payload: JSONObject, response: AgentConnectorResponse): Boolean {
        AgentResearchTraceStore.receiveAuthenticated(context, payload)
        val digest = payload.optJSONObject("result_recovery")?.optString("sha256").orEmpty()
        val receipt = if (Regex("[a-f0-9]{64}").matches(digest)) {
            val desktop = AppStore.contactById(context, payload.optString("contact_id"))?.optString("desktop_id").orEmpty()
            AgentResultReceipt.from(payload, desktop)?.takeIf { it.matches(response) && paired(context, desktop, payload) }
        } else null
        val consumed = AgentConnectorResponseBus.publishWithReceipt(context, response, receipt)
        if (receipt != null) AndroidAgentResultReceipts.request(context)
        return consumed
    }

    /** Called on the authenticated transport worker, before any Activity can acknowledge its envelope. */
    internal fun persistAuthenticatedFinal(context: Context, payload: JSONObject, authenticatedDesktop: String = "") {
        require(payload.optString("type") == "text" && !payload.optBoolean("peer_chat") &&
            AgentTaskIdentityStore.matchesRegistered(context, payload))
        val response = requireNotNull(AgentRemoteOutcomeCodec.decode(payload,
            AgentRemoteOutcomeCodec.content(context, payload),
            CodexStyleResponsePolicy.filterAssistantRichOutput(AgentRichContentCodec.fromEnvelope(payload))))
        captureEvidence(context, payload, authenticatedDesktop)
        val consumed = publishResult(context, payload, response)
        check(consumed || AgentConnectorResponseStore.wasRecorded(context, response)) {
            "Final Agent reply is not durable; keep the transport envelope for replay"
        }
    }

    /** Failure events are sufficient to settle a request even if its separate final reply is lost. */
    internal fun persistAuthenticatedFailure(context: Context, payload: JSONObject) {
        require(AgentTaskIdentityStore.matchesRegistered(context, payload))
        val response = AgentRemoteOutcomeCodec.terminalFailureEvent(payload,
            AgentRemoteOutcomeCodec.content(context, payload)) ?: return
        val consumed = AgentConnectorResponseBus.publish(context, response)
        check(consumed || AgentConnectorResponseStore.wasRecorded(context, response)) {
            "Terminal Agent event is not durable; keep the transport envelope for replay"
        }
    }

    private fun captureEvidence(context: Context, payload: JSONObject, desktop: String) {
        runCatching { AndroidCollaborationRemoteEvidence.capture(context, payload, desktop) }.onFailure {
            // The completed model response must remain deliverable even if a separate evidence store fails.
            Log.w("GalaxySSIEvidence", "Evidence intent was not saved: ${it.javaClass.simpleName}")
        }
    }

    fun acknowledge(context: Context, payload: JSONObject, response: AgentConnectorResponse) {
        val digest = payload.optJSONObject("result_recovery")?.optString("sha256") ?: return
        if (!Regex("[a-f0-9]{64}").matches(digest)) return
        if (response.executionGeneration > 0) AndroidAgentResultReceipts.request(context)
    }

    internal fun eligible(context: Context, desktop: String, fields: JSONObject): Boolean {
        if (!paired(context, desktop, fields) || GalaxySSITransportPrivacyPolicy.isLocalOnly(fields)) return false
        val source = fields.optString("source_message_id").toLongOrNull() ?: return false
        if (AgentTerminalDeliveryStore.isTerminal(context, source)) return false
        val ordinary = AgentPendingDeliveryStore.find(context, source, fields.optString("contact_id"))
        val pending = ordinary ?: EncryptedAgentManagedResponseLedger(context).pendingRecoveryDelivery(
            source, fields.optString("contact_id"), fields.optString("conversation_id"),
            fields.optString("turn_id"), fields.optString("task_id")) ?: return false
        if (!AgentTaskIdentityStore.matchesRegistered(context, fields)) return false
        val observation = AgentRemoteOutcomeCodec.observation(fields) ?: return false
        // Discovery has no generation yet. Only a verified observation pins a body transfer.
        if (fields.has("execution_generation") &&
            !AgentConnectorResponseStore.isCurrentExecution(context, observation)) return false
        if (pending.sourceMessageId != source || pending.contactId != fields.optString("contact_id") ||
            pending.conversationId != fields.optString("conversation_id") || pending.turnId != fields.optString("turn_id") ||
            (pending.taskId != fields.optString("task_id") && pending.taskId != pending.turnId) ||
            pending.recoverySuccessorSourceMessageId > 0) return false
        val currentGeneration = !fields.has("execution_generation")
        if (AgentPendingDeliveryStore.isSuperseded(context, source, pending.conversationId, pending.turnId)) return false
        if (VoiceTaskRoute.isDirect(pending.turnId) &&
            !VoiceTaskRoute.allowsPlanner(context, pending.conversationId, pending.turnId, pending.contactId)) return false
        if (!AgentConnectorResponseStore.receivedExecution(context, observation, currentGeneration) &&
            (ordinary == null || !AgentConnectorResponseStore.containsTurn(context, pending.conversationId, pending.turnId))) return true
        // A transport receipt or sibling reply isn't the missing child's supervisor result,
        // even if its source is registered in both the ordinary and managed journals.
        val wire = AgentPendingDelivery(source, pending.conversationId, pending.turnId, fields.getString("task_id"), pending.contactId)
        return AgentTeamReplyRecovery.awaitsResult(context, wire)
    }

    private fun paired(context: Context, desktop: String, payload: JSONObject): Boolean {
        val link = GalaxySSILinkProtocol.serverLink(context, desktop) ?: return false
        return link.paired && link.routes.clientRouteId == payload.optString("client_route_id")
    }

    private fun publish(context: Context, desktop: String, payload: JSONObject): Boolean {
        if (!paired(context, desktop, payload)) return false
        val contact = payload.optString("contact_id")
        return GalaxySSIMqttClient.publishJsonForTransport(payload,
            GalaxySSIMqttClient.outgoingTopicFor(contact), contact)
    }

}

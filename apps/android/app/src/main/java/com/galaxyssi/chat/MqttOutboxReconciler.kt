package com.galaxyssi.chat

import android.content.Context
import android.util.Log
import java.util.concurrent.Executor

/** Reconcile prior delivery outcomes before consuming another transport slot. */
internal class MqttOutboxReconciler(
    private val attachmentTransferExecutor: Executor,
    private val listeners: Iterable<GalaxySSIMqttClient.Listener>
) {
    private companion object { const val TAG = "GalaxySSILink" }

    fun exhausted(context: Context, exhausted: GalaxySSILinkDeliveryStore.ExhaustedMessage) {
        if (exhausted.attachmentTransferId.isNotEmpty()) {
            AgentUploadMeter.failed(exhausted.attachmentTransferId)
            attachmentTransferExecutor.execute {
                AgentOutboundAttachmentTransferStore.find(context, exhausted.attachmentTransferId)?.let {
                    AgentFileReceipt.update(context, it, if (exhausted.awaitingFileRetry) "failed" else "closed")
                }
            }
            if (exhausted.awaitingFileRetry) return
        }
        if (exhausted.recovering) {
            Log.w(TAG, "Agent delivery confirmation pending source=${exhausted.clientSourceMessageId} message=${exhausted.messageId}; original request retained")
            AndroidAgentRecoveryWake.request(context)
            return
        }
        if (AgentConnectorResponseStore.hasReceivedDelivery(context, exhausted.clientSourceMessageId, exhausted.contactId)) {
            Log.i(TAG, "Ignored late transport failure for received Agent request source=${exhausted.clientSourceMessageId}")
            return
        }
        if (exhausted.attachmentTransferId.isBlank() && AgentDeliveryRetryPolicy.awaitOriginal(
                context, exhausted.clientSourceMessageId, exhausted.contactId)) return
        Log.e(
            TAG,
            "MQTT delivery exhausted message=${exhausted.messageId} " +
                "contact=${exhausted.contactId} attempts=${exhausted.attempts}"
        )
        listeners.forEach { listener ->
            listener.onDeliveryFailed(
                exhausted.clientSourceMessageId,
                exhausted.contactId,
                if (exhausted.attachmentTransferId.isBlank()) {
                    "delivery_retry_exhausted"
                } else {
                    "attachment_delivery_retry_exhausted"
                }
            )
        }
    }

    fun resolved(context: Context, pending: GalaxySSILinkDeliveryStore.PendingMessage): Boolean {
        val permanentRejection =
            GalaxySSIMqttWireChunking.permanentRejectionReason(pending.wirePayload)
        if (permanentRejection != null) {
            GalaxySSILinkDeliveryStore.discard(context, pending.messageId)
            Log.e(
                TAG,
                "Discarded permanently rejected MQTT outbox message=${pending.messageId} " +
                    "contact=${pending.contactId} reason=$permanentRejection"
            )
            listeners.forEach { listener ->
                listener.onDeliveryFailed(
                    pending.clientSourceMessageId,
                    pending.contactId,
                    "delivery_payload_rejected"
                )
            }
            return true
        }
        if (AgentConnectorResponseStore.hasReceivedDelivery(context, pending.clientSourceMessageId, pending.contactId)) {
            if (pending.attachmentTransferId.isBlank()) {
                GalaxySSILinkDeliveryStore.acknowledge(context, pending.messageId)
                return true
            }
        }
        if (AgentTerminalDeliveryStore.isTerminal(context, pending.clientSourceMessageId)) {
            GalaxySSILinkDeliveryStore.discard(context, pending.messageId)
            return true
        }
        if (pending.attachmentTransferId.isBlank() &&
            AgentDeliveryRetryPolicy.eligible(context, pending.clientSourceMessageId, pending.contactId) &&
            AgentDeliveryRetryPolicy.expired(pending.recoveryFirstAttemptMillis, System.currentTimeMillis())) {
            GalaxySSILinkDeliveryStore.discard(context, pending.messageId)
            if (AgentDeliveryRetryPolicy.awaitOriginal(context, pending.clientSourceMessageId, pending.contactId)) return true
            listeners.forEach { it.onDeliveryFailed(pending.clientSourceMessageId,
                pending.contactId, "delivery_recovery_expired") }
            return true
        }
        return false
    }
}

package com.galaxyssi.chat

import org.json.JSONObject

/** Keeps the Signal PreKey message ahead of all later messages in a fresh session. */
internal object AgentAttachmentPublishOrder {
    data class MessagePlan(
        val transferSteps: List<Step>,
        val blockedTransferIds: List<String>
    )

    data class Step(
        val attachment: AgentPreparedOutboundAttachment,
        val chunkIndex: Int?,
        val eagerChunks: Boolean = false,
        val prefetched: Int = 0
    ) {
        val type: String
            get() = if (chunkIndex == null) "input_attachment_manifest" else "input_attachment_chunk"

        fun payload(): JSONObject = (chunkIndex?.let(attachment::chunkPayload)
            ?: attachment.manifestPayload(resume = false, eagerChunks = eagerChunks)).also {
            if (prefetched > 0) it.put("prefetched_chunks", prefetched).put("prefetch_mode", "desktop-v1")
        }
    }

    fun steps(attachments: List<AgentPreparedOutboundAttachment>): List<Step> = buildList {
        attachments.forEach { attachment ->
            add(Step(attachment, chunkIndex = null))
            repeat(attachment.chunkCount) { chunkIndex ->
                add(Step(attachment, chunkIndex))
            }
        }
    }

    fun initialSteps(
        attachments: List<AgentPreparedOutboundAttachment>,
        allowEagerChunks: Boolean = true,
        eagerAttachment: (AgentPreparedOutboundAttachment) -> Boolean = { true }
    ): List<Step> = buildList {
        attachments.forEach { attachment ->
            val eager = allowEagerChunks &&
                eagerAttachment(attachment) &&
                attachment.sizeBytes <= EAGER_TRANSFER_BYTES
            add(Step(attachment, chunkIndex = null, eagerChunks = eager))
            if (eager) repeat(attachment.chunkCount) { chunkIndex ->
                add(Step(attachment, chunkIndex = chunkIndex))
            }
        }
    }

    fun messagePlan(
        attachments: List<AgentPreparedOutboundAttachment>,
        fastDesktop: Boolean = false,
        blobIds: Set<String> = emptySet(),
        eagerAttachment: (AgentPreparedOutboundAttachment) -> Boolean
    ): MessagePlan {
        val chunks = attachments.filterNot { it.transferId in blobIds }
        val steps = if (!fastDesktop) initialSteps(chunks, eagerAttachment = eagerAttachment)
        else buildList {
            // One bounded prefix per message, not per attachment. The receiver
            // requests the rest while this prefix is still in flight.
            var budget = 8
            for (attachment in chunks) {
                val count = if (attachment.requiresValidatedNetwork) 0 else minOf(budget, attachment.chunkCount)
                add(Step(attachment, null, prefetched = count))
                repeat(count) { add(Step(attachment, it, prefetched = count)) }
                budget -= count
            }
        }
        // Blob uploads have their own journal but must still gate delivery of the task.
        return MessagePlan(steps, attachments.map { it.transferId }.distinct())
    }

    private const val EAGER_TRANSFER_BYTES = 1024L * 1024L
}

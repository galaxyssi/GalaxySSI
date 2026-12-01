package com.galaxyssi.chat

import android.content.Context
import java.util.concurrent.CopyOnWriteArraySet
import org.json.JSONArray
import org.json.JSONObject

enum class AgentManagedResponseState { PENDING, COMPLETED, APPLIED }

data class AgentManagedResponseRecord(
    val ownerRunId: String,
    val supervisorRunId: String,
    val agentId: String,
    val deliveryMode: AgentDeliveryMode,
    val sourceMessageId: Long,
    val contactId: String,
    val conversationId: String = "",
    val turnId: String = "",
    val taskId: String = "",
    val state: AgentManagedResponseState = AgentManagedResponseState.PENDING,
    val response: AgentConnectorResponse? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val completedAtMillis: Long = 0L
)

interface AgentManagedResponseLedger {
    fun findOwner(ownerRunId: String): AgentManagedResponseRecord?
    fun register(record: AgentManagedResponseRecord)
    fun complete(response: AgentConnectorResponse): AgentManagedResponseRecord?
    fun acknowledge(response: AgentConnectorResponse): AgentManagedResponseRecord?
    fun pendingForSupervisor(supervisorRunId: String): List<AgentManagedResponseRecord>
    fun completedUnapplied(): List<AgentManagedResponseRecord>
    fun markApplied(ownerRunId: String)
    fun removeOwner(ownerRunId: String)
    fun clear()
}

class InMemoryAgentManagedResponseLedger : AgentManagedResponseLedger {
    private val records = linkedMapOf<String, AgentManagedResponseRecord>()

    @Synchronized
    override fun findOwner(ownerRunId: String): AgentManagedResponseRecord? = records[ownerRunId]

    @Synchronized
    override fun register(record: AgentManagedResponseRecord) {
        require(record.ownerRunId.isNotBlank() && record.sourceMessageId > 0L)
        records[record.ownerRunId] = records[record.ownerRunId]?.preserveRegistration(record) ?: record
        compact()
    }

    @Synchronized
    override fun complete(response: AgentConnectorResponse): AgentManagedResponseRecord? {
        val entry = records.entries.firstOrNull { (_, record) -> record.correlates(response) } ?: return null
        if (entry.value.state != AgentManagedResponseState.PENDING) return entry.value
        val completed = entry.value.copy(
            state = AgentManagedResponseState.COMPLETED,
            response = response,
            completedAtMillis = response.receivedAtMillis
        )
        records[entry.key] = completed
        AgentLateManagedResponseBus.publish(completed)
        return completed
    }

    @Synchronized
    override fun acknowledge(response: AgentConnectorResponse): AgentManagedResponseRecord? {
        val entry = records.entries.firstOrNull { (_, record) -> record.correlates(response) } ?: return null
        if (entry.value.state != AgentManagedResponseState.PENDING) return entry.value
        val acknowledged = entry.value.copy(
            state = AgentManagedResponseState.COMPLETED,
            response = response,
            completedAtMillis = response.receivedAtMillis
        )
        records[entry.key] = acknowledged
        compact()
        return acknowledged
    }

    @Synchronized
    override fun pendingForSupervisor(supervisorRunId: String): List<AgentManagedResponseRecord> = records.values
        .filter { it.supervisorRunId == supervisorRunId && it.state == AgentManagedResponseState.PENDING }
        .sortedBy(AgentManagedResponseRecord::createdAtMillis)

    @Synchronized
    override fun completedUnapplied(): List<AgentManagedResponseRecord> = records.values
        .filter { it.state == AgentManagedResponseState.COMPLETED && it.response != null }
        .sortedBy(AgentManagedResponseRecord::completedAtMillis)

    @Synchronized
    override fun markApplied(ownerRunId: String) {
        records[ownerRunId]?.let { records[ownerRunId] = it.copy(state = AgentManagedResponseState.APPLIED) }
        compact()
    }

    @Synchronized
    override fun removeOwner(ownerRunId: String) {
        records.remove(ownerRunId)
    }

    @Synchronized
    override fun clear() = records.clear()

    private fun compact() {
        val logicalNow = records.values.maxOfOrNull { record ->
            maxOf(record.createdAtMillis, record.completedAtMillis)
        } ?: System.currentTimeMillis()
        val retained = AgentManagedResponseRetentionPolicy.retain(
            records = records.values.toList(),
            nowMillis = logicalNow
        )
        records.clear()
        retained.forEach { record -> records[record.ownerRunId] = record }
    }
}

class EncryptedAgentManagedResponseLedger(context: Context) : AgentManagedResponseLedger {
    private val rows = AgentManagedResponseRows(context)

    init { synchronized(PROCESS_LOCK) { rows.migrate() } }

    override fun findOwner(ownerRunId: String): AgentManagedResponseRecord? = synchronized(PROCESS_LOCK) {
        rows.find(ownerRunId)?.takeUnless { it.isStale(System.currentTimeMillis()) }
    }

    internal fun ownsRecordedSource(source: Long, conversation: String, turn: String): Boolean = synchronized(PROCESS_LOCK) {
        source > 0 && conversation.isNotBlank() && turn.isNotBlank() && rows.forSource(source).any {
            !it.isStale(System.currentTimeMillis()) && it.conversationId == conversation && it.turnId == turn
        }
    }

    internal fun pendingRecoveryDeliveries(): List<AgentPendingDelivery> = synchronized(PROCESS_LOCK) {
        rows.forState(AgentManagedResponseState.PENDING).mapNotNull { it.pendingRecoveryDelivery() }.distinct()
    }

    internal fun pendingOwner(delivery: AgentPendingDelivery): AgentManagedResponseRecord? = synchronized(PROCESS_LOCK) {
        rows.forSource(delivery.sourceMessageId).singleOrNull { it.pendingRecoveryDelivery() == delivery }
    }

    internal fun pendingRecoveryDelivery(source: Long, contact: String, conversation: String,
        turn: String, task: String): AgentPendingDelivery? = synchronized(PROCESS_LOCK) {
        rows.forSource(source).firstNotNullOfOrNull { record ->
            record.pendingRecoveryDelivery()?.takeIf {
                it.sourceMessageId == source && it.contactId == contact && it.conversationId == conversation &&
                    it.turnId == turn && it.taskId == task
            }
        }
    }

    override fun register(record: AgentManagedResponseRecord) = synchronized(PROCESS_LOCK) {
        require(record.ownerRunId.isNotBlank() && record.sourceMessageId > 0L)
        val stored = rows.find(record.ownerRunId)
        val previous = stored?.takeUnless { it.isStale(System.currentTimeMillis()) }
        val next = previous?.preserveRegistration(record) ?: record
        rows.put(if (next.state == AgentManagedResponseState.APPLIED) next.copy(response = null) else next, stored)
        if (next.state == AgentManagedResponseState.APPLIED) rows.compact()
    }

    override fun complete(response: AgentConnectorResponse): AgentManagedResponseRecord? = synchronized(PROCESS_LOCK) {
        val record = matching(response) ?: return@synchronized null
        if (record.state != AgentManagedResponseState.PENDING) return@synchronized record
        val completed = record.copy(
            state = AgentManagedResponseState.COMPLETED,
            response = response,
            completedAtMillis = response.receivedAtMillis
        )
        rows.put(completed, record)
        AgentLateManagedResponseBus.publish(completed)
        completed
    }

    override fun acknowledge(response: AgentConnectorResponse): AgentManagedResponseRecord? =
        synchronized(PROCESS_LOCK) {
            val record = matching(response) ?: return@synchronized null
            if (record.state != AgentManagedResponseState.PENDING) return@synchronized record
            val acknowledged = record.copy(
                state = AgentManagedResponseState.COMPLETED,
                response = response,
                completedAtMillis = response.receivedAtMillis
            )
            rows.put(acknowledged, record)
            acknowledged
        }

    override fun pendingForSupervisor(supervisorRunId: String): List<AgentManagedResponseRecord> =
        synchronized(PROCESS_LOCK) {
            rows.forSupervisor(supervisorRunId).filter {
                it.state == AgentManagedResponseState.PENDING
            }.sortedBy(AgentManagedResponseRecord::createdAtMillis)
        }

    override fun completedUnapplied(): List<AgentManagedResponseRecord> = synchronized(PROCESS_LOCK) {
        rows.forState(AgentManagedResponseState.COMPLETED).filter { it.response != null }
            .sortedBy(AgentManagedResponseRecord::completedAtMillis)
    }

    override fun markApplied(ownerRunId: String) = synchronized(PROCESS_LOCK) {
        val record = rows.find(ownerRunId)
        if (record != null && record.state != AgentManagedResponseState.APPLIED) {
            rows.put(record.copy(state = AgentManagedResponseState.APPLIED, response = null), record)
            rows.compact()
        }
    }

    override fun removeOwner(ownerRunId: String) = synchronized(PROCESS_LOCK) {
        rows.find(ownerRunId)?.let(rows::remove)
        rows.compact()
        Unit
    }

    override fun clear() = synchronized(PROCESS_LOCK) { rows.clear() }

    private fun matching(response: AgentConnectorResponse): AgentManagedResponseRecord? =
        rows.forSource(response.sourceMessageId).firstOrNull {
            !it.isStale(System.currentTimeMillis()) && it.correlates(response)
        }

    private companion object {
        val PROCESS_LOCK = Any()
    }
}

internal object AgentManagedResponseRetentionPolicy {
    const val MAX_APPLIED_HISTORY_RECORDS = 512

    fun retain(
        records: List<AgentManagedResponseRecord>,
        nowMillis: Long = System.currentTimeMillis(),
        maxAppliedHistoryRecords: Int = MAX_APPLIED_HISTORY_RECORDS
    ): List<AgentManagedResponseRecord> {
        require(maxAppliedHistoryRecords >= 0)
        val fresh = records.filterNot { record -> record.isStale(nowMillis) }
        val retainedAppliedOwnerIds = fresh
            .filter { record -> record.state == AgentManagedResponseState.APPLIED }
            .sortedBy { record -> maxOf(record.createdAtMillis, record.completedAtMillis) }
            .takeLast(maxAppliedHistoryRecords)
            .map(AgentManagedResponseRecord::ownerRunId)
            .toSet()
        return fresh.mapNotNull { record ->
            when {
                record.state != AgentManagedResponseState.APPLIED -> record
                record.ownerRunId in retainedAppliedOwnerIds -> record.copy(response = null)
                else -> null
            }
        }
    }
}

fun interface AgentLateManagedResponseListener {
    fun onLateResponse(record: AgentManagedResponseRecord)
}

object AgentLateManagedResponseBus {
    private val listeners = CopyOnWriteArraySet<AgentLateManagedResponseListener>()

    fun addListener(listener: AgentLateManagedResponseListener) {
        listeners += listener
    }

    fun removeListener(listener: AgentLateManagedResponseListener) {
        listeners -= listener
    }

    fun publish(record: AgentManagedResponseRecord) {
        listeners.forEach { it.onLateResponse(record) }
    }
}

private fun AgentManagedResponseRecord.preserveRegistration(next: AgentManagedResponseRecord): AgentManagedResponseRecord {
    require(supervisorRunId == next.supervisorRunId && agentId == next.agentId && deliveryMode == next.deliveryMode &&
        sourceMessageId == next.sourceMessageId && contactId == next.contactId && conversationId == next.conversationId &&
        turnId == next.turnId && taskId == next.taskId) { "Managed response owner already belongs to another execution" }
    return this
}

private fun AgentManagedResponseRecord.correlates(response: AgentConnectorResponse): Boolean =
    sourceMessageId == response.sourceMessageId &&
        (contactId.isBlank() || response.contactId.isBlank() || contactId == response.contactId) &&
        responseIdentityMatches(
            expectedConversationId = conversationId,
            expectedTurnId = turnId,
            expectedTaskId = taskId,
            actualConversationId = response.conversationId,
            actualTurnId = response.turnId,
            actualTaskId = response.taskId
        )

internal fun AgentManagedResponseRecord.pendingRecoveryDelivery(): AgentPendingDelivery? =
    if (state == AgentManagedResponseState.PENDING && sourceMessageId > 0 &&
        listOf(contactId, conversationId, turnId, taskId).all { it.isNotBlank() }) {
        AgentPendingDelivery(sourceMessageId, conversationId, turnId, taskId, contactId)
    } else null

private fun responseIdentityMatches(
    expectedConversationId: String,
    expectedTurnId: String,
    expectedTaskId: String,
    actualConversationId: String,
    actualTurnId: String,
    actualTaskId: String
): Boolean {
    val expectedHasTurnIdentity = expectedConversationId.isNotBlank() || expectedTurnId.isNotBlank()
    val actualHasTurnIdentity = actualConversationId.isNotBlank() || actualTurnId.isNotBlank()
    if (!expectedHasTurnIdentity && !actualHasTurnIdentity) return true
    if (!expectedHasTurnIdentity || !actualHasTurnIdentity) return false
    if (expectedConversationId != actualConversationId || expectedTurnId != actualTurnId) return false
    return expectedTaskId.isBlank() || actualTaskId.isBlank() || expectedTaskId == actualTaskId
}

private fun AgentManagedResponseRecord.isStale(nowMillis: Long): Boolean =
    state == AgentManagedResponseState.APPLIED &&
        maxOf(createdAtMillis, completedAtMillis) < nowMillis - MAX_MANAGED_RESPONSE_AGE_MILLIS

internal object AgentManagedResponseCodec {
    fun encode(records: List<AgentManagedResponseRecord>): JSONArray = JSONArray().apply {
        records.forEach { record ->
            put(JSONObject()
                .put("owner_run_id", record.ownerRunId)
                .put("supervisor_run_id", record.supervisorRunId)
                .put("agent_id", record.agentId)
                .put("delivery_mode", record.deliveryMode.name)
                .put("source_message_id", record.sourceMessageId)
                .put("contact_id", record.contactId)
                .put("conversation_id", record.conversationId)
                .put("turn_id", record.turnId)
                .put("task_id", record.taskId)
                .put("state", record.state.name)
                .put("response", record.response?.let(::encodeResponse))
                .put("created_at_millis", record.createdAtMillis)
                .put("completed_at_millis", record.completedAtMillis))
        }
    }

    fun decode(raw: String): List<AgentManagedResponseRecord> = runCatching {
        val source = JSONArray(raw)
        buildList {
            for (index in 0 until source.length()) {
                val json = source.optJSONObject(index) ?: continue
                val ownerRunId = json.optString("owner_run_id")
                val sourceMessageId = json.optLong("source_message_id")
                if (ownerRunId.isBlank() || sourceMessageId <= 0L) continue
                add(AgentManagedResponseRecord(
                    ownerRunId = ownerRunId,
                    supervisorRunId = json.optString("supervisor_run_id"),
                    agentId = json.optString("agent_id"),
                    deliveryMode = enumValue(json.optString("delivery_mode"), AgentDeliveryMode.OBSERVE),
                    sourceMessageId = sourceMessageId,
                    contactId = json.optString("contact_id"),
                    conversationId = json.optString("conversation_id"),
                    turnId = json.optString("turn_id"),
                    taskId = json.optString("task_id"),
                    state = enumValue(json.optString("state"), AgentManagedResponseState.PENDING),
                    response = decodeResponse(json.optJSONObject("response")),
                    createdAtMillis = json.optLong("created_at_millis"),
                    completedAtMillis = json.optLong("completed_at_millis")
                ))
            }
        }
    }.getOrDefault(emptyList())

    private fun encodeResponse(response: AgentConnectorResponse): JSONObject = JSONObject()
        .put("source_message_id", response.sourceMessageId)
        .put("contact_id", response.contactId)
        .put("content", response.content.take(24_000))
        .put("conversation_id", response.conversationId)
        .put("turn_id", response.turnId)
        .put("task_id", response.taskId)
        .put("success", response.success)
        .put("task_status", response.taskStatus)
        .put("execution_generation", response.executionGeneration)
        .put("status_sequence", response.statusSequence)
        .put("delivery_failure_code", response.deliveryFailureCode)
        .put("input_tokens", response.inputTokens)
        .put("output_tokens", response.outputTokens)
        .put("cost_micros", response.costMicros)
        .put("rich_output", response.richOutputJson.take(48_000))
        .put("received_at_millis", response.receivedAtMillis)
        .put("resolved_contact_id", response.resolvedContactId)
        .put("provider_attempts", response.providerAttempts?.let(AgentProviderAttemptCodec::encode))

    private fun decodeResponse(json: JSONObject?): AgentConnectorResponse? {
        json ?: return null
        val sourceMessageId = json.optLong("source_message_id")
        val content = json.optString("content")
        val richOutput = json.optString("rich_output")
        if (sourceMessageId <= 0L || (content.isBlank() && richOutput.isBlank())) return null
        val version = requireNotNull(AgentRemoteOutcomeCodec.version(json)) { "Invalid managed response execution version" }
        val status = json.optString("task_status")
        require(status.isBlank() || status in AgentRemoteOutcomeCodec.TERMINAL) { "Invalid managed terminal status" }
        return AgentConnectorResponse(
            sourceMessageId = sourceMessageId,
            contactId = json.optString("contact_id"),
            content = content,
            conversationId = json.optString("conversation_id"),
            turnId = json.optString("turn_id"),
            taskId = json.optString("task_id"),
            success = if (status.isBlank()) json.optBoolean("success", true) else status == "completed",
            taskStatus = status,
            executionGeneration = version.generation,
            statusSequence = version.sequence,
            inputTokens = json.optLong("input_tokens"),
            outputTokens = json.optLong("output_tokens"),
            costMicros = json.optLong("cost_micros"),
            richOutputJson = richOutput,
            receivedAtMillis = json.optLong("received_at_millis"),
            resolvedContactId = json.optString("resolved_contact_id"),
            providerAttempts = json.optJSONObject("provider_attempts")?.let(AgentProviderAttemptCodec::decode),
            deliveryFailureCode = json.optString("delivery_failure_code").takeIf {
                it in com.galaxyssi.chat.blob.BlobFailureContract.terminalCodes
            }.orEmpty()
        )
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == value } ?: fallback
}

private const val MAX_MANAGED_RESPONSE_AGE_MILLIS = 7L * 24L * 60L * 60L * 1_000L

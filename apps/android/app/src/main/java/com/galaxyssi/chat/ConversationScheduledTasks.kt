package com.galaxyssi.chat

import android.content.Context

/** Host-owned schedules, separate from model prompts and the background learning switch. */
internal object ConversationScheduledTasks {
    const val TEAM_PREFIX = "schedule:"
    val voiceResults = java.util.concurrent.CopyOnWriteArraySet<(AgentProactiveTask, AgentProactiveRun, String) -> Unit>()

    fun tasks(context: Context, conversationId: String? = null): List<AgentProactiveTask> =
        AgentProactiveTaskStore(context).tasks().filter {
            it.action.conversationId.isNotBlank() && (conversationId == null || it.action.conversationId == conversationId)
        }

    fun save(context: Context, conversationId: String, command: ConversationScheduleCommand,
        existingId: String? = null, creationId: String? = null,
        origin: String = ConversationScheduleProvenance.EDITOR,
        voice: VoiceScheduleBinding? = null): AgentProactiveTask = synchronized(AgentProactiveTaskScheduler) {
        require(origin in setOf(ConversationScheduleProvenance.EDITOR, ConversationScheduleProvenance.MODEL_TOOL))
        require(command.operation == ConversationScheduleOperation.SAVE && command.prompt.isNotBlank())
        if (creationId != null) {
            require(existingId == null && command.createNew)
            AgentProactiveTaskStore(context).task(creationId)?.let { saved ->
                require(!DesktopInboxSchedule.owns(saved))
                require(VoiceScheduleBinding.read(saved) == voice)
                require(saved.action.conversationId == conversationId && saved.action.prompt == command.prompt &&
                    saved.trigger == command.trigger) { "Schedule creation identity conflicts with saved state." }
                return@synchronized saved
            }
        }
        val existing = existingId?.let { AgentProactiveTaskStore(context).task(it) }
            ?: if (existingId == null && !command.createNew) tasks(context, conversationId).singleOrNull() else null
        require(existingId == null || existing?.action?.conversationId == conversationId)
        require(existing == null || !DesktopInboxSchedule.owns(existing))
        val pin = if (existing == null) voice else VoiceScheduleBinding.read(existing)
        require(voice == null || voice == pin)
        val task = (existing ?: AgentProactiveTask(taskId = creationId ?: java.util.UUID.randomUUID().toString(), name = command.prompt.take(120),
            trigger = requireNotNull(command.trigger),
            action = AgentProactiveAction(AgentProactiveActionKind.AGENT, targetId = "conversation",
                prompt = command.prompt, deliveryMode = "notify", conversationId = conversationId),
            policy = AgentProactivePolicy(maxConsecutiveFailures = 0))).copy(
            name = command.prompt.take(120), trigger = command.trigger ?: requireNotNull(existing).trigger,
            action = (existing?.action ?: AgentProactiveAction(AgentProactiveActionKind.AGENT,
                targetId = "conversation", conversationId = conversationId, deliveryMode = "notify")).copy(
                prompt = command.prompt,
                scheduleText = command.scheduleText.ifBlank { existing?.action?.scheduleText.orEmpty() },
                scheduleOrigin = origin),
            enabled = true, consecutiveFailures = 0, revision = (existing?.revision ?: 0) + 1)
        if (pin == null) return@synchronized AgentProactiveTaskScheduler.save(context, task, runImmediately = true)
        pin.validate(context, task, ConversationScheduleExecution.localAction(context, task))
        AgentProactiveTaskScheduler.save(context, task.copy(action = pin.bind(task.action),
            policy = task.policy.copy(maxAttempts = 1)), runImmediately = false)
    }

    fun setEnabled(context: Context, taskId: String, enabled: Boolean,
        origin: String = ConversationScheduleProvenance.EDITOR): AgentProactiveTask? = synchronized(AgentProactiveTaskScheduler) {
        require(origin in setOf(ConversationScheduleProvenance.EDITOR, ConversationScheduleProvenance.MODEL_TOOL))
        val store = AgentProactiveTaskStore(context)
        val task = store.task(taskId)?.takeIf { it.action.conversationId.isNotBlank() } ?: return@synchronized null
        val digest = DesktopInboxSchedule.owns(task)
        if (digest && enabled) return@synchronized null // Resume only from the dedicated review.
        if (enabled && VoiceScheduleBinding.owns(task) && runCatching {
            requireNotNull(VoiceScheduleBinding.read(task)).validate(context, task,
                ConversationScheduleExecution.localAction(context, task))
        }.isFailure) return@synchronized null
        if (!enabled) AgentProactiveTaskNotifier.cancel(context, taskId)
        val saved = AgentProactiveTaskScheduler.save(context, task.copy(enabled = enabled,
            action = if (enabled) task.action.copy(scheduleOrigin = origin) else task.action,
            consecutiveFailures = 0, revision = task.revision + 1))
        if (!enabled) store.recoverableRuns().filter { it.taskId == taskId }.forEach {
            if (!it.status.terminal) AgentProactiveTaskExecutor.cancel(context, it.runId)
            else if (!it.deliveryRecorded) store.upsertRun(it.copy(deliveryRecorded = true))
        }
        saved
    }

    fun richCard(context: Context, task: AgentProactiveTask): String = AgentRichContentCodec.encode(listOf(
        AgentRichBlock("schedule:${task.taskId}", AgentRichBlockType.ACTIONS,
            title = task.name, text = ConversationScheduleState.text(context, task, null, includeSchedule = true),
            actions = listOf(AgentRichAction("edit", context.getString(R.string.schedule_edit),
                "edit_scheduled_task", task.taskId)))))

    fun resultShouldPublish(previous: AgentProactiveRun?, summary: String, failed: Boolean): Boolean =
        previous == null || previous.resultSummary.trim() != summary.trim() ||
            (previous.status == AgentProactiveRunStatus.FAILED) != failed

    fun deliver(context: Context, task: AgentProactiveTask, run: AgentProactiveRun): Boolean = synchronized(AgentProactiveTaskScheduler) {
        ConversationScheduleProvenance.reconcile(context, task)
        val conversationId = task.action.conversationId
        if (conversationId.isBlank()) return@synchronized true
        if (run.deliveryRecorded) return@synchronized false
        val store = AgentProactiveTaskStore(context)
        if (store.run(run.runId)?.deliveryRecorded == true) return@synchronized false
        if (store.task(task.taskId)?.enabled != true) {
            store.upsertRun(run.copy(deliveryRecorded = true))
            return@synchronized false
        }
        val pinned = VoiceScheduleBinding.owns(task)
        if (!pinned && run.status == AgentProactiveRunStatus.UNVERIFIED && run.errorCode in setOf(
                "foreground_observer_unavailable", "foreground_not_verified", "configuration_not_verified") &&
            run.resultRichOutputJson.isBlank()) {
            store.upsertRun(run.copy(deliveryRecorded = true))
            return@synchronized false
        }
        val previous = store.runs(task.taskId, 1_000).firstOrNull {
            it.runId != run.runId && it.completedAtMillis > 0L && it.scheduledForMillis < run.scheduledForMillis &&
                it.status in setOf(AgentProactiveRunStatus.COMPLETED, AgentProactiveRunStatus.UNVERIFIED, AgentProactiveRunStatus.FAILED)
        }
        val failed = run.status == AgentProactiveRunStatus.FAILED
        val digest = DesktopInboxSchedule.owns(task)
        if (!digest && previous?.status == run.status && !resultShouldPublish(previous, run.resultSummary, failed) && previous.resultRichOutputJson == run.resultRichOutputJson) {
            store.upsertRun(run.copy(deliveryRecorded = true))
            return@synchronized false
        }
        val transcript = AgentTranscriptStore(context)
        val chat = transcript.conversation(conversationId)
        if (chat == null || pinned && !VoicePriorTask.allowed(chat) ||
            (digest || pinned) && (chat.privateMode || chat.trackingPaused || chat.globalTopicKey.isNotBlank() ||
                org.json.JSONObject(run.causeJson).optInt("task_revision") != store.task(task.taskId)?.revision)) {
            store.upsertRun(run.copy(deliveryRecorded = true))
            return@synchronized false
        }
        val text = context.getString(when {
            failed -> R.string.schedule_failed_result
            (digest || pinned) && run.status == AgentProactiveRunStatus.UNVERIFIED -> R.string.schedule_unverified_result
            else -> R.string.schedule_result
        },
            task.name, run.resultSummary.ifBlank { context.getString(R.string.schedule_empty_result) })
        val inserted = transcript.append(AgentTranscriptRole.ASSISTANT, text,
            dedupeKey = "scheduled-result:${run.runId}", conversationId = conversationId,
            turnId = ConversationScheduledReplyPolicy.turnId(conversationId, run.runId),
            taskId = run.runId, richOutputJson = run.resultRichOutputJson)
        store.upsertRun(run.copy(deliveryRecorded = true))
        if (inserted && pinned) voiceResults.forEach { listener -> listener(task, run, text) }
        inserted
    }

    fun isQuietLegacyStatus(context: Context, entry: AgentTranscriptEntry): Boolean {
        if (entry.role != AgentTranscriptRole.ASSISTANT || !entry.dedupeKey.startsWith("scheduled-result:") ||
            entry.richOutputJson.isNotBlank()) return false
        val name = entry.text.substringBefore("\n\n").substringAfter(" · ", "")
        if (name.isBlank()) return false
        return listOf(R.string.schedule_local_unverified, R.string.schedule_local_configuration_unverified).any {
            entry.text == context.getString(R.string.schedule_unverified_result, name, context.getString(it))
        }
    }

    fun resolve(context: Context, task: AgentProactiveTask): Pair<String, Map<String, String>> {
        val selection = AgentModelSelectionSettings.selection(context, task.action.conversationId)
        val snapshot = AppStoreAgentConnectorRegistry(context).planningSnapshot()
        val pin = VoiceScheduleBinding.read(task)
        val target = if (pin != null) {
            require(!pin.phone && pin.current(context)) { context.getString(R.string.voice_schedule_unavailable) }
            requireNotNull(snapshot.targets.firstOrNull { it.id == pin.contact }) {
                context.getString(R.string.voice_schedule_unavailable)
            }
        } else if (selection.mode == AgentModelSelectionMode.MANUAL) {
            requireNotNull(snapshot.targets.firstOrNull { it.id == selection.targetId }) {
                context.getString(R.string.schedule_agent_unavailable)
            }
        } else {
            val routing = AgentResourceRouter(context).route(task.action.prompt, snapshot.targets,
                snapshot.registrations, preferredTargetId = AgentStableAutoRouteStore.target(
                    context, task.action.conversationId, snapshot.targets)?.id.orEmpty())
            requireNotNull(AgentStableAutoRoutePolicy.select(snapshot.targets, routing)?.target) {
                context.getString(R.string.schedule_agent_unavailable)
            }
        }
        val configuration = if (selection.mode == AgentModelSelectionMode.MANUAL && selection.targetId == target.id)
            AgentTargetConfiguration(selection.modelId, selection.reasoningEffort)
        else AgentModelSelectionSettings.configurationForTarget(context, task.action.conversationId, target.id)
        return target.id to mapOf("scheduled_model_id" to configuration?.modelId.orEmpty(),
            "scheduled_reasoning_effort" to (configuration?.reasoningEffort?.wireValue ?: "auto"))
    }
}

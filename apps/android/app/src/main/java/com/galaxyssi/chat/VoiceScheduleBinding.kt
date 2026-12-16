package com.galaxyssi.chat

import android.content.Context
import java.util.UUID
import org.json.JSONObject

/** Only host-reviewed recurring proposals may outlive the voice turn. Never persist its attachments. */
internal data class VoiceScheduleBinding(
    val chat: String, val target: String, val desktop: String, val route: String,
    val contact: String, val peer: String
) {
    val phone get() = target == "phone"

    init {
        require(target in setOf("phone", "agent") && listOf(chat, desktop, route, contact).none { it.isBlank() })
        require(peer.matches(Regex("[0-9a-f]{64}")))
    }

    fun bind(action: AgentProactiveAction) = action.copy(
        targetId = TARGET,
        argumentsJson = JSONObject().put("version", 1).put("chat", chat).put("target", target)
            .put("desktop", desktop).put("route", route).put("contact", contact).put("peer_digest", peer).toString()
    )

    fun current(context: Context): Boolean {
        val conversation = AgentTranscriptStore(context).conversation(chat) ?: return false
        if (!VoicePriorTask.allowed(conversation)) return false
        if (phone) return true
        val link = GalaxySSILinkProtocol.serverLink(context, desktop) ?: return false
        val contacts = AgentConnectorContactSnapshot.from(AppStore.contacts(context))
        return link.paired && link.fullDesktopExecutor && link.routes.clientRouteId == route &&
            link.desktopFingerprint.isNotBlank() && peer == AgentNativeJsonCodec.sha256(link.desktopFingerprint) &&
            contacts.contactById(contact)?.opt(CAPABILITY) == true && AppStore.usesPcConnectorTunnel(context, contact) &&
            AppStore.agentIdForContact(context, contact) == "codex" &&
            AppStore.desktopIdForContact(context, contact) == desktop &&
            GalaxySSILinkProtocol.isCryptographicallyReady(context, link)
    }

    fun permits(prompt: String, local: AgentAction?): Boolean {
        if (!eligiblePrompt(prompt)) return false
        return if (phone) local?.kind == AgentActionKind.SET_ALARM &&
            ("hour" in local.parameters || "timer_seconds" in local.parameters)
        else local == null && !ConversationScheduleExecution.expectsPhone(prompt)
    }

    fun validate(context: Context, task: AgentProactiveTask, local: AgentAction?) {
        require(task.action.conversationId == chat && current(context) && permits(task.action.prompt, local)) {
            context.getString(R.string.voice_schedule_unavailable)
        }
    }

    fun save(context: Context, command: ConversationScheduleCommand): AgentProactiveTask =
        synchronized(AgentProactiveTaskScheduler) {
            require(current(context))
            val previous = ConversationScheduledTasks.tasks(context, chat).firstOrNull {
                it.trigger == command.trigger && it.action.prompt == command.prompt && read(it) == this
            }
            if (previous != null) {
                require(previous.enabled)
                return@synchronized previous
            }
            val identity = listOf(chat, target, desktop, route, contact, peer, command.prompt,
                requireNotNull(command.trigger).toString()).joinToString("\u001f")
            val id = UUID.nameUUIDFromBytes(identity.toByteArray()).toString()
            ConversationScheduledTasks.save(context, chat, command, creationId = id, voice = this)
        }

    companion object {
        const val CAPABILITY = "voice_public_schedule_v1"
        private const val TARGET = "voice-schedule-v1"
        private const val SCOPE = "proactive:voice:"

        fun owns(task: AgentProactiveTask) = task.action.targetId == TARGET

        fun label(context: Context, task: AgentProactiveTask): String? {
            if (!owns(task)) return null
            val pin = runCatching { read(task) }.getOrNull() ?: return context.getString(R.string.voice_schedule_unavailable)
            return context.getString(if (pin.phone) R.string.voice_schedule_phone else R.string.voice_schedule_computer)
        }

        private fun decode(chat: String, row: JSONObject) = VoiceScheduleBinding(chat, row.getString("target"),
            row.getString("desktop"), row.getString("route"), row.getString("contact"), row.getString("peer_digest"))

        fun command(item: VoiceProposal): ConversationScheduleCommand? {
            if (item.target !in setOf("agent", "phone") || item.resultOf != null ||
                item.needsDisplay) return null
            val text = VoiceDelegationLexicon.dailyTime.replaceFirst(item.goal.trim(), "daily $1")
            val (trigger, end) = ConversationScheduleParser.parseTime(text) ?: return null
            val tail = text.drop(end)
            if (tail.startsWith(':')) return null
            val prompt = tail.trimStart(' ', ',', '，', '：')
            if (!eligiblePrompt(prompt) || VoiceDelegationLexicon.recurring.containsMatchIn(prompt) ||
                VoiceDelegationLexicon.extraTime.containsMatchIn(prompt)) return null
            return ConversationScheduleCommand(ConversationScheduleOperation.SAVE, prompt, trigger,
                scheduleText = text.take(end).trim(), createNew = true)
        }

        fun eligiblePrompt(prompt: String) = prompt.isNotBlank() && prompt.length <= 480 &&
            prompt.none { it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' } &&
            VoiceDelegationLexicon.recordSource(prompt) == null && listOf(
                VoiceDelegationLexicon.review, VoiceDelegationLexicon.mailTask, VoiceDelegationLexicon.projectWork,
                VoiceDelegationLexicon.privateSchedule, VoiceDelegationLexicon.mentionsDraft
            ).none { it.containsMatchIn(prompt) }

        fun read(task: AgentProactiveTask): VoiceScheduleBinding? {
            if (!owns(task)) return null
            val row = JSONObject(task.action.argumentsJson)
            require(task.action.kind == AgentProactiveActionKind.AGENT && row.getInt("version") == 1 &&
                row.getString("chat") == task.action.conversationId)
            return decode(task.action.conversationId, row)
        }

        fun scope(run: AgentProactiveRun) = SCOPE + run.runId
        fun isScope(scope: String) = scope.startsWith(SCOPE)

        fun matches(task: AgentProactiveTask, run: AgentProactiveRun) = task.enabled &&
            run.taskId == task.taskId && JSONObject(run.causeJson).optInt("task_revision", -1) == task.revision

        // A recovered team may resume without returning through the scheduler. Check at MQTT send too.
        fun allowsSend(context: Context?, scope: String, contact: String, turn: String): Boolean {
            if (!isScope(scope)) return true
            if (context == null || AgentTurnAttachmentRegistry.get(turn).isNotEmpty()) return false
            return runCatching {
                val store = AgentProactiveTaskStore(context)
                val run = requireNotNull(store.run(scope.removePrefix(SCOPE)))
                val task = requireNotNull(store.task(run.taskId))
                val pin = requireNotNull(read(task))
                !run.status.terminal && matches(task, run) && !pin.phone && pin.contact == contact &&
                    pin.current(context) && pin.permits(task.action.prompt, null)
            }.getOrDefault(false)
        }
    }
}

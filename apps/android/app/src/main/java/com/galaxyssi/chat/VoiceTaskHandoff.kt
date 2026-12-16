package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import java.util.UUID
import org.json.JSONObject

/** Saved with the turn receipt so a retried native operation cannot silently switch computers. */
internal data class VoiceTaskRoute(val desktop: String, val route: String, val target: String, val contact: String) {
    fun newTurn() = PREFIX + UUID.randomUUID()
    fun toJson(): JSONObject = JSONObject().put("desktop", desktop).put("route", route).put("target", target)
        .put("contact", contact)

    fun planner(selection: AgentModelSelection) = AgentAction(
        id = "voice-planner", kind = AgentActionKind.CALL_CONNECTOR, target = contact,
        risk = AgentRisk.LOW, status = AgentActionStatus.PENDING_CONFIRMATION,
        description = "Plan the approved task with the paired voice provider",
        parameters = buildMap {
            put("connector_id", contact)
            put(AgentInvocationBinding.TARGET, contact)
            put("manual_target_locked", "true")
            put("auto_reroute_on_failure", "false")
            if (selection.targetId == contact || selection.targetId == "codex") {
                put("manual_model_id", selection.modelId)
                put("agent_model_id", selection.modelId)
                put("agent_reasoning_effort", selection.reasoningEffort.wireValue)
            }
        }, requiresConfirmation = false
    )

    fun allowsTool(id: String): Boolean {
        if (id == "galaxyssi.tools.discover" || id == "galaxyssi.tools.describe") return true
        return when (target) {
            "desktop" -> id in AgentDesktopRemoteNativeTools.toolIds
            "phone" -> !id.startsWith("galaxyssi.desktop.")
            else -> target == "agent"
        }
    }

    companion object {
        private const val PREFIX = "rtvoice-"

        fun owns(turn: String) = turn.startsWith(PREFIX)

        fun allowsPlanner(context: Context?, chat: String, turn: String, contact: String): Boolean {
            if (!owns(turn)) return true
            if (context == null || contact.isBlank()) return false
            return runCatching {
                val binding = AgentTurnReceipt.fileRow(context, chat, turn).getJSONObject("voice_route")
                val desktop = binding.getString("desktop")
                val link = GalaxySSILinkProtocol.serverLink(context, desktop)
                binding.getString("contact") == contact && AppStore.agentIdForContact(context, contact) == "codex" &&
                    AppStore.desktopIdForContact(context, contact) == desktop && link?.paired == true &&
                    link.routes.clientRouteId == binding.getString("route") &&
                    GalaxySSILinkProtocol.isCryptographicallyReady(context, link)
            }.getOrDefault(false)
        }

        fun desktop(context: Context, invocation: AgentNativeToolInvocationContext, requested: String): String {
            if (!invocation.turnId.startsWith(PREFIX)) return requested
            val binding = AgentTurnReceipt.fileRow(context, invocation.conversationId, invocation.turnId)
                .getJSONObject("voice_route")
            val desktop = binding.getString("desktop")
            val route = binding.getString("route")
            require(binding.getString("target") in setOf("agent", "desktop") &&
                desktop.isNotBlank() && route.isNotBlank() && (requested.isBlank() || requested == desktop))
            val selected = GalaxySSILinkProtocol.serverLink(context, desktop)
            require(selected?.paired == true && selected.routes.clientRouteId == route &&
                GalaxySSICrypto.hasDesktopSession(context, desktop))
            return desktop
        }
    }
}

internal data class VoiceProposal(val token: String, val target: String, val goal: String,
                                 val needsDisplay: Boolean = false) {
    companion object {
        // Older paired Desktops only send a goal. Never authorize sharing based on a text match.
        private val export = Regex("导出|下载|保存|转成|生成|\\b(export|save|download|convert)\\b", RegexOption.IGNORE_CASE)
        private val here = Regex("刚才|这份|这个列表|清单|上屏|屏幕上|上面的|\\b(this list|on screen|you showed|displayed)\\b",
            RegexOption.IGNORE_CASE)
        fun parse(payload: JSONObject): VoiceProposal? {
            val token = payload.opt("proposal_id") as? String ?: return null
            val target = payload.opt("target") as? String ?: return null
            val goal = payload.opt("goal") as? String ?: return null
            if (!token.matches(Regex("[0-9a-f]{32}")) || target !in setOf("phone", "desktop", "agent") ||
                goal.isBlank() || goal.length > 480 || goal.any {
                    it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
                }) return null
            if (payload.has("needs_display") && payload.opt("needs_display") !is Boolean) return null
            val needsDisplay = payload.optBoolean("needs_display") ||
                !payload.has("needs_display") && export.containsMatchIn(goal) && here.containsMatchIn(goal)
            return VoiceProposal(token, target, goal.trim(), needsDisplay)
        }
    }
}

internal interface VoiceTaskClient {
    val label: String
    val teamContact: String? get() = null
    val draft: List<AgentInputAttachment>
    fun current(): Boolean
    fun taskStatus(token: String, status: String)
    fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
               cancelled: () -> Boolean, admitted: (String) -> Unit)
}

internal class PairedVoiceTaskClient(
    private val host: MainActivity,
    private val conversation: String,
    private val link: CodexVoiceLink
) : VoiceTaskClient {
    override val label get() = link.label
    override val teamContact get() = link.contact
    override val draft get() = host.agentInputAttachments.toList()
    override fun current() = host.agentTranscriptStore.activeConversation().let {
        it.id == conversation && it.globalTopicKey.isBlank()
    } && link.paired(host)
    override fun taskStatus(token: String, status: String) = link.taskStatus(token, status)
    override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                        cancelled: () -> Boolean, admitted: (String) -> Unit) {
        host.submitAgentGoal(
            pendingVoiceConversationId = conversation, goalOverride = item.goal, attachmentsOverride = files,
            voiceRoute = VoiceTaskRoute(link.desktop, link.route, item.target, link.contact),
            voiceWritten = written,
            isSubmissionCancelled = cancelled, onTurnCreated = admitted
        )
    }
}

/** Calls submitAgentGoal only after an explicit local decision. No caption text is ever executed. */
internal class VoiceTaskHandoff(
    private val host: MainActivity,
    private val conversation: String,
    private val meeting: MeetingCaptionsDialog,
    private val link: VoiceTaskClient
) {
    private val seen = hashSetOf<String>()
    private val progress = VoiceTaskProgress(conversation)
    private val teams = mutableMapOf<String, VoiceTeamProgress>()
    private val refreshTeams = object : Runnable {
        override fun run() {
            if (closed || paused || !meeting.chat || !meeting.isShowing) return
            val iterator = teams.iterator()
            while (iterator.hasNext()) {
                val (_, progress) = iterator.next()
                val snapshot = CollaborationCurrentStateStore.team(progress.run) ?: continue
                val change = progress.update(snapshot) ?: continue
                meeting.showTaskStatus(progress.item.goal, change.label, progress.chat)
                change.notice?.let { link.taskStatus(progress.item.token, it) }
                if (change.final) iterator.remove()
            }
            if (teams.isNotEmpty()) host.handler.postDelayed(this, 1500)
        }
    }
    var review: AlertDialog? = null
        private set
    private var pending: VoiceProposal? = null
    @Volatile private var teamPermit: String? = null
    private var paused = false
    private var closed = false
    private val expire = Runnable { dismissPending() }

    private fun available(): Boolean = !closed && !paused && !host.isFinishing && !host.isDestroyed &&
        !host.runtimePlaintextCleared && meeting.isShowing && meeting.chat &&
        host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false && link.current()

    fun offer(payload: JSONObject) {
        val item = VoiceProposal.parse(payload) ?: return
        if (seen.size >= 512 || !seen.add(item.token)) return
        if (!available() || pending != null) return link.taskStatus(item.token, "declined")
        pending = item
        val label = when (item.target) {
            "phone" -> host.getString(R.string.agent_adapter_phone)
            "desktop" -> link.label
            else -> "Agent · " + link.label
        }
        val pdf = VoicePdfDownload.offer(item)
        val message = if (pdf == null) host.getString(R.string.voice_task_message, label, item.goal)
            else host.getString(R.string.voice_pdf_review, pdf.literal ?: host.getString(R.string.voice_pdf_selection))
        val draft = if (pdf != null || item.target == "phone") emptyList() else link.draft
        val choices = draft.filter { VoiceTaskFiles.valid(item.target, listOf(it), draft) }.take(10)
        val materials = if (pdf?.literal != null) emptyList() else meeting.taskMaterials()
        if (item.needsDisplay && materials.isEmpty()) {
            meeting.showTaskStatus(item.goal, R.string.voice_material_missing)
            return dismissPending()
        }
        val files = if (choices.isEmpty() && materials.isEmpty()) null
            else VoiceTaskFiles(host, message, link.label, choices, materials, item.needsDisplay, localOnly = pdf != null)
        val contact = link.teamContact
        review = AlertDialog.Builder(host).setTitle(if (pdf == null) R.string.voice_task_review else R.string.voice_pdf_confirm)
            .apply { if (files == null) setMessage(message) else setView(files.view) }
            .apply {
                if (pdf == null && contact != null && item.target != "phone" && draft.isEmpty() && !item.needsDisplay)
                    setNeutralButton(R.string.voice_team_review) { _, _ -> reviewTeam(item, contact) }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> dismissPending() }
            .setOnCancelListener { dismissPending() }
            .setPositiveButton(if (pdf == null) R.string.agent_inline_approval_confirm else R.string.voice_pdf_confirm, null)
            .show()
        val dialog = requireNotNull(review)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selected = files?.selectedText().orEmpty()
            val draftFiles = files?.selected().orEmpty()
            if (item.needsDisplay && selected.isEmpty()) {
                Toast.makeText(host, R.string.voice_material_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (selected.isNotEmpty() && draftFiles.size >= 10) {
                Toast.makeText(host, R.string.voice_material_limit, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            submit(item, draftFiles, selected, pdf)
        }
        if (files != null) files.onMaterialChange { hasText ->
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = !hasText
        }
        host.handler.postDelayed(expire, 60_000)
    }

    private fun reviewTeam(item: VoiceProposal, contact: String) {
        if (pending != item || review == null || !available()) return dismissPending()
        review = null
        val ctx = host.applicationContext
        fun valid() = pending == item && available() && link.teamContact == contact && link.draft.isEmpty() &&
            AppForegroundTracker.isActivityForeground(host)
        fun reject(reason: Int) {
            if (pending != item) return
            teamPermit = null
            host.handler.removeCallbacks(expire)
            pending = null
            link.taskStatus(item.token, "declined")
            if (available()) Toast.makeText(host, reason, Toast.LENGTH_LONG).show()
        }
        host.agentSubmissionExecutor.execute {
            val admission = runCatching {
                if (!PinnedDesktopTeam.eligibleObjective(item.goal))
                    PinnedDesktopTeam.Admission(notice = R.string.auto_goal_team_health)
                else if (PinnedDesktopTeam.destination(ctx, host.agentTranscriptStore, conversation) == null)
                    PinnedDesktopTeam.Admission(notice = R.string.desktop_team_unavailable)
                else PinnedDesktopTeam.inspectVoice(ctx, conversation, contact)
            }.getOrDefault(PinnedDesktopTeam.Admission())
            host.runOnUiThread {
                if (!valid()) return@runOnUiThread reject(R.string.desktop_team_unavailable)
                val route = admission.route ?: return@runOnUiThread reject(admission.notice)
                val summary = host.getString(R.string.desktop_team_confirm, link.label, route.model,
                    host.getString(route.effort.labelResource()), item.goal)
                review = AlertDialog.Builder(host).setTitle(R.string.voice_team_review)
                    .setMessage(summary)
                    .setOnCancelListener { dismissPending() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> dismissPending() }
                    .setPositiveButton(R.string.auto_goal_team_run) { _, _ ->
                        if (!valid() || teamPermit != null) return@setPositiveButton dismissPending()
                        review = null
                        val turn = UUID.randomUUID().toString()
                        teamPermit = turn
                        host.agentSubmissionExecutor.execute {
                            runCatching {
                                host.launchConfirmedDesktopTeam(conversation, PinnedDesktopTeam.Destination.SEPARATE,
                                    route, item.goal, stillConfirmed = { teamPermit == turn &&
                                        AppForegroundTracker.isActivityForeground(host) },
                                    show = { id -> teamStarted(item, turn, id) }, voiceContact = contact, turn = turn)
                            }.onFailure {
                                host.runOnUiThread { reject(R.string.auto_goal_team_error) }
                            }
                        }
                    }.show()
            }
        }
    }

    private fun teamStarted(item: VoiceProposal, turn: String, id: String) {
        if (pending != item || teamPermit != turn) return
        host.handler.removeCallbacks(expire)
        teamPermit = null
        pending = null
        teams[turn] = VoiceTeamProgress(item, id, turn)
        link.taskStatus(item.token, "submitted")
        meeting.showTaskStatus(item.goal, R.string.voice_team_started, id)
        host.handler.removeCallbacks(refreshTeams)
        host.handler.post(refreshTeams)
    }

    private fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, selected: List<MeetingTranscript.Written>,
                       pdf: VoicePdfDownload?) {
        if (pending != item || review == null) return
        if (!available()) return dismissPending()
        val text = meeting.reviewedMaterial(selected)
        if ((item.needsDisplay || selected.isNotEmpty()) && text == null ||
            !VoiceTaskFiles.valid(item.target, files, link.draft)) {
            Toast.makeText(host, R.string.voice_task_file_failed, Toast.LENGTH_LONG).show()
            return dismissPending()
        }
        review = null
        host.handler.removeCallbacks(expire)
        if (pdf != null) {
            pending = null
            savePdf(item, pdf, text)
            return
        }
        host.handler.postDelayed(expire, 10_000)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        // Release the dialog once admitted: hanging up must not cancel an independent Agent turn.
        var guard: (() -> Boolean)? = { pending != item || SystemClock.elapsedRealtime() >= deadline || !available() }
        link.submit(item, files, text?.let(::VoiceWrittenInput),
            cancelled = { guard?.invoke() == true },
            admitted = { turn ->
                guard = null
                pending = null
                host.handler.removeCallbacks(expire)
                progress.admit(turn, item)
                link.taskStatus(item.token, "submitted")
                meeting.showTaskStatus(item.goal, R.string.agent_task_status_accepted)
            }
        )
    }

    private fun savePdf(item: VoiceProposal, pdf: VoicePdfDownload, text: String?) {
        val turn = "voice-pdf-" + UUID.randomUUID()
        val store = host.agentTranscriptStore
        val app = host.applicationContext
        link.taskStatus(item.token, "submitted")
        meeting.showTaskStatus(item.goal, R.string.voice_pdf_saving)
        host.agentSubmissionExecutor.execute {
            var card = ""
            val result = runCatching {
                check(store.append(AgentTranscriptRole.USER, item.goal, conversationId = conversation, turnId = turn))
                pdf.save(app, conversation, text) { output ->
                    card = output
                    store.upsert(AgentTranscriptRole.ASSISTANT, app.getString(R.string.voice_pdf_saving), turn,
                        conversationId = conversation, turnId = turn, richOutputJson = output)
                }
            }.getOrNull()
            val message = result?.message ?: app.getString(if (card.isEmpty()) R.string.voice_pdf_failed else R.string.voice_pdf_retry)
            val recorded = runCatching {
                store.upsert(AgentTranscriptRole.ASSISTANT, message, turn, conversationId = conversation,
                    turnId = turn, richOutputJson = AgentRuntimeArtifactUi.mergeWithArtifactOutputs(
                        card, fallbackText = message))
            }.getOrDefault(false)
            host.runOnUiThread {
                if (!closed) {
                    progress.localResult(turn, item, message, recorded && result?.downloaded == true)
                    publishProgress()
                }
                if (!host.isDestroyed && !host.isFinishing && !host.runtimePlaintextCleared &&
                    store.activeConversation().id == conversation) host.requestAgentTranscriptWindowRefresh(conversation)
            }
        }
    }

    private fun dismissPending() {
        teamPermit = null
        host.handler.removeCallbacks(expire)
        val item = pending ?: return
        pending = null
        if (review == null && !closed && !paused)
            Toast.makeText(host, R.string.voice_task_busy, Toast.LENGTH_SHORT).show()
        review?.dismiss()
        review = null
        link.taskStatus(item.token, "declined")
    }

    fun phase(turn: String, phase: AgentPhase) {
        progress.phase(turn, phase)
        publishProgress()
    }

    fun entries(entries: List<AgentTranscriptEntry>) {
        progress.entries(entries)
        publishProgress()
    }

    fun returned() = publishProgress()

    private fun publishProgress() {
        if (closed || paused || !meeting.isShowing || host.runtimePlaintextCleared || !progress.hasPending || !available()) return
        val changes = progress.drain()
        val latest = changes.lastOrNull() ?: return
        val names = if (latest.files.isEmpty()) "" else host.getString(R.string.voice_task_files,
            latest.files.joinToString(", ")).replace(Regex("\\s+"), " ")
        meeting.showTaskStatus(listOf(names, latest.text).filter(String::isNotBlank).joinToString("\n"), latest.label)
        for (change in changes) change.notice?.let { link.taskStatus(change.token, it) }
    }

    fun pause(value: Boolean) {
        paused = value
        host.handler.removeCallbacks(refreshTeams)
        if (!paused && teams.isNotEmpty()) host.handler.post(refreshTeams)
        if (paused) dismissPending() else publishProgress()
    }

    fun close() {
        closed = true
        host.handler.removeCallbacks(refreshTeams)
        teams.clear()
        dismissPending()
        progress.clear()
    }
}

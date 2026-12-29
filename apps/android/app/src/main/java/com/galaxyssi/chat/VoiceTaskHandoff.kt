package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Saved with the turn receipt so a retried native operation cannot silently switch computers. */
internal data class VoiceTaskRoute(val desktop: String, val route: String, val target: String, val contact: String,
                                  val answerOnly: Boolean = false, val fingerprint: String = "") {
    val direct get() = target == "desktop" && !answerOnly
    fun newTurn(privateMessage: Boolean = false) = when {
        answerOnly && privateMessage -> MESSAGE
        answerOnly -> QUESTION
        direct -> DIRECT
        else -> PREFIX
    } + UUID.randomUUID()
    fun toJson(): JSONObject = JSONObject().put("desktop", desktop).put("route", route).put("target", target)
        .put("contact", contact).put("answer_only", answerOnly)
        .apply { if (fingerprint.isNotBlank()) put("peer_digest", AgentNativeJsonCodec.sha256(fingerprint)) }
    fun planner(selection: AgentModelSelection) = AgentAction(
        id = "voice-planner", kind = AgentActionKind.CALL_CONNECTOR, target = contact,
        risk = AgentRisk.LOW, status = AgentActionStatus.PENDING_CONFIRMATION,
        description = if (direct) "Delegate to the paired Codex" else "Plan the approved task with the paired voice provider",
        parameters = buildMap {
            put("connector_id", contact)
            put(AgentInvocationBinding.TARGET, contact)
            put("manual_target_locked", "true")
            put("auto_reroute_on_failure", "false")
            put("voice_executor", target)
            if (selection.targetId == contact || selection.targetId == "codex") {
                put("manual_model_id", selection.modelId)
                put("agent_model_id", selection.modelId)
                put("agent_reasoning_effort", selection.reasoningEffort.wireValue)
            }
        }, requiresConfirmation = false
    )

    fun allowsTool(id: String): Boolean {
        if (answerOnly || direct) return false
        if (id == "galaxyssi.tools.discover" || id == "galaxyssi.tools.describe") return true
        // A normal delegation cannot grant lasting authority, even via tool discovery.
        if (id in AgentScheduleNativeTools.toolIds) return false
        return when (target) {
            "phone" -> !id.startsWith("galaxyssi.desktop.")
            else -> target == "agent"
        }
    }

    companion object {
        private const val PREFIX = "rtvoice-"
        private const val DIRECT = "rtvoice-direct-"
        fun newDirectTurn() = DIRECT + UUID.randomUUID()
        fun isDirect(turn: String) = turn.startsWith(DIRECT)
        fun directSource(turn: String): Long {
            require(isDirect(turn))
            return AgentTeamDispatchIds.sourceMessageId("voice:" + turn)
        }

        fun delivery(chat: String, turn: String, contact: String): AgentPendingDelivery {
            val source = directSource(turn)
            val task = AgentTaskIdentityPolicy.taskId(GalaxySSICrypto.localGalaxySSIId(), contact, source, chat, turn)
            return AgentPendingDelivery(source, chat, turn, task, contact)
        }
        private const val QUESTION = "rtvoice-answer-"
        private const val MESSAGE = "rtvoice-answer-message-"
        fun messageReference(agentTurn: String): String {
            require(UUID.fromString(agentTurn).toString() == agentTurn)
            return MESSAGE + agentTurn
        }
        fun isMessage(turn: String) = turn.startsWith(MESSAGE)
        fun isQuestion(turn: String) = turn.startsWith(QUESTION)
        fun validQuestionInput(turn: String, count: Int) =
            if (isMessage(turn)) count in 1..MAX_AGENT_ATTACHMENTS else isQuestion(turn) && count == 1

        fun owns(turn: String) = turn.startsWith(PREFIX)

        fun samePeer(binding: JSONObject, fingerprint: String): Boolean =
            !binding.has("peer_digest") || (fingerprint.isNotBlank() &&
                binding.opt("peer_digest") == AgentNativeJsonCodec.sha256(fingerprint))

        fun allowsPlanner(context: Context?, chat: String, turn: String, contact: String): Boolean {
            if (!owns(turn)) return true
            if (context == null || contact.isBlank()) return false
            return runCatching {
                val row = AgentTurnReceipt.fileRow(context, chat, turn)
                if (VoiceDesktopRevision.retired(row)) return false
                val binding = row.getJSONObject("voice_route")
                val desktop = binding.getString("desktop")
                val link = GalaxySSILinkProtocol.serverLink(context, desktop)
                binding.optBoolean("answer_only") == isQuestion(turn) &&
                    binding.getString("contact") == contact && AppStore.agentIdForContact(context, contact) == "codex" &&
                    AppStore.desktopIdForContact(context, contact) == desktop && link?.paired == true &&
                    (!isDirect(turn) || binding.getString("target") == "desktop" && link.fullDesktopExecutor) &&
                    samePeer(binding, link.desktopFingerprint) &&
                    link.routes.clientRouteId == binding.getString("route") &&
                    GalaxySSILinkProtocol.isCryptographicallyReady(context, link)
            }.getOrDefault(false)
        }

        fun desktop(context: Context, invocation: AgentNativeToolInvocationContext, requested: String,
                    expectedRoute: String? = null): String {
            if (!invocation.turnId.startsWith(PREFIX)) return requested
            require(!isQuestion(invocation.turnId) && !isDirect(invocation.turnId))
            val workspace = AgentTaskRuntime.supervisor(context).findWorkspace(invocation.turnId)
            require(workspace == null || (workspace.conversationId == invocation.conversationId &&
                !workspace.cancellationRequested && !workspace.status.isTerminal))
            val row = AgentTurnReceipt.fileRow(context, invocation.conversationId, invocation.turnId)
            require(!VoiceDesktopRevision.retired(row))
            val binding = row.getJSONObject("voice_route")
            val desktop = binding.getString("desktop")
            val route = binding.getString("route")
            require(expectedRoute == null || route == expectedRoute)
            require(binding.getString("target") in setOf("agent", "desktop") &&
                desktop.isNotBlank() && route.isNotBlank() && (requested.isBlank() || requested == desktop))
            val selected = GalaxySSILinkProtocol.serverLink(context, desktop)
            require(selected?.paired == true && selected.routes.clientRouteId == route &&
                samePeer(binding, selected.desktopFingerprint) &&
                GalaxySSICrypto.hasDesktopSession(context, desktop))
            return desktop
        }
    }
}

internal data class VoiceProposal(val token: String, val target: String, val goal: String,
                                 val needsDisplay: Boolean = false, val resultOf: String? = null) {
    fun corrected(value: String): VoiceProposal? =
        if (target == "desktop" && validGoal(value)) copy(goal = value.trim()) else null

    companion object {
        private fun validGoal(value: String) = value.isNotBlank() && value.length <= 480 && value.none {
            it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
        }
        // Older paired Desktops only send a goal. Never authorize sharing based on a text match.
        private val export = Regex("导出|下载|保存|转成|生成|\\b(export|save|download|convert)\\b", RegexOption.IGNORE_CASE)
        private val here = Regex("刚才|这份|这个列表|清单|上屏|屏幕上|上面的|\\b(this list|on screen|you showed|displayed)\\b",
            RegexOption.IGNORE_CASE)
        fun parse(payload: JSONObject): VoiceProposal? {
            val token = payload.opt("proposal_id") as? String ?: return null
            val target = payload.opt("target") as? String ?: return null
            val goal = payload.opt("goal") as? String ?: return null
            if (!token.matches(Regex("[0-9a-f]{32}")) || target !in setOf("phone", "desktop", "agent") ||
                goal.isBlank()) return null
            if (target == "phone" && !validGoal(goal)) return null
            if (payload.has("result_of")) {
                val parent = payload.opt("result_of") as? String ?: return null
                if (!parent.matches(Regex("[0-9a-f]{32}")) || parent == token || target != "desktop" ||
                    payload.has("needs_display") || payload.has("inbox_schedule")) return null
                return VoiceProposal(token, target, goal, resultOf = parent)
            }
            if (payload.has("needs_display") && payload.opt("needs_display") !is Boolean) return null
            val needsDisplay = payload.optBoolean("needs_display") ||
                !payload.has("needs_display") && export.containsMatchIn(goal) && here.containsMatchIn(goal)
            return VoiceProposal(token, target, if (target == "phone") goal.trim() else goal, needsDisplay)
        }
    }
}

internal interface VoiceTaskClient {
    val directCodex: Boolean get() = false
    val replyContext: Boolean get() = false
    val projectRoute: VoiceTaskRoute? get() = null
    val inboxDestination: InboxDestination? get() = null
    val label: String
    val desktopExecutorGranted: Boolean get() = false
    val teamContact: String? get() = null
    val draft: List<AgentInputAttachment>
    fun current(): Boolean
    fun taskStatus(token: String, status: String)
    fun submitted(token: String, turn: String) = taskStatus(token, "submitted")
    fun answer(token: String, request: String, text: String?) = Unit
    fun withdrawAnswer(token: String) = Unit
    fun revise(control: String, token: String, delivery: AgentPendingDelivery, text: String,
               stopped: java.util.concurrent.atomic.AtomicBoolean): Boolean = false
    fun mailStopped(token: String, status: String, issue: VoiceMailReview.Issue) = taskStatus(token, status)
    fun localReadout(token: String) = taskStatus(token, "answered")
    fun localFailure(token: String) = taskStatus(token, "stopped")
    fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
               cancelled: () -> Boolean, admitted: (String) -> Unit)
}

internal class PairedVoiceTaskClient(
    private val host: MainActivity,
    private val conversation: String,
    private val link: CodexVoiceLink
) : VoiceTaskClient {
    override val label get() = link.label
    override val directCodex get() = link.directCodex
    override val replyContext get() = link.replyContext
    override val projectRoute get() = VoiceTaskRoute(link.desktop, link.route, "desktop", link.contact,
        fingerprint = link.fingerprint)
    override val inboxDestination get() = GalaxySSILinkProtocol.serverLink(host, link.desktop, link.route)
        ?.let { InboxDestination(link.desktop, link.route, it.desktopFingerprint) }
    override val desktopExecutorGranted: Boolean get() =
        GalaxySSILinkProtocol.serverLink(host, link.desktop, link.route)?.let {
            it.paired && it.routes.clientRouteId == link.route && it.fullDesktopExecutor
        } == true
    override val teamContact get() = link.contact
    override val draft get() = host.agentInputAttachments.toList()
    override fun current() = host.agentTranscriptStore.activeConversation().let {
        it.id == conversation && it.globalTopicKey.isBlank()
    } && link.paired(host)
    override fun taskStatus(token: String, status: String) = link.taskStatus(token, status)
    override fun submitted(token: String, turn: String) =
        link.taskStatus(token, "submitted", directTurn = turn.takeIf { VoiceTaskRoute.isDirect(it) })
    override fun answer(token: String, request: String, text: String?) = link.answer(token, request, text)
    override fun withdrawAnswer(token: String) = link.withdrawAnswer(token)
    override fun revise(control: String, token: String, delivery: AgentPendingDelivery, text: String,
                        stopped: java.util.concurrent.atomic.AtomicBoolean): Boolean {
        link.revise(control, token, delivery, text, stopped)
        return true
    }
    override fun mailStopped(token: String, status: String, issue: VoiceMailReview.Issue) =
        link.taskStatus(token, status, mailIssue = issue)
    override fun localReadout(token: String) = link.taskStatus(token, "answered", localReadout = true)
    override fun localFailure(token: String) = link.taskStatus(token, "stopped", localReadout = true)
    override fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, written: VoiceWrittenInput?,
                        cancelled: () -> Boolean, admitted: (String) -> Unit) {
        // The Agent turn is a separate row from the original caption. Don't duplicate the
        // private review scope there, or in titles derived from that row.
        val privateRead = item.target != "phone" && item.resultOf == null && !item.needsDisplay &&
            VoiceDelegationLexicon.mailTask.containsMatchIn(item.goal)
        host.submitAgentGoal(
            pendingVoiceConversationId = conversation, goalOverride = item.goal, attachmentsOverride = files,
            displayGoalOverride = if (privateRead) host.getString(R.string.voice_mail_task) else null,
            voiceRoute = VoiceTaskRoute(link.desktop, link.route, item.target, link.contact, item.resultOf != null,
                link.fingerprint),
            voiceWritten = written,
            isSubmissionCancelled = cancelled, onTurnCreated = admitted
        )
    }
}

/** Relay a computer request once. Only phone operations consume local speech evidence. */
internal class VoiceTaskHandoff(
    private val host: MainActivity,
    private val conversation: String,
    private val meeting: MeetingCaptionsDialog,
    private val link: VoiceTaskClient,
    private val speech: VoiceTaskReadout? = null
) {
    private val seen = hashSetOf<String>()
    private val synchronizedReplies = hashSetOf<String>()
    private val admission = VoiceTaskAdmission()
    private val projectAdmission = VoiceProjectAdmission()
    private var liveQuestion: VoiceTurnQuestion? = null
    private val seenQuestions = mutableSetOf<String>()
    private var awaitingNewSpeech = false
    private val progress = VoiceTaskProgress(conversation) { key -> speech?.supersedeTimer(key) }
    private val stopFlags = mutableMapOf<String, java.util.concurrent.atomic.AtomicBoolean>()
    private val editableTurns = mutableMapOf<String, InboxDestination>()
    private var retiring: String? = null
    private var replacement: String? = null
    private val teams = mutableMapOf<String, VoiceTeamProgress>()
    private val reviewStates = mutableMapOf<String, String>()
    private val refreshTeams = object : Runnable {
        override fun run() {
            if (closed || paused || !meeting.chat || !meeting.isShowing) return
            val iterator = teams.iterator()
            while (iterator.hasNext()) {
                val (_, progress) = iterator.next()
                val snapshot = CollaborationCurrentStateStore.team(progress.run) ?: continue
                val change = progress.update(snapshot) ?: continue
                if (progress.item.target == "desktop") reviewStates[progress.item.token] = change.controlState()
                meeting.showTaskStatus(progress.item.token, taskTitle(progress.item.goal), change.label, progress.chat)
                change.notice?.let { link.taskStatus(progress.item.token, it) }
                if (change.final) iterator.remove()
            }
            if (teams.isNotEmpty()) host.handler.postDelayed(this, 1500)
        }
    }
    var review: AlertDialog? = null
        private set
    private var pending: VoiceProposal? = null
    private var finalWait: Runnable? = null
    private var waitingForProposal = false
    private var finalReject: (() -> Unit)? = null
    var controlReview: AlertDialog? = null
        private set
    private var editableDraft: VoiceTaskFiles? = null
    private val controlsSeen = mutableSetOf<String>()
    private val currentTurns = mutableSetOf<String>()
    private val fetchingReplies = mutableSetOf<String>()
    private val checkingFiles = mutableSetOf<String>()
    private val recheckFiles = mutableSetOf<String>()
    private var readingPrior = false
    private var priorGeneration = 0
    private val stopChoices = VoicePriorStopChoices()
    private val priorStops = mutableMapOf<String, VoicePriorTask>()
    private val expireControl = Runnable { dismissControlReview() }
    @Volatile private var teamPermit: String? = null
    private var paused = false
    private var closed = false
    private val expire = Runnable { dismissPending() }
    private var connectedAt = 0L
    fun connected() {
        if (connectedAt == 0L) connectedAt = SystemClock.elapsedRealtime()
    }

    private val onTimer: (AgentDeviceOperation, String, Long) -> Unit = { operation, message, observedAt ->
        if (!closed && !host.runtimePlaintextCleared && operation.conversationId == conversation) {
            if (operation.sourceTurnId in currentTurns) {
                progress.timerFinished(operation, message)
                publishProgress()
            } else resumeTimerAlert(operation, message, observedAt)
        }
    }

    private fun resumeTimerAlert(operation: AgentDeviceOperation, message: String, observedAt: Long) {
        if (connectedAt == 0L || observedAt < connectedAt || !link.current()) return
        val destination = link.inboxDestination ?: return
        fun eligible(): Boolean = !closed && !host.runtimePlaintextCleared && link.current() &&
            link.inboxDestination == destination && VoicePriorTask.allowed(host.agentTranscriptStore.activeConversation())
        if (!eligible()) return
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val permitted = withContext(Dispatchers.IO) {
                runCatching {
                    val row = AgentTurnReceipt.fileRow(host, conversation, operation.sourceTurnId)
                    VoiceTimerSignal.canResumeAlert(row, destination, connectedAt, observedAt)
                }.getOrDefault(false)
            }
            if (!permitted || !eligible()) return@launch
            progress.resumedTimerFinished(operation, message)
            publishProgress()
        }
    }
    private val onOccurrence: (AgentProactiveTask, AgentProactiveRun, String) -> Unit = { task, run, text ->
        if (task.action.conversationId == conversation) host.handler.post {
            if (!closed && !host.runtimePlaintextCleared) {
                progress.scheduledResult(task, run, text)
                publishProgress()
            }
        }
    }
    private val onDesktop: (String, String, Int) -> Unit = { chat, turn, label ->
        if (!closed && chat == conversation) {
            if (turn in priorStops) refreshPriorStop(turn)
            if (VoiceTaskRoute.isDirect(turn) && label in setOf(
                    R.string.voice_desktop_stop_requested, R.string.voice_desktop_stop_received)) {
                stopFlags.keys.firstOrNull { progress.desktopTurn(it) == turn }?.let { token ->
                    stopFlags[token]?.set(true)
                    link.withdrawAnswer(token)
                    (liveQuestion as? VoiceTaskClarification)?.takeIf { it.turn == turn }?.abort()
                }
            }
            progress.desktop(turn, label)
            publishProgress()
        }
    }
    private val onFailure: (String, String, String) -> Unit = { chat, turn, reason ->
        if (!closed && chat == conversation && turn in currentTurns && !host.runtimePlaintextCleared) {
            progress.failure(turn, reason)
            publishProgress()
        }
    }
    private val onStorage: (AgentTranscriptEntry) -> Unit = { entry ->
        if (!closed && !host.runtimePlaintextCleared && entry.conversationId == conversation) {
            progress.desktop(entry.turnId, R.string.desktop_document_received)
            entries(listOf(entry))
        }
    }
    private val onArtifact: (String, String) -> Unit = { task, uri ->
        if (!closed && !host.runtimePlaintextCleared && task.isNotBlank()) {
            currentTurns.filter { progress.delivery(it)?.awaits(uri) == true }.forEach { checkFiles(it, task) }
        }
    }

    private fun checkFiles(turn: String, eventTask: String? = null) {
        val files = progress.delivery(turn) ?: return
        val contact = link.teamContact?.takeIf { it.isNotBlank() } ?: return
        if (files.complete || closed || host.runtimePlaintextCleared || turn !in currentTurns) return
        if (!checkingFiles.add(turn)) {
            // The next file may have landed while this snapshot was being verified.
            recheckFiles.add(turn)
            return
        }
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val task = VoiceTaskRoute.delivery(conversation, turn, contact)
                        if (eventTask == null || task.taskId == eventTask) files.check(host, task) else files
                    }.getOrDefault(files)
                }
                if (!closed && !host.runtimePlaintextCleared && link.teamContact == contact && turn in currentTurns) {
                    progress.filesChecked(turn, files, result)
                    publishProgress()
                }
            } finally {
                checkingFiles.remove(turn)
                if (recheckFiles.remove(turn) && !closed) checkFiles(turn)
            }
        }
    }

    // A call may still be listening while the visible chat window is pinned to older rows.
    private val onTerminal: (String, String, AgentPhase) -> Unit = listener@{ chat, turn, status ->
        if (!closed && chat == conversation && turn in priorStops) refreshPriorStop(turn)
        if (closed || host.runtimePlaintextCleared || chat != conversation || turn !in currentTurns) return@listener
        if (status != AgentPhase.COMPLETED) {
            phase(turn, status)
        } else if (mayFetchReply(turn) && fetchingReplies.add(turn)) {
            host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
                try {
                    val reply = withContext(Dispatchers.IO) {
                        runCatching {
                            val store = host.agentTranscriptStore
                            if (store.conversation(chat)?.status != AgentConversationStatus.ACTIVE) null
                            else store.entryByKey(chat, AgentFinalResponseIdentity.dedupeKey(turn))
                        }.getOrNull()
                    }
                    if (reply != null && mayFetchReply(turn) && VoicePriorTask.validReply(reply, chat, turn))
                        entries(listOf(reply))
                } finally {
                    fetchingReplies.remove(turn)
                }
            }
        }
    }

    private fun mayFetchReply(turn: String): Boolean = !closed && !host.runtimePlaintextCleared &&
        turn in currentTurns && progress.awaitingBody(turn)

    private val onMailIssue: (String, String, VoiceMailReview.Issue) -> Unit = { chat, turn, issue ->
        if (!closed && chat == conversation && turn in currentTurns) progress.mailIssue(turn, issue)
    }
    private val onProject: (String, String, VoiceProjectTask.Result) -> Unit = { chat, turn, result ->
        if (!closed && chat == conversation && turn in currentTurns) {
            progress.projectResult(turn, result)
            publishProgress()
        }
    }
    private val focus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { gained ->
        if (!gained) liveQuestion?.abort(VoiceMailReview.Decision.NOT_VISIBLE)
        if (gained) host.handler.post { publishProgress() }
    }

    init {
        VoiceTimerAlerts.listeners.add(onTimer)
        ConversationScheduledTasks.voiceResults.add(onOccurrence)
        VoiceDesktopProgress.listeners.add(onDesktop)
        VoiceDesktopProgress.failureListeners.add(onFailure)
        VoiceDesktopProgress.mailListeners.add(onMailIssue)
        VoiceProjectTask.listeners.add(onProject)
        VoiceDesktopProgress.storageListeners.add(onStorage)
        VoiceDesktopProgress.artifactListeners.add(onArtifact)
        VoiceDesktopProgress.terminalListeners.add(onTerminal)
        meeting.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focus)
    }

    private fun available(): Boolean = !closed && !paused && !host.isFinishing && !host.isDestroyed &&
        !host.runtimePlaintextCleared && meeting.isShowing && meeting.chat &&
        host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false && link.current()

    fun control(payload: JSONObject, receipt: (String, String) -> Unit) {
        val id = payload.opt("control_id") as? String ?: return
        val validId = Regex("[0-9a-f]{32}")
        if (closed || !validId.matches(id) || controlsSeen.size >= 512 || !controlsSeen.add(id)) return
        val operation = payload.opt("operation") as? String
        if (operation != "previous_stop_choice") stopChoices.clear()
        if (!available() || meeting.microphoneOff || meeting.restoringMicrophone || controlReview != null || retiring != null ||
            liveQuestion != null && operation != "status" &&
            !(operation == "stop" && liveQuestion is VoiceTaskClarification)) return receipt(id, "unknown")
        if (operation == "codex_usage" || operation == "voice_usage") {
            val quota = operation == "codex_usage"
            fun eligible() = available() && !meeting.microphoneOff && pending == null && !readingPrior &&
                controlReview == null && retiring == null && meeting.window?.decorView?.hasWindowFocus() == true &&
                (!quota || link.desktopExecutorGranted)
            if (payload.has("proposal_id") || payload.has("reference") || payload.has("goal") || !eligible())
                return receipt(id, "unknown")
            val accepted = meeting.presentUsage(quota) { text ->
                if (eligible()) speech?.offer("usage:" + id, text, stillAllowed = ::eligible)
            }
            return receipt(id, if (accepted) "usage_requested" else "unknown")
        }
        if (operation == "previous_stop" || operation == "previous_stop_choice") {
            if (payload.has("proposal_id") || payload.has("reference") || payload.has("goal") ||
                payload.has("choice") || payload.has("turn_id") || payload.has("direct_turn_id") ||
                !link.directCodex || !projectAdmission.hasInput || awaitingNewSpeech || pending != null ||
                readingPrior || meeting.window?.decorView?.hasWindowFocus() != true) return receipt(id, "unknown")
            val request = VoiceProposal(id, "desktop", "")
            fun forward() {
                val spoken = admission.takeCorrection(SystemClock.elapsedRealtime()) ?: return receipt(id, "unknown")
                awaitingNewSpeech = true
                projectAdmission.reset()
                if (operation == "previous_stop_choice") {
                    val task = stopChoices.select(spoken, SystemClock.elapsedRealtime()) ?: return receipt(id, "unknown")
                    stopPrior(task, spoken) { receipt(id, it) }
                } else {
                    if (VoiceMessageDraft.explicitChoice(spoken) > 0) return receipt(id, "unknown")
                    stopPrior(null, spoken) { receipt(id, it) }
                }
            }
            if (projectAdmission.awaitingFinal) waitForFinal(request, { receipt(id, "unknown") }, ::forward)
            else forward()
            return
        }
        if (operation == "previous_status" || operation == "previous_replay") {
            if (payload.has("proposal_id") || payload.has("reference") || payload.has("goal") || readingPrior)
                return receipt(id, "unknown")
            return priorTasks(operation == "previous_replay", payload.opt("file_status_v1") == true,
                payload.opt("status_probe_v1") == true) { receipt(id, it) }
        }
        val token = (payload.opt("proposal_id") as? String)?.takeIf(validId::matches) ?: return receipt(id, "unknown")
        if (operation == "revise") {
            val turn = progress.desktopTurn(token)
            if (turn != null && VoiceTaskRoute.isDirect(turn)) {
                if (turn != payload.opt("direct_turn_id")) return receipt(id, "not_editable")
                return reviseDirect(id, token, turn) { receipt(id, "not_editable") }
            }
            val goal = payload.opt("goal") as? String ?: return receipt(id, "unknown")
            return receipt(id, when {
                requestRevision(token, goal) -> "edit_review"
                replaceRunning(token, goal) -> "replace_review"
                else -> "not_editable"
            })
        }
        // A second review may own focus while another computer task is still running.
        if (operation == "status" && (meeting.window?.decorView?.hasWindowFocus() == true ||
                review?.window?.decorView?.hasWindowFocus() == true)) {
            val reviewing = (liveQuestion as? VoiceExcerptQuestion)?.item?.token == token ||
                pending?.token == token && pending?.target == "desktop" && review?.isShowing == true
            fun local() = if (reviewing) "review" else reviewStates[token] ?:
                progress.desktopStatus(token, mailStatus = payload.opt("mail_status_v1") == true,
                    projectStatus = payload.opt("project_status_v1") == true,
                    partialStatus = payload.opt("partial_reply_v1") == true,
                    fileStatus = payload.opt("file_status_v1") == true)
            val turn = progress.probeTurn(token)
            if (turn == null || reviewing || payload.opt("status_probe_v1") != true) return receipt(id, local())
            val destination = link.inboxDestination ?: return receipt(id, "unknown")
            if (!link.desktopExecutorGranted) return receipt(id, "unknown")
            host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
                val observed = AndroidAgentRemoteRecovery.voiceProgress(host, conversation, turn, destination)
                if (closed) return@launch
                if (!available() || meeting.microphoneOff || !link.desktopExecutorGranted ||
                    link.inboxDestination != destination) return@launch receipt(id, "unknown")
                // The result or a stop may have arrived while the read-only query was in flight.
                receipt(id, progress.checkedStatus(token, turn, local(), observed))
            }
            return
        }
        if (operation == "stop" && pending?.token == token && finalWait != null &&
            progress.desktopTurn(token)?.let { VoiceTaskRoute.isDirect(it) } == true) cancelFinalWait()
        if (pending != null || meeting.window?.decorView?.hasWindowFocus() != true) return receipt(id, "unknown")
        val state = when (operation) {
            "phone_result" -> {
                if (payload.has("goal") || payload.has("reference")) return receipt(id, "unknown")
                val saved = progress.phoneReceipt(token) ?: return receipt(id,
                    if (progress.phonePending(token)) "phone_result_pending" else "unknown")
                val text = host.getString(R.string.voice_phone_result_previous, saved.text)
                if (speech?.offer("phone-result:" + id, text, replay = true) {
                        available() && !meeting.microphoneOff && liveQuestion == null &&
                            meeting.window?.decorView?.hasWindowFocus() == true && progress.phoneReceipt(token) === saved
                    } == true) "phone_result_queued" else "unknown"
            }
            "stop" -> {
                val turn = progress.desktopTurn(token)
                if (turn != null && VoiceTaskRoute.isDirect(turn)) {
                    val stop = stopAction(token) ?: return receipt(id, "unknown")
                    stop()
                    "stop_requested"
                } else if (requestStop(token)) "stop_review" else "unknown"
            }
            "replay" -> {
                val reply = progress.desktopReply(token)
                if (reply != null && speech?.codexReply(reply.token, reply.text, replay = true) == true)
                    "replay_queued" else "unknown"
            }
            else -> "unknown"
        }
        receipt(id, state)
    }

    private fun priorAvailable(destination: InboxDestination): Boolean {
        if (!available() || meeting.microphoneOff || pending != null || retiring != null || !link.desktopExecutorGranted ||
            link.inboxDestination != destination) return false
        val chat = host.agentTranscriptStore.conversation(conversation) ?: return false
        return chat.id == conversation && VoicePriorTask.allowed(chat)
    }

    private suspend fun checkPrior(task: VoicePriorTask, destination: InboxDestination): VoicePriorTask? {
        if (!task.needsProgress()) return task
        val observed = AndroidAgentRemoteRecovery.voiceProgress(host, conversation, task.turn, destination)
        // Read again after the round trip; never replace a just-arrived answer with an older stage.
        val latest = VoicePriorTask.load(host, host.agentTranscriptStore, conversation, task.turn, destination,
            read = false, inspectFiles = true)?.first ?: return null
        return latest.verifiedBy(observed)
    }

    private fun stopPrior(selected: VoicePriorTask?, spoken: String, receipt: (String) -> Unit) {
        val destination = link.inboxDestination ?: return receipt("unknown")
        fun ready() = priorAvailable(destination) && link.directCodex && liveQuestion == null &&
            controlReview == null && !meeting.restoringMicrophone && meeting.window?.decorView?.hasWindowFocus() == true
        if (readingPrior || !ready()) return receipt("unknown")
        stopChoices.clear()
        val generation = ++priorGeneration
        val deadline = SystemClock.elapsedRealtime() + 5_500
        val excluded = currentTurns.toSet()
        readingPrior = true
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            fun current() = generation == priorGeneration && SystemClock.elapsedRealtime() < deadline &&
                ready() && currentTurns == excluded && awaitingNewSpeech
            try {
                val store = host.agentTranscriptStore
                val task = if (selected != null) selected else {
                    val (ids, previews) = withContext(Dispatchers.IO) {
                        val ids = store.recentVoiceTurnIds(conversation).filter {
                            VoiceTaskRoute.isDirect(it) && it !in excluded
                        }
                        ids to ids.mapNotNull {
                            check(SystemClock.elapsedRealtime() < deadline)
                            VoicePriorTask.load(host, store, conversation, it, destination, read = false)?.first
                        }
                    }
                    if (!current()) return@launch receipt("unknown")
                    val single = stopChoices.automatic(ids, previews, excluded.any { VoiceTaskRoute.isDirect(it) }, spoken)
                    if (single == null) {
                        val choices = previews.filter { it.stopCandidate() && it.turn !in priorStops }
                        if (choices.isEmpty()) return@launch receipt(if (previews.isEmpty()) "prior_none" else "prior_inactive")
                        stopChoices.present(choices, SystemClock.elapsedRealtime())
                        val formatter = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                            java.text.DateFormat.MEDIUM)
                        choices.forEachIndexed { index, row ->
                            val title = formatter.format(java.util.Date(row.at)) + "\n" + taskTitle(row.goal)
                            meeting.showTaskStatus("prior:" + row.turn,
                                host.getString(R.string.voice_prior_stop_option, index + 1, title),
                                R.string.voice_prior_stop_choices)
                        }
                        return@launch receipt("prior_stop_select")
                    }
                    single
                }
                if (!current() || task.turn in currentTurns) return@launch receipt("unknown")
                if (task.turn in priorStops) return@launch receipt("stop_requested")
                val latest = withContext(Dispatchers.IO) { checkPrior(task, destination) }
                if (!current() || latest == null) return@launch receipt("unknown")
                val proof = latest.stopProofFor(task)
                if (proof == null) {
                    showPriorTask(destination, latest, null)
                    return@launch receipt(if (latest.checked && !latest.stopCandidate()) "prior_inactive" else "unknown")
                }
                priorStops[task.turn] = latest
                val queued = withContext(Dispatchers.IO) {
                    runCatching {
                        SystemClock.elapsedRealtime() < deadline && VoiceDesktopStop.requestDirect(
                            host, conversation, task.turn, proof)
                    }.getOrDefault(false)
                }
                if (!queued) priorStops.remove(task.turn, latest)
                if (closed || generation != priorGeneration) return@launch
                if (ready() && priorStops[task.turn] === latest)
                    meeting.showTaskStatus("prior:" + task.turn, taskTitle(task.goal), R.string.voice_desktop_stop_requested)
                receipt(if (queued) "stop_requested" else "unknown")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!closed && generation == priorGeneration) receipt("unknown")
            } finally {
                if (generation == priorGeneration) readingPrior = false
            }
        }
    }

    private fun refreshPriorStop(turn: String) {
        val task = priorStops[turn] ?: return
        val destination = link.inboxDestination ?: return
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val latest = withContext(Dispatchers.IO) {
                runCatching { VoicePriorTask.load(host, host.agentTranscriptStore, conversation, turn,
                    destination, read = false)?.first }.getOrNull()
            } ?: return@launch
            val observed = latest.observation ?: return@launch
            if (closed || observed.version.generation != task.observation?.version?.generation ||
                latest.at != task.at || latest.goal != task.goal || !priorAvailable(destination)) return@launch
            val message = when {
                observed.terminal -> {
                    if (priorStops.remove(turn) == null) return@launch
                    showPriorTask(destination, latest, null)
                    latest.summary(host)
                }
                observed.state == VoicePriorTask.State.STOP && task.state != observed.state &&
                    priorStops.replace(turn, task, latest) -> {
                    meeting.showTaskStatus("prior:" + turn, taskTitle(task.goal), R.string.voice_desktop_stop_received)
                    host.getString(R.string.voice_desktop_stop_received)
                }
                else -> return@launch
            }
            speech?.offer("prior-stop:" + turn + ":" + observed.state.wire, message) { priorAvailable(destination) }
        }
    }

    private fun priorTasks(replay: Boolean, fileStatus: Boolean, probe: Boolean, receipt: (String) -> Unit) {
        val destination = link.inboxDestination ?: return receipt("unknown")
        if (!priorAvailable(destination) || meeting.window?.decorView?.hasWindowFocus() != true)
            return receipt("unknown")
        val generation = ++priorGeneration
        val excluded = currentTurns.toSet()
        val deadline = SystemClock.elapsedRealtime() + 7_000
        readingPrior = true
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val tasks = withContext(Dispatchers.IO) {
                runCatching {
                    val store = host.agentTranscriptStore
                    val previews = store.recentVoiceTurnIds(conversation).filterNot { it in excluded }.mapNotNull { turn ->
                        check(SystemClock.elapsedRealtime() < deadline)
                        VoicePriorTask.load(host, store, conversation, turn, destination, read = false)?.first
                    }
                    val single = previews.singleOrNull()
                    if (replay || single == null || !VoiceTaskRoute.isDirect(single.turn)) previews
                    else if (probe && single.needsProgress()) listOfNotNull(checkPrior(single, destination))
                    else listOfNotNull(VoicePriorTask.load(host, store, conversation, single.turn,
                        destination, read = false, inspectFiles = true)?.first)
                }.getOrNull()
            }
            if (generation != priorGeneration || closed) return@launch
            readingPrior = false
            if (tasks == null || !priorAvailable(destination) || SystemClock.elapsedRealtime() >= deadline ||
                controlReview != null || meeting.window?.decorView?.hasWindowFocus() != true)
                return@launch receipt("unknown")
            if (tasks.isEmpty()) return@launch receipt("prior_none")
            if (!replay && tasks.size == 1) {
                val task = tasks.single()
                showPriorTask(destination, task, null)
                return@launch receipt(task.statusWire(fileStatus, probe))
            }
            showPriorPicker(destination, tasks, replay, probe)
            receipt("prior_choose")
        }
    }

    // A progress row is not a second copy of the spoken mailbox or query filters.
    private fun taskTitle(goal: String): String =
        if (VoiceDelegationLexicon.mailTask.containsMatchIn(goal)) host.getString(R.string.voice_mail_task) else goal

    private fun showPriorPicker(destination: InboxDestination, tasks: List<VoicePriorTask>, replay: Boolean, probe: Boolean) {
        val formatter = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM)
        val items = tasks.mapIndexed { index, task ->
            (index + 1).toString() + ". " + formatter.format(java.util.Date(task.at)) + "\n" +
                taskTitle(task.goal) + "\n" + task.summary(host)
        }
        val dialog = AlertDialog.Builder(host)
            .setTitle(if (replay) R.string.voice_prior_replay else R.string.voice_prior_choose)
            .setAdapter(VoiceReviewChoices(host, items), null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        val deadline = SystemClock.elapsedRealtime() + 20_000
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { if (controlReview === dialog) dismissControlReview() }
        controlReview = dialog
        dialog.show()
        dialog.listView.filterTouchesWhenObscured = true
        dialog.listView.setOnItemClickListener { _, _, position, _ ->
            val task = tasks.getOrNull(position) ?: return@setOnItemClickListener
            if (controlReview !== dialog || dialog.window?.decorView?.hasWindowFocus() != true ||
                SystemClock.elapsedRealtime() >= deadline || !priorAvailable(destination)) return@setOnItemClickListener
            dismissControlReview()
            readPrior(destination, task, replay, probe)
        }
        host.handler.postDelayed(expireControl, 20_000)
    }

    private fun showPriorTask(destination: InboxDestination, task: VoicePriorTask, body: String?) {
        val repeat: (() -> Unit)? = if (!task.hasReply || speech == null) null else fun() {
            if (!readingPrior && controlReview == null && priorAvailable(destination) &&
                meeting.window?.decorView?.hasWindowFocus() == true) readPrior(destination, task, true)
        }
        val text = buildString {
            append(taskTitle(task.goal)).append('\n').append(task.summary(host))
            if (body != null) append("\n\n").append(body)
        }
        meeting.showTaskStatus("prior:" + task.turn, text, R.string.voice_prior_title, replay = repeat)
    }

    private fun readPrior(destination: InboxDestination, selected: VoicePriorTask, replay: Boolean, probe: Boolean = false) {
        val generation = ++priorGeneration
        val deadline = SystemClock.elapsedRealtime() + 6_000
        readingPrior = true
        host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val pair = VoicePriorTask.load(host, host.agentTranscriptStore, conversation, selected.turn,
                        destination, read = replay, inspectFiles = true) ?: return@runCatching null
                    if (replay || !probe) pair else checkPrior(pair.first, destination)?.let { it to null }
                }.getOrNull()
            }
            // Dismissing the picker restores window focus asynchronously. Never defer playback to a later visit.
            val focusDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 450)
            while (!closed && generation == priorGeneration && SystemClock.elapsedRealtime() < focusDeadline &&
                meeting.window?.decorView?.hasWindowFocus() != true) delay(30)
            if (generation != priorGeneration || closed) return@launch
            readingPrior = false
            if (SystemClock.elapsedRealtime() >= deadline || meeting.window?.decorView?.hasWindowFocus() != true ||
                !priorAvailable(destination) || controlReview != null) return@launch
            if (result == null || result.first.goal != selected.goal || result.first.at != selected.at) {
                Toast.makeText(host, R.string.voice_desktop_unknown, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val (task, answer) = result
            showPriorTask(destination, task, answer)
            val message = when {
                !replay -> task.summary(host)
                answer == null -> host.getString(R.string.voice_prior_missing, task.summary(host))
                task.state == VoicePriorTask.State.REPLY -> answer
                else -> task.summary(host) + "\n" + answer
            }
            speech?.offer("prior:" + task.turn, message, replay = true) { priorAvailable(destination) }
        }
    }

    private fun requestRevision(token: String, goal: String): Boolean {
        val item = pending?.takeIf { it.token == token } ?: return false
        val revised = item.corrected(goal) ?: return false
        val draft = editableDraft ?: return false
        val original = draft.draftGoal ?: return false
        val parent = review ?: return false
        if (original == revised.goal || !parent.isShowing || parent.window?.decorView?.hasWindowFocus() != true)
            return false
        return reviewControl(R.string.voice_desktop_edit,
            host.getString(R.string.voice_desktop_edit_review, link.label, original, revised.goal)) {
            if (review === parent && parent.isShowing && pending == item && editableDraft === draft)
                draft.applyCorrection(original, revised.goal)
        }
    }

    private fun replaceRunning(token: String, goal: String): Boolean {
        if (pending != null || meeting.window?.decorView?.hasWindowFocus() != true) return false
        val turn = progress.desktopTurn(token) ?: return false
        val destination = editableTurns[turn] ?: return false
        val flag = stopFlags[token] ?: return false
        val original = progress.desktopGoal(token) ?: return false
        val updated = VoiceProposal(token, "desktop", original).corrected(goal) ?: return false
        if (updated.goal == original) return false
        fun sameOwner() = available() && !meeting.microphoneOff && link.desktopExecutorGranted &&
            link.inboxDestination == destination && progress.revisable(token, turn) && !flag.get()
        if (!sameOwner()) return false
        val message = host.getString(R.string.voice_desktop_replace_review, link.label, original, updated.goal)
        return reviewControl(R.string.voice_desktop_replace, message) {
            if (!sameOwner() || pending != null || retiring != null) return@reviewControl
            retiring = turn
            AgentTurnReceipt.retireDesktopPlan(host, conversation, turn, destination) { retired ->
                retiring = null
                if (!retired) {
                    if (available()) {
                        Toast.makeText(host, R.string.voice_desktop_keep_original, Toast.LENGTH_LONG).show()
                        link.taskStatus(token, "revision_refused")
                    }
                    return@retireDesktopPlan
                }
                val canReplace = sameOwner() && pending == null && progress.detachForRevision(token, turn)
                if (progress.desktopTurn(token) == turn || canReplace) {
                    if (flag.compareAndSet(false, true)) cancelWorker(turn)
                }
                editableTurns.remove(turn)
                stopFlags.remove(token)
                if (!canReplace) {
                    if (!closed && progress.desktopTurn(token) == turn) {
                        progress.stopDesktop(turn)
                        publishProgress()
                    }
                    if (available()) Toast.makeText(host, R.string.voice_desktop_no_replacement, Toast.LENGTH_LONG).show()
                    return@retireDesktopPlan
                }
                pending = updated
                replacement = token
                enqueue(updated, emptyList(), null)
            }
        }
    }

    private fun reviseDirect(id: String, token: String, turn: String, reject: () -> Unit) {
        if (pending != null || !projectAdmission.hasInput || awaitingNewSpeech) return reject()
        val request = VoiceProposal(token, "desktop", progress.desktopGoal(token) ?: return reject())
        fun forward() {
            val stopped = stopFlags[token] ?: return reject()
            val contact = link.teamContact ?: return reject()
            if (!available() || liveQuestion != null || meeting.microphoneOff || meeting.restoringMicrophone ||
                meeting.window?.decorView?.hasWindowFocus() != true || !link.directCodex || !link.desktopExecutorGranted ||
                turn !in currentTurns || stopped.get() || !progress.canClarify(token, turn) ||
                projectAdmission.applies(request)) return reject()
            val phrase = admission.takeCorrection(SystemClock.elapsedRealtime()) ?: return reject()
            awaitingNewSpeech = true
            projectAdmission.reset()
            val delivery = VoiceTaskRoute.delivery(conversation, turn, contact)
            // Only the Desktop's matching turn/steer result can acknowledge delivery.
            if (!link.revise(id, token, delivery, phrase, stopped)) reject()
        }
        if (projectAdmission.awaitingFinal) waitForFinal(request, reject, ::forward) else forward()
    }

    private fun requestStop(token: String): Boolean {
        val goal = progress.desktopGoal(token) ?: return false
        val stop = stopAction(token) ?: return false
        return reviewControl(R.string.voice_desktop_stop,
            host.getString(R.string.voice_desktop_stop_review, link.label, taskTitle(goal))) {
            if (progress.desktopGoal(token) == goal) stop()
        }
    }

    private fun reviewControl(action: Int, message: String, accept: () -> Unit): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        val dialog = AlertDialog.Builder(host)
            .setTitle(action)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(action, null)
            .create()
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            if (controlReview === dialog) dismissControlReview()
        }
        controlReview = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (controlReview !== dialog) return@setOnClickListener
                if (dialog.window?.decorView?.hasWindowFocus() == true &&
                    SystemClock.elapsedRealtime() < deadline && available()) accept()
                dismissControlReview()
            }
        }
        host.handler.postDelayed(expireControl, 20_000)
        return true
    }

    private fun dismissControlReview() {
        host.handler.removeCallbacks(expireControl)
        val dialog = controlReview
        controlReview = null
        dialog?.dismiss()
    }

    fun clarification(payload: JSONObject) {
        val token = payload.opt("proposal_id") as? String ?: return
        val request = payload.opt("question_id") as? String ?: return
        if (!request.matches(Regex("[0-9a-f]{32}"))) return
        if (payload.optString("op") == "task_question_closed") {
            if (seenQuestions.size < 512) seenQuestions.add(request)
            val current = liveQuestion as? VoiceTaskClarification
            if (current?.requestId == request && current.token == token) current.closeFromDesktop()
            return
        }
        val turn = progress.desktopTurn(token) ?: return
        if (!link.directCodex || !progress.canClarify(token, turn) || stopFlags[token]?.get() != false || turn !in currentTurns ||
            turn != payload.opt("turn_id") || request in seenQuestions || seenQuestions.size >= 512) return
        val contact = link.teamContact ?: return
        if (VoiceTaskRoute.delivery(conversation, turn, contact).taskId != payload.opt("task_id")) return
        val text = payload.opt("question") as? String ?: return
        if (text.isBlank() || text.length > 240 || text.any { it.isISOControl() }) return
        val destination = link.inboxDestination ?: return
        seenQuestions.add(request)
        val prompt = VoiceTaskClarification(turn, destination, host.getString(R.string.voice_caller_question, text),
            SystemClock.elapsedRealtime() + 48_000L, token, request)
        if (askLive(prompt) != null) link.answer(token, request, null)
    }

    private fun questionProblem(review: VoiceTurnQuestion): VoiceMailReview.Decision? = when {
        closed || host.isFinishing || host.isDestroyed || host.runtimePlaintextCleared || !meeting.chat ||
            review.turn !in currentTurns -> VoiceMailReview.Decision.CALL_CHANGED
        review is VoiceTaskClarification && (!progress.canClarify(review.token, review.turn) ||
            stopFlags[review.token]?.get() != false) -> VoiceMailReview.Decision.CALL_CHANGED
        review is VoiceExcerptQuestion && (progress.answerTurn(review.parent) != review.turn ||
            !review.source.matches(review.parent, progress.answerBody(review.parent))) -> VoiceMailReview.Decision.CALL_CHANGED
        review is VoiceMailReview && !progress.canAskMail(review.turn) -> VoiceMailReview.Decision.CALL_CHANGED
        liveQuestion !== review && progress.awaitingClockWindow() -> {
            review.timing?.mark(VoiceMailReview.Stage.CLOCK_WAIT)
            VoiceMailReview.Decision.BUSY
        }
        (liveQuestion != null && liveQuestion !== review) || pending != null || controlReview != null || retiring != null ->
            VoiceMailReview.Decision.BUSY
        paused || !meeting.isShowing || meeting.window?.decorView?.hasWindowFocus() != true ||
            host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ->
            VoiceMailReview.Decision.NOT_VISIBLE
        !link.current() || !link.desktopExecutorGranted || link.inboxDestination != review.destination ->
            VoiceMailReview.Decision.TARGET_CHANGED
        !VoicePriorTask.allowed(host.agentTranscriptStore.activeConversation()) ->
            VoiceMailReview.Decision.READOUT_RESTRICTED
        meeting.repliesMuted || meeting.replyGain <= 0 -> VoiceMailReview.Decision.OUTPUT_OFF
        meeting.microphoneOff || meeting.restoringMicrophone -> VoiceMailReview.Decision.MIC_OFF
        else -> null
    }

    // null means that this specific question is queued, not that access was granted.
    fun askMail(review: VoiceMailReview) = askLive(review)

    private fun askLive(review: VoiceTurnQuestion): VoiceMailReview.Decision? {
        val reader = speech ?: return VoiceMailReview.Decision.PLAYBACK_FAILED
        if (review.result != null || review.expired(SystemClock.elapsedRealtime())) return VoiceMailReview.Decision.EXPIRED
        if (liveQuestion === review) return null
        val key = "question:" + review.id
        questionProblem(review)?.let { reason ->
            if (reason == VoiceMailReview.Decision.MIC_OFF && meeting.microphoneOff)
                reader.offer("$key:mic", host.getString(R.string.voice_mail_unmute)) {
                    review.result == null && meeting.microphoneOff && questionProblem(review) == VoiceMailReview.Decision.MIC_OFF
                }
            return reason
        }
        liveQuestion = review
        admission.clear()
        awaitingNewSpeech = true
        if (review is VoiceTaskClarification) {
            progress.desktop(review.turn, R.string.voice_caller_waiting)
            publishProgress()
        } else if (review is VoiceMailReview) progress.mailReview(review.turn, true)
        // The question and its private filters go only to offline speech, never to caption rows.
        if (!reader.offer(key, review.question, review = review) {
                liveQuestion === review && review.result == null && questionProblem(review) == null
            }) review.abort(VoiceMailReview.Decision.PLAYBACK_FAILED)
        host.handler.post(object : Runnable {
            override fun run() {
                if (liveQuestion !== review) return
                val problem = questionProblem(review)
                if (problem != null) review.abort(problem)
                if (review.expired(SystemClock.elapsedRealtime())) review.abort(VoiceMailReview.Decision.EXPIRED)
                val decision = review.result
                if (decision == null) {
                    host.handler.postDelayed(this, 250)
                    return
                }
                liveQuestion = null
                if (review is VoiceTaskClarification) {
                    if (!review.closedByDesktop && problem == null && review.withdraw)
                        stopAction(review.token)?.invoke()
                    val reply = review.reply.takeIf { !review.closedByDesktop && problem == null &&
                        decision == VoiceMailReview.Decision.REPLIED }
                    if (stopFlags[review.token]?.get() == false && progress.canClarify(review.token, review.turn)) {
                        if (!review.closedByDesktop) link.answer(review.token, review.requestId, reply)
                        progress.desktop(review.turn, if (reply != null) R.string.voice_caller_replied
                            else R.string.agent_status_waiting_response)
                        publishProgress()
                    }
                } else if (review is VoiceMailReview) progress.mailReview(review.turn, false)
                // The terminal task receipt owns the single outcome announcement.
                reader.releaseReview(review)
                if (review is VoiceExcerptQuestion) finishExcerpt(review, decision, problem)
            }
        })
        return null
    }

    fun mailAnswer(value: String) {
        val review = liveQuestion ?: return
        questionProblem(review)?.let { return review.abort(it) }
        val data = runCatching { org.json.JSONArray(value.take(512)) }.getOrNull() ?: return
        if (data.length() == 2 && data.opt(0) is String && data.opt(1) is String)
            review.answer(data.getString(0), data.getString(1), SystemClock.elapsedRealtime())
    }

    fun pendingInput(segment: String) {
        if (!available() || meeting.microphoneOff || liveQuestion != null) return
        val replacing = admission.waitingForCaption || projectAdmission.hasInput
        if (!admission.pendingInput(segment, SystemClock.elapsedRealtime())) return
        if (replacing) cancelFinalWait()
        projectAdmission.reset()
    }

    fun spokenInput(segment: String = "") {
        if (available() && !meeting.microphoneOff && liveQuestion == null) {
            val now = SystemClock.elapsedRealtime()
            if (!admission.spoken(now, segment)) cancelFinalWait()
            awaitingNewSpeech = false
            projectAdmission.reset(now)
        }
    }

    fun desktopCaption(text: String) {
        if (!available() || meeting.microphoneOff || liveQuestion != null || awaitingNewSpeech) return
        admission.desktopCaption(text)
        val item = pending ?: return
        if (waitingForProposal && (admission.ordinaryDesktop(item, SystemClock.elapsedRealtime()) ||
                item.resultOf != null && admission.followupText(SystemClock.elapsedRealtime()) != null))
            finalWait?.run()
    }

    fun projectFinal(text: String) {
        if (available() && !meeting.microphoneOff && liveQuestion == null) {
            projectAdmission.finish(text)
            admission.clockFinal(text)
            if (!projectAdmission.awaitingFinal) finalWait?.run()
        }
    }

    fun microphoneLost() {
        awaitingNewSpeech = true
        clearSpokenInput()
    }

    fun outputSilenced() {
        liveQuestion?.let { it.abort(VoiceMailReview.Decision.OUTPUT_OFF) }
    }

    fun clearSpokenInput() {
        stopChoices.clear()
        cancelFinalWait()
        liveQuestion?.let { it.abort(questionProblem(it) ?: VoiceMailReview.Decision.UNAVAILABLE) }
        admission.clear()
        projectAdmission.reset()
    }

    private fun cancelFinalWait() {
        val wait = finalWait ?: return
        waitingForProposal = false
        host.handler.removeCallbacks(wait)
        finalWait = null
        pending = null
        val reject = finalReject
        finalReject = null
        reject?.invoke()
    }

    // Signalling and final ASR arrive independently. A final can release this wait
    // immediately; a later utterance, mute or call change must invalidate it instead.
    private fun waitForFinal(item: VoiceProposal, reject: () -> Unit, next: () -> Unit, proposal: Boolean = false) {
        pending = item
        waitingForProposal = proposal
        finalReject = reject
        val wait = object : Runnable {
            override fun run() {
                if (finalWait !== this || pending !== item) return
                finalWait = null
                waitingForProposal = false
                finalReject = null
                host.handler.removeCallbacks(this)
                pending = null
                if (available() && liveQuestion == null && !meeting.microphoneOff && !awaitingNewSpeech) next()
                else reject()
            }
        }
        finalWait = wait
        host.handler.postDelayed(wait, if (proposal && item.target != "phone") 5_000L else 1800L)
    }

    fun offer(payload: JSONObject) {
        val item = VoiceProposal.parse(payload) ?: return
        stopChoices.clear()
        if (!seen.add(item.token)) return
        val ticket = payload.opt("project_ticket_v1") as? String
        // Older peers can ask for a reviewed phone attachment or an excerpt. Never
        // silently disclose either to emulate the new in-call result protocol.
        val legacyMaterial = !link.replyContext && (item.resultOf != null || item.needsDisplay ||
            link.draft.isNotEmpty() && VoiceDelegationLexicon.mentionsDraft.containsMatchIn(item.goal))
        if (item.target != "phone" && !legacyMaterial && !payload.has("inbox_schedule") &&
            !(item.target == "agent" && admission.schedule(item) != null)) {
            if (closed || !meeting.chat || host.runtimePlaintextCleared || !link.current())
                return rejectProposal(item, R.string.voice_task_route_lost)
            val request = item.copy(target = "desktop")
            if (blockedByPairing(request, null)) return
            val existingChat = payload.opt("project_only_v2") == true
            if (existingChat || projectAdmission.applies(request) || projectAdmission.query(request)) {
                if (!existingChat || ticket == null || projectAdmission.query(request))
                    return rejectProposal(request, R.string.voice_project_link_missing)
                if (pending != null) return rejectProposal(request, R.string.voice_project_repeat)
                val target = payload.optString("project_target")
                val answer = payload.opt("project_answer") == true
                if (projectAdmission.awaitingFinal)
                    return waitForFinal(request, { rejectProposal(request, R.string.voice_project_repeat) },
                        { offerProject(request, ticket, target, answer) }, proposal = true)
                return offerProject(request, ticket, target, answer)
            }
            if (!link.directCodex) return rejectProposal(request, R.string.voice_desktop_upgrade)
            // The live result reader handles questions locally to the call. Never
            // turn a stale legacy result lookup into a fresh computer execution.
            if (request.resultOf != null) return rejectProposal(request, R.string.voice_question_missing)
            return enqueue(request, emptyList(), null, relay = true)
        }
        if (!available() || pending != null || controlReview != null || retiring != null || liveQuestion != null || awaitingNewSpeech)
            return link.taskStatus(item.token, "declined")
        if (payload.has("inbox_schedule")) return link.taskStatus(item.token, "declined")
        fun route() {
            // Re-evaluate *after* the final caption. Never let a shorthand proposal
            // fall through to ordinary execution when the caller named an old project.
            if (projectAdmission.applies(item)) {
                val request = item.copy(target = "desktop")
                if (!blockedByPairing(request, null)) offerProject(request, ticket)
            } else if (projectAdmission.unsafeFallback(item)) {
                rejectProposal(item, R.string.voice_project_repeat)
            } else offerOrdinary(item)
        }
        if (projectAdmission.awaitingFinal && item.resultOf != null && admission.followupText(SystemClock.elapsedRealtime()) == null)
            return waitForFinal(item, { rejectProposal(item, R.string.voice_question_unsent) }, ::route, proposal = true)
        if (projectAdmission.awaitingFinal && item.resultOf == null) {
            val block = admission.desktopBlock(item, SystemClock.elapsedRealtime())
            if (block != null && block != VoiceTaskAdmission.DesktopBlock.EXPIRED)
                return waitForFinal(item, { link.taskStatus(item.token, "declined") }, ::route, proposal = true)
        }
        route()
    }

    private fun offerOrdinary(offered: VoiceProposal) {
        val now = SystemClock.elapsedRealtime()
        admission.schedule(offered)?.let { original ->
            if (offered.needsDisplay || offered.target == "desktop" ||
                !VoiceScheduleBinding.eligiblePrompt(original))
                return rejectProposal(offered, R.string.voice_schedule_scope)
            return offerSchedule(offered.copy(goal = original))
        }
        val item = if (offered.target == "phone") admission.bindTimerControl(offered, now)
            else offered.copy(target = "desktop")
        val question = item.resultOf != null
        val pdf = if (question) null else VoicePdfDownload.offer(item)
        if (blockedByPairing(item, pdf)) return
        if (item.target == "desktop" && !question && pdf == null && !link.directCodex)
            return rejectProposal(item, R.string.voice_desktop_upgrade)
        if (question) return askExcerpt(item, now)
        if (pdf == null && !meeting.microphoneOff) {
            when (admission.decide(item, SystemClock.elapsedRealtime(), link.draft.isNotEmpty(),
                meeting.window?.decorView?.hasWindowFocus() == true)) {
                VoiceTaskAdmission.Decision.DIRECT -> {
                    pending = item
                    return enqueue(item, emptyList(), null)
                }
                VoiceTaskAdmission.Decision.DUPLICATE -> return link.taskStatus(item.token, "declined")
                VoiceTaskAdmission.Decision.REVIEW -> Unit
            }
        }
        if (pdf == null && item.target == "desktop" && !item.needsDisplay &&
            (link.draft.isEmpty() || !VoiceDelegationLexicon.mentionsDraft.containsMatchIn(item.goal)))
            return rejectProposal(item, when {
                meeting.microphoneOff || meeting.restoringMicrophone -> R.string.voice_task_mic
                meeting.window?.decorView?.hasWindowFocus() != true -> R.string.voice_task_focus
                else -> {
                    val block = admission.desktopBlock(item, SystemClock.elapsedRealtime())
                    android.util.Log.i("GalaxySSIVoiceTask", "handoff=declined reason=" + (block?.name ?: "UNAVAILABLE") +
                        " pendingCaption=" + admission.waitingForCaption)
                    when (block) {
                        VoiceTaskAdmission.DesktopBlock.NO_INPUT -> if (admission.waitingForCaption)
                            R.string.voice_task_incomplete else R.string.voice_task_no_input
                        VoiceTaskAdmission.DesktopBlock.EXPIRED -> R.string.voice_task_expired
                        VoiceTaskAdmission.DesktopBlock.SCOPE -> R.string.voice_task_scope
                        else -> R.string.voice_task_incomplete
                    }
                }
            })
        showDraft(item, pdf)
    }

    private fun askExcerpt(item: VoiceProposal, now: Long) {
        val parent = requireNotNull(item.resultOf)
        val turn = progress.answerTurn(parent) ?: return rejectProposal(item, R.string.voice_question_missing)
        val source = progress.answerBody(parent)?.let { VoiceResultSelection(parent, it) }
            ?.takeIf { it.rows.isNotEmpty() } ?: return rejectProposal(item, R.string.voice_question_missing)
        val destination = link.inboxDestination ?: return rejectProposal(item, R.string.voice_question_unsent)
        val text = admission.followupText(now) ?: return rejectProposal(item, R.string.voice_question_unsent)
        val number = progress.answerNumber(turn)
        val prompt = VoiceExcerptQuestion(turn, destination,
            host.getString(R.string.voice_question_spoken, number, source.rows.size), now + 60_000L,
            item.copy(goal = text), source)
        if (askLive(prompt) != null) return rejectProposal(item, R.string.voice_question_unsent)
        meeting.showTaskStatus(item.token, host.getString(R.string.voice_question_summary, number, source.rows.size),
            R.string.voice_question_wait, select = {
                // A tap opens the protected picker only. It cannot select or send any text.
                if (liveQuestion === prompt && prompt.result == null && questionProblem(prompt) == null &&
                    !prompt.expired(SystemClock.elapsedRealtime())) {
                    prompt.abort()
                    liveQuestion = null
                    speech?.releaseReview(prompt)
                    showDraft(prompt.item, null, prompt)
                }
            })
    }

    private fun finishExcerpt(prompt: VoiceExcerptQuestion, decision: VoiceMailReview.Decision,
                              problem: VoiceMailReview.Decision?) {
        val item = prompt.item
        if (problem != null || decision != VoiceMailReview.Decision.REPLIED ||
            SystemClock.elapsedRealtime() >= prompt.deadline) {
            return rejectProposal(item, if (decision == VoiceMailReview.Decision.DECLINE)
                R.string.voice_question_cancelled else R.string.voice_question_unsent)
        }
        if (prompt.manual) return showDraft(item, null, prompt)
        val text = prompt.resolve(progress.answerBody(prompt.parent))
            ?: return rejectProposal(item, R.string.voice_question_unsent)
        pending = item
        enqueue(item, emptyList(), text)
    }

    private fun showDraft(item: VoiceProposal, pdf: VoicePdfDownload?, excerpt: VoiceExcerptQuestion? = null) {
        val source = excerpt?.source
        val question = source != null
        pending = item
        val label = when (item.target) {
            "phone" -> host.getString(R.string.agent_adapter_phone)
            "desktop" -> link.label
            else -> "Agent · " + link.label
        }
        val message = if (pdf == null) host.getString(R.string.voice_task_message, label, item.goal)
            else host.getString(R.string.voice_pdf_review, pdf.literal ?: host.getString(R.string.voice_pdf_selection))
        val draft = if (question || pdf != null || item.target == "phone") emptyList() else link.draft
        val choices = draft.filter { VoiceTaskFiles.valid(item.target, listOf(it), draft) }.take(10)
        val materials = source?.rows ?: if (item.needsDisplay && pdf?.literal == null) meeting.taskMaterials() else emptyList()
        val sensitive = question || materials.any { it.fromMinutes }
        if (item.needsDisplay && materials.isEmpty()) {
            meeting.showTaskStatus(item.token, taskTitle(item.goal), R.string.voice_material_missing)
            return dismissPending()
        }
        val desktopGoal = item.goal.takeIf { item.target == "desktop" && pdf == null }
        val files = if (choices.isEmpty() && materials.isEmpty() && desktopGoal == null) null
            else VoiceTaskFiles(host, message, link.label, choices, materials, item.needsDisplay, localOnly = pdf != null,
                desktopGoal = desktopGoal, question = question)
        val contact = link.teamContact
        val canUseTeam = !question && pdf == null && contact != null && item.target != "phone" && draft.isEmpty() && !item.needsDisplay
        val title = when {
            question -> R.string.voice_question_review
            pdf != null -> R.string.voice_pdf_confirm
            else -> R.string.voice_task_review
        }
        review = AlertDialog.Builder(host).setTitle(title)
            .apply { if (files == null) setMessage(message) else setView(files.view) }
            .apply { if (canUseTeam) setNeutralButton(R.string.voice_team_review, null) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> dismissPending() }
            .setOnCancelListener { dismissPending() }
            .setPositiveButton(if (pdf == null) R.string.agent_inline_approval_confirm else R.string.voice_pdf_confirm, null)
            .create().apply {
                if (sensitive) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            .also { it.show() }
        val dialog = requireNotNull(review)
        if (sensitive) dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        editableDraft = files?.takeIf { desktopGoal != null }
        fun reviewed(): VoiceProposal? {
            if (pending != item || review !== dialog || controlReview != null) return null
            if (excerpt != null && (SystemClock.elapsedRealtime() >= excerpt.deadline ||
                    link.inboxDestination != excerpt.destination || progress.answerTurn(excerpt.parent) != excerpt.turn))
                return null
            if (sensitive && (!available() || meeting.microphoneOff ||
                    dialog.window?.decorView?.hasWindowFocus() != true)) return null
            val revised = if (files == null) item else files.reviewed(item) ?: return null
            editableDraft = null
            pending = revised
            dialog.dismiss()
            return revised
        }
        if (canUseTeam && contact != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            reviewed()?.let { reviewTeam(it, contact) }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selected = files?.selectedText().orEmpty()
            val draftFiles = files?.selected().orEmpty()
            if (source != null && source.resolve(item.resultOf, item.resultOf?.let(progress::answerBody), selected) == null) {
                Toast.makeText(host, R.string.voice_question_select, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (item.needsDisplay && selected.isEmpty()) {
                Toast.makeText(host, R.string.voice_material_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (selected.isNotEmpty() && draftFiles.size >= 10) {
                Toast.makeText(host, R.string.voice_material_limit, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            reviewed()?.let { submit(it, draftFiles, selected, pdf, source) }
        }
        if (files != null) files.onMaterialChange { hasText ->
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = !hasText
            if (question) dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = hasText
        }
        if (question) dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        host.handler.postDelayed(expire, if (excerpt == null) 60_000L else
            (excerpt.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    }

    private fun rejectProposal(item: VoiceProposal, reason: Int) {
        link.taskStatus(item.token, "declined")
        reviewStates[item.token] = "not_approved"
        // Keep the rejection, but do not attribute an unsolicited project proposal to a file send.
        if (reason == R.string.voice_project_repeat &&
            projectAdmission.unrelatedToAttachmentSpeech(meeting.messages.lastAgentAttachmentAt)) return
        if (available()) {
            val message = host.getString(reason)
            meeting.showTaskStatus(item.token, message, R.string.agent_status_blocked)
            speech?.offer("proposal:" + item.token, message)
        }
    }

    private fun offerProject(item: VoiceProposal, ticket: String?, target: String? = null, answer: Boolean = false) {
        fun reject(reason: Int) = rejectProposal(item, reason)
        val route = link.projectRoute ?: return reject(R.string.voice_project_link_missing)
        if (ticket == null || !ticket.matches(Regex("[0-9a-f]{64}"))) return reject(R.string.voice_project_link_missing)
        val now = SystemClock.elapsedRealtime()
        val mode = host.mobileNativeAgent.safetySettings().taskExecutionMode
        val chat = host.agentTranscriptStore.activeConversation()
        if (!available() || liveQuestion != null || meeting.microphoneOff || awaitingNewSpeech || !link.desktopExecutorGranted ||
            meeting.window?.decorView?.hasWindowFocus() != true || !VoicePriorTask.allowed(chat) ||
            AgentTaskExecutionModePolicy.resolve(item.goal, mode).mode != AgentTaskExecutionMode.AUTO_COMPLETE ||
            !(if (target != null) projectAdmission.takeIntent(item, now, target, answer)
              else projectAdmission.take(item, now)) ||
            admission.decide(item, now, link.draft.isNotEmpty(), true) != VoiceTaskAdmission.Decision.DIRECT)
            return reject(R.string.voice_project_repeat)
        val turn = VoiceProjectTask.PREFIX + UUID.randomUUID()
        AgentTurnReceipt.begin(host, conversation, turn, AgentModelSelection(), voice = true, voiceRoute = route,
            allowVoiceRecall = true, projectProposal = item.token)
        progress.admit(turn, item)
        currentTurns.add(turn)
        stopFlags[item.token] = java.util.concurrent.atomic.AtomicBoolean()
        link.taskStatus(item.token, "submitted")
        VoiceProjectTask.run(host, host.agentTranscriptStore, conversation, turn, route, item, ticket)
        meeting.showTaskStatus(item.token, item.goal, R.string.agent_task_status_accepted, stop = stopAction(item.token))
    }

    private fun offerSchedule(item: VoiceProposal) {
        val route = link.projectRoute
        val command = VoiceScheduleBinding.command(item)
        if (command == null) return rejectProposal(item, R.string.voice_schedule_format)
        if (route == null || route.fingerprint.isBlank() || route.contact.isBlank() || route.desktop.isBlank() ||
            route.route.isBlank() || meeting.microphoneOff ||
            !VoicePriorTask.allowed(host.agentTranscriptStore.activeConversation()) ||
            item.target != "phone" && !link.desktopExecutorGranted)
            return rejectProposal(item, R.string.voice_schedule_unavailable)
        val pin = VoiceScheduleBinding(conversation, item.target, route.desktop, route.route,
            route.contact, AgentNativeJsonCodec.sha256(route.fingerprint))
        val device = if (pin.phone) host.getString(R.string.voice_schedule_phone)
            else link.label + " · " + host.getString(R.string.voice_schedule_computer)
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        pending = item
        val dialog = AlertDialog.Builder(host).setTitle(R.string.voice_schedule_review)
            .setMessage(listOf(command.scheduleText, command.prompt, device).joinToString("\n\n"))
            .setPositiveButton(R.string.common_save, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> dismissPending() }
            .setOnCancelListener { dismissPending() }.create()
        review = dialog
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (pending != item || review !== dialog || !available() || meeting.microphoneOff ||
                    dialog.window?.decorView?.hasWindowFocus() != true || SystemClock.elapsedRealtime() >= deadline ||
                    route != link.projectRoute) return@setOnClickListener
                host.handler.removeCallbacks(expire)
                review = null
                pending = null
                dialog.dismiss()
                val app = host.applicationContext
                host.agentSubmissionExecutor.execute {
                    val task = runCatching { pin.save(app, command) }.getOrNull()
                    if (task != null) runCatching {
                        AgentTranscriptStore(app).append(AgentTranscriptRole.ASSISTANT,
                            AppLanguage.wrap(app).getString(R.string.voice_schedule_saved),
                            dedupeKey = "voice-schedule:" + task.taskId + ":" + task.revision,
                            conversationId = conversation, taskId = task.taskId,
                            richOutputJson = ConversationScheduledTasks.richCard(AppLanguage.wrap(app), task))
                    }
                    host.handler.post {
                        if (closed) return@post
                        reviewStates[item.token] = if (task == null) "not_approved" else "scheduled"
                        if (task != null) progress.scheduled(task, item.token)
                        link.taskStatus(item.token, if (task == null) "declined" else "routine_saved")
                        if (available()) meeting.showTaskStatus(item.token, taskTitle(command.prompt),
                            if (task == null) R.string.voice_schedule_unavailable else R.string.voice_schedule_saved)
                    }
                }
            }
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
                    host.getString(route.effort.labelResource()), item.goal, host.collaborationSizeLabel(item.goal, null))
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
        if (item.target == "desktop") reviewStates[item.token] = "team_created"
        link.taskStatus(item.token, "submitted")
        meeting.showTaskStatus(item.token, taskTitle(item.goal), R.string.voice_team_started, id)
        host.handler.removeCallbacks(refreshTeams)
        host.handler.post(refreshTeams)
    }

    private fun blockedByPairing(item: VoiceProposal, pdf: VoicePdfDownload?): Boolean {
        if (item.target != "desktop" || pdf != null || link.desktopExecutorGranted) return false
        if (pending == item) {
            host.handler.removeCallbacks(expire)
            pending = null
            review = null
        }
        link.taskStatus(item.token, "declined")
        reviewStates[item.token] = "restricted"
        val reason = host.getString(R.string.voice_desktop_restricted)
        meeting.showTaskStatus(item.token, reason, R.string.agent_status_blocked)
        speech?.offer("restricted:" + item.token, reason)
        return true
    }

    private fun submit(item: VoiceProposal, files: List<AgentInputAttachment>, selected: List<MeetingTranscript.Written>,
                       pdf: VoicePdfDownload?, source: VoiceResultSelection?) {
        if (pending != item || review == null) return
        if (!available()) return dismissPending()
        if (blockedByPairing(item, pdf)) return
        val text = if (item.resultOf != null) {
            if (meeting.microphoneOff || files.isNotEmpty() || pdf != null) return dismissPending()
            source?.resolve(item.resultOf, progress.answerBody(item.resultOf), selected) ?: return dismissPending()
        } else meeting.reviewedMaterial(selected)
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
        enqueue(item, files, text)
    }

    private fun enqueue(item: VoiceProposal, files: List<AgentInputAttachment>, text: String?, relay: Boolean = false) {
        if (!relay) host.handler.postDelayed(expire, 10_000)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        // Release the dialog once admitted: hanging up must not cancel an independent Agent turn.
        var guard: (() -> Boolean)? = if (relay) null else ({
            pending != item || SystemClock.elapsedRealtime() >= deadline || !available()
        })
        val stopped = java.util.concurrent.atomic.AtomicBoolean()
        var accepted = false
        link.submit(item, files, text?.let(::VoiceWrittenInput),
            cancelled = { stopped.get() || guard?.invoke() == true },
            admitted = { turn ->
                accepted = true
                guard = null
                val revised = !relay && replacement == item.token
                if (!relay) {
                    pending = null
                    replacement = null
                    host.handler.removeCallbacks(expire)
                }
                progress.admit(turn, item)
                currentTurns.add(turn)
                if (revised) link.taskStatus(item.token, "replanned") else link.submitted(item.token, turn)
                if (item.target == "desktop" && VoiceTaskRoute.owns(turn)) {
                    stopFlags[item.token] = stopped
                    if (!VoiceTaskRoute.isDirect(turn) && item.resultOf == null && !item.needsDisplay && files.isEmpty() && text == null)
                        link.inboxDestination?.let { editableTurns[turn] = it }
                }
                meeting.showTaskStatus(item.token, taskTitle(item.goal),
                    if (relay) R.string.voice_task_submitted else R.string.agent_task_status_accepted,
                    stop = stopAction(item.token))
            }
        )
        // A direct paired submission creates its receipt synchronously, before the send worker runs.
        if (relay && !accepted) {
            link.taskStatus(item.token, "stopped")
            reviewStates[item.token] = "unknown"
            val message = host.getString(R.string.voice_task_submit_failed)
            meeting.showTaskStatus(item.token, message, R.string.agent_status_failed)
            speech?.offer("submit:" + item.token, message)
        }
    }

    private fun stopAction(token: String): (() -> Unit)? {
        val flag = stopFlags[token] ?: return null
        val turn = progress.desktopTurn(token) ?: return null
        return stop@{
            if (!available() || retiring == turn || progress.desktopTurn(token) != turn) return@stop
            // A failed control send may be retried, but the submission must stay cancelled.
            if (!flag.compareAndSet(false, true) &&
                !(VoiceTaskRoute.isDirect(turn) && progress.desktopStatus(token) == "unknown")) return@stop
            link.withdrawAnswer(token)
            (liveQuestion as? VoiceTaskClarification)?.takeIf { it.token == token }?.abort()
            progress.stopDesktop(turn)
            publishProgress()
            cancelWorker(turn)
        }
    }

    private fun cancelWorker(turn: String) {
        if (turn.startsWith(VoiceProjectTask.PREFIX)) return VoiceProjectTask.stop(host, conversation, turn)
        host.agentSubmissionExecutor.execute {
            runCatching {
                if (VoiceTaskRoute.isDirect(turn)) {
                    check(VoiceDesktopStop.requestDirect(host, conversation, turn))
                    return@runCatching
                }
                val supervisor = AgentTaskRuntime.supervisor(host)
                val workspace = supervisor.findWorkspace(turn) ?: return@runCatching
                check(workspace.conversationId == conversation)
                if (workspace.status.isTerminal) return@runCatching
                val active = host.activeAgentTurnForConversation(conversation, "", onlyTurnId = turn)
                if (active != null) host.cancelActiveAgentTurn(active, "voice-stop-$turn")
                else supervisor.cancelWorkspace(turn, "User stopped this voice task")
            }.onFailure {
                host.handler.post { onDesktop(conversation, turn, R.string.voice_desktop_unknown) }
            }
        }
    }

    private fun savePdf(item: VoiceProposal, pdf: VoicePdfDownload, text: String?) {
        val turn = "voice-pdf-" + UUID.randomUUID()
        val store = host.agentTranscriptStore
        val app = host.applicationContext
        link.taskStatus(item.token, "submitted")
        meeting.showTaskStatus(item.token, item.goal, R.string.voice_pdf_saving)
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
                    progress.localResult(turn, item, message, recorded && result?.downloaded == true, card)
                    publishProgress()
                }
                if (!host.isDestroyed && !host.isFinishing && !host.runtimePlaintextCleared &&
                    store.activeConversation().id == conversation) host.requestAgentTranscriptWindowRefresh(conversation)
            }
        }
    }

    private fun dismissPending() {
        cancelFinalWait()
        priorGeneration++
        stopChoices.clear()
        readingPrior = false
        editableDraft = null
        dismissControlReview()
        teamPermit = null
        host.handler.removeCallbacks(expire)
        val item = pending ?: return
        pending = null
        if (replacement == item.token) {
            replacement = null
            reviewStates[item.token] = "unknown"
            link.taskStatus(item.token, "unconfirmed")
            if (available()) meeting.showTaskStatus(item.token, taskTitle(item.goal), R.string.voice_desktop_no_replacement)
            return
        }
        if (review == null && !closed && !paused)
            Toast.makeText(host, R.string.voice_task_busy, Toast.LENGTH_SHORT).show()
        review?.dismiss()
        if (review != null && item.target == "desktop") reviewStates[item.token] = "not_approved"
        review = null
        link.taskStatus(item.token, "declined")
        if (item.resultOf != null && available()) meeting.showTaskStatus(item.token,
            host.getString(R.string.voice_question_unsent), R.string.agent_status_blocked)
    }

    fun timerResult(turn: String, result: AgentActionResult) {
        progress.timerResult(turn, result)
        publishProgress()
    }

    fun phase(turn: String, phase: AgentPhase) {
        progress.phase(turn, phase)
        publishProgress()
    }

    fun entries(entries: List<AgentTranscriptEntry>) {
        progress.entries(entries).forEach { checkFiles(it) }
        publishProgress()
    }

    fun returned() = publishProgress()

    private fun publishProgress() {
        if (closed || host.runtimePlaintextCleared || !progress.hasPending) return
        // The paired Desktop already has the original task and body. Release it to the
        // live call's read-only tool by receipt, never by writing messages to WebRTC.
        if (meeting.chat && link.current()) for (reply in progress.pendingReplies()) {
            if (!synchronizedReplies.add(reply.token)) continue
            meeting.showTaskStatus(reply.token, reply.text,
                if (reply.partial) R.string.voice_task_partial_reply else reply.label,
                attachments = reply.attachments, fileStatus = reply.delivery?.label(host), desktopReply = true,
                visuals = reply.visuals)
            if (link.replyContext && reply.notice == "answered") link.localReadout(reply.token)
        }
        if (paused || !meeting.isShowing || !available()) return
        // A Clock window or the next proposal can still own focus when the receipt arrives.
        if (speech != null && meeting.window?.decorView?.hasWindowFocus() != true) return
        for (change in progress.drain()) {
            val readout = change.windowIssue?.let { host.getString(it) } ?: when (change.label) {
                R.string.voice_task_reply, R.string.voice_clock_unconfirmed, R.string.schedule_unverified,
                R.string.automation_run_status_failed -> change.text
                R.string.desktop_document_received -> host.getString(R.string.desktop_document_received)
                R.string.voice_desktop_not_started, R.string.voice_desktop_interrupted ->
                    if (change.notice == "stopped") host.getString(change.label) else ""
                else -> if (change.readFailure) change.text else ""
            }
            val reader = speech?.takeIf { readout.isNotBlank() && !progress.superseded(change) }
            val codex = change.desktopRequest != null && change.label == R.string.voice_task_reply
            val local = if (codex) reader?.codexReply(change.token, readout) == true
                        else reader?.offer(change.speechKey, readout) == true
            val replay: (() -> Unit)? = reader?.let { player ->
                {
                    if (codex) {
                        if (!player.stopReply(change.token)) player.codexReply(change.token, readout, replay = true)
                    } else player.offer(change.speechKey, readout, replay = true)
                    Unit
                }
            }
            val stop = stopAction(change.token)
            if (stop == null && change.label != R.string.voice_desktop_stop_requested &&
                change.label != R.string.voice_desktop_stop_received) stopFlags.remove(change.token)
            // Never repeat the original query or its filters on the failure card.
            val title = when {
                change.failureReason != null -> change.failureReason
                change.windowIssue != null -> readout
                change.label == R.string.voice_caller_waiting || change.label == R.string.voice_caller_replied -> ""
                change.mailIssue != null -> host.getString(change.mailIssue.message)
                change.label == R.string.voice_task_reply || change.label == R.string.desktop_document_received -> change.text
                else -> taskTitle(change.text)
            }
            val label = if (change.partial) R.string.voice_task_partial_reply else change.label
            meeting.showTaskStatus(change.token, title, label, attachments = change.attachments,
                replay = replay, stop = stop, fileStatus = change.delivery?.label(host),
                desktopReply = change.desktopRequest != null, visuals = change.visuals)
            // The phone owns readout even when it must wait for focus or the caller.
            if (link.replyContext && change.notice == "answered" && change.token in synchronizedReplies) continue
            if (local && change.notice == "answered") link.localReadout(change.token)
            else if (local && (change.readFailure || change.notice == "stopped")) link.localFailure(change.token)
            else if (change.mailIssue != null && change.notice != null)
                link.mailStopped(change.token, change.notice, change.mailIssue)
            else change.notice?.let { link.taskStatus(change.token, it) }
        }
    }

    fun pause(value: Boolean) {
        paused = value
        if (paused) clearSpokenInput()
        host.handler.removeCallbacks(refreshTeams)
        if (!paused && teams.isNotEmpty()) host.handler.post(refreshTeams)
        if (paused) dismissPending() else publishProgress()
    }

    fun close() {
        closed = true
        clearSpokenInput()
        (liveQuestion as? VoiceExcerptQuestion)?.let { link.taskStatus(it.item.token, "declined") }
        liveQuestion = null
        currentTurns.forEach { VoiceDesktopProgress.releaseDirect(conversation, it) }
        currentTurns.clear()
        synchronizedReplies.clear()
        priorStops.clear()
        controlsSeen.clear()
        VoiceTimerAlerts.listeners.remove(onTimer)
        ConversationScheduledTasks.voiceResults.remove(onOccurrence)
        VoiceDesktopProgress.listeners.remove(onDesktop)
        VoiceDesktopProgress.failureListeners.remove(onFailure)
        VoiceDesktopProgress.mailListeners.remove(onMailIssue)
        VoiceProjectTask.listeners.remove(onProject)
        VoiceDesktopProgress.storageListeners.remove(onStorage)
        VoiceDesktopProgress.artifactListeners.remove(onArtifact)
        VoiceDesktopProgress.terminalListeners.remove(onTerminal)
        meeting.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focus)
        host.handler.removeCallbacks(refreshTeams)
        teams.clear()
        editableTurns.clear()
        stopFlags.clear()
        dismissPending()
        reviewStates.clear()
        progress.clear()
    }
}

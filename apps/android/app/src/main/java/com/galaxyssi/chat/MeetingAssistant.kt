package com.galaxyssi.chat

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.DialogInterface
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await

/** Private drafting never enters the meeting journal, voice link, composer or task dispatcher. */
internal class MeetingAssistant(
    private val host: MainActivity,
    private val scope: CoroutineScope,
    private val transcript: MeetingTranscript,
    private val conversation: String?,
    private val external: () -> Boolean,
    private val releaseMic: () -> Boolean,
    private val ended: () -> Boolean,
    private val continueByVoice: () -> Unit,
    private val available: () -> Boolean
) {
    private enum class Mode(val title: Int) {
        ASK(R.string.meeting_ask), DRAFT(R.string.meeting_private_draft), MINUTES(R.string.meeting_minutes)
    }
    private var target: VoiceTaskRoute? = null
    private var label = ""
    private var start = 0
    private var panel: AlertDialog? = null
    private var pending: MeetingAnswer? = null
    private var showAnswer: (() -> Unit)? = null
    private val answers = MeetingResults()
    private var pendingKey: MeetingResults.Key? = null
    private var offerOnConnect: MeetingResults.Key? = null
    private var pendingFinished = CompletableDeferred<Unit>()
    private var phoneResult: MeetingResults.Key? = null
    val hasPhoneMinutes get() = phoneResult != null

    fun disconnected() {
        offerOnConnect = null
    }

    fun chatConnected(link: CodexVoiceLink?) {
        val key = offerOnConnect ?: return
        offerOnConnect = null
        val minutesAnswer = answers[key]?.takeIf { key.minutes && it.answered }?.text ?: return
        val route = target ?: return
        if (link == null || route.desktop != link.desktop || route.contact != link.contact ||
            route.route != link.route || route.fingerprint != link.fingerprint ||
            conversation == null || !samePeer(conversation, route) ||
            !transcript.offerMinutes(host.getString(R.string.meeting_minutes), minutesAnswer)) {
            Toast.makeText(host, R.string.meeting_not_offered, Toast.LENGTH_LONG).show()
        }
    }

    fun connect(link: CodexVoiceLink?) {
        offerOnConnect = null
        val next = link?.let { VoiceTaskRoute(it.desktop, it.route, "desktop", it.contact,
            answerOnly = true, fingerprint = it.fingerprint) }
        if (next != target) {
            dismiss()
            start = transcript.lines.size
            target = next
            pending = null
            pendingKey = null
            phoneResult = null
            pendingFinished.complete(Unit)
            pendingFinished = CompletableDeferred()
            answers.clear()
        }
        label = link?.label.orEmpty()
    }

    fun dismiss() {
        showAnswer = null
        panel?.dismiss()
        panel = null
    }

    fun entries(entries: List<AgentTranscriptEntry>) {
        val item = pending ?: return
        val result = item.reply(entries)
        if (result == null) {
            if (entries.any { it.conversationId == item.conversation && it.turnId == item.turn &&
                it.sourceConversationId.isBlank() && it.role == AgentTranscriptRole.ASSISTANT &&
                it.dedupeKey.startsWith("delivery-failed:") }) complete(host.getString(R.string.agent_status_failed))
            return
        }
        complete(result, answered = true)
    }

    fun phase(chat: String, turn: String, phase: AgentPhase) {
        val item = pending ?: return
        if (item.conversation != chat || item.turn != turn) return
        val message = when (phase) {
            AgentPhase.FAILED -> R.string.agent_status_failed
            AgentPhase.CANCELLED -> R.string.agent_status_cancelled
            AgentPhase.BLOCKED -> R.string.agent_status_blocked
            else -> return
        }
        complete(host.getString(message))
    }

    private fun complete(result: String, answered: Boolean = false) {
        pendingKey?.let { answers.put(it, result, answered) }
        pendingKey = null
        pending = null
        val finished = pendingFinished
        pendingFinished = CompletableDeferred()
        finished.complete(Unit)
        showAnswer?.invoke()
    }

    private fun samePeer(chat: String, route: VoiceTaskRoute): Boolean = runCatching {
        val current = host.agentTranscriptStore.activeConversation()
        val peer = GalaxySSILinkProtocol.serverLink(host, route.desktop, route.route) ?: return false
        current.id == chat && VoicePriorTask.allowed(current) && target == route &&
            route.fingerprint.isNotBlank() && peer.paired && peer.desktopFingerprint == route.fingerprint &&
            peer.routes.clientRouteId == route.route &&
            GalaxySSILinkProtocol.isCryptographicallyReady(host, peer) &&
            AppStore.desktopIdForContact(host, route.contact) == route.desktop &&
            AppStore.agentIdForContact(host, route.contact) == "codex"
    }.getOrDefault(false)

    private fun ready(chat: String, route: VoiceTaskRoute) =
        VoiceInlineInput.supportsQuestions(route.route) && samePeer(chat, route)

    private fun visible() = !host.isDestroyed && !host.isFinishing && !host.runtimePlaintextCleared &&
        host.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false && available()

    private fun textLabel(size: Float = 14f) = TextView(host).apply {
        textSize = size
        setTextColor(host.getColor(R.color.text_primary))
        setLineSpacing(0f, 1.15f)
        setPadding(0, host.dp(6), 0, host.dp(6))
        isSaveEnabled = false
    }

    /** One tap requests just this finished phone meeting, never other scenes in the journal. */
    suspend fun phoneMinutes(first: Int, focused: () -> Boolean, render: (String, Boolean) -> Unit) {
        phoneResult = null
        if (!visible() || !ended() || panel != null) return render(host.getString(R.string.meeting_not_started), true)
        val selection = MeetingSelection(transcript.lines, maxOf(start, first))
        val ranges = selection.minuteRanges()
        val chat = conversation
        val route = target
        val body = StringBuilder()
        fun status(message: Int, retry: Boolean = false) {
            render(body.toString() + host.getString(message), retry)
        }
        if (ranges.isEmpty()) return status(if (selection.sections.isEmpty())
            R.string.meeting_empty_range else R.string.meeting_shorten_range)
        if (chat == null || route == null) return status(R.string.meeting_not_paired, true)
        fun active() = visible() && ended() && focused() && target == route
        for (range in ranges) {
            val material = selection.selected(range.first, range.last) ?: return status(R.string.meeting_shorten_range)
            val key = answers.key(true, material)
            val title = host.getString(R.string.meeting_minutes_range,
                selection.sections[range.first].first, selection.sections[range.last].last)
            if (ranges.size > 1) body.append(title).append('\n')
            if (answers[key]?.answered != true) {
                status(R.string.meeting_minutes_generating)
                val existing = pendingKey == key
                if (pending != null) pendingFinished.await()
                if (!existing && answers[key]?.answered != true) {
                    if (!active()) return status(R.string.meeting_not_started, true)
                    if (!VoiceInlineInput.supportsQuestions(route.route) && samePeer(chat, route)) {
                        runCatching {
                            GalaxySSIMqttClient.requestDesktopTools(host.applicationContext, route.desktop)
                            withTimeoutOrNull(4500L) {
                                while (!VoiceInlineInput.supportsQuestions(route.route)) delay(150)
                            }
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                    if (!active() || !ready(chat, route)) return status(R.string.meeting_not_paired, true)
                    val created = CompletableDeferred<Unit>()
                    val job = currentCoroutineContext().job
                    var accepting = true
                    try {
                        host.submitAgentGoal(pendingVoiceConversationId = chat,
                            goalOverride = host.getString(R.string.meeting_minutes_prompt),
                            attachmentsOverride = emptyList(), voiceRoute = route,
                            voiceWritten = VoiceWrittenInput(material), displayGoalOverride = title,
                            isSubmissionCancelled = {
                                !created.isCompleted && (!job.isActive || !accepting || !active() || !ready(chat, route))
                            },
                            onTurnCreated = { turn ->
                                if (target == route && accepting && !created.isCompleted) {
                                    pending = MeetingAnswer(chat, turn)
                                    pendingKey = key
                                    created.complete(Unit)
                                }
                            })
                        if (withTimeoutOrNull(10_000L) { created.await() } == null)
                            return status(R.string.meeting_not_started, true)
                    } finally {
                        accepting = false
                    }
                    if (pendingKey == key) pendingFinished.await()
                }
            }
            val result = answers[key] ?: return status(R.string.agent_status_failed, true)
            if (!result.answered) return render(body.toString() + result.text, true)
            body.append(result.text).append("\n\n")
        }
        val summary = body.toString().trimEnd()
        phoneResult = answers.key(true, "summary\u0000$summary").also { answers.put(it, summary, true) }
        render(summary, false)
    }

    fun followUpPhoneMinutes(text: String) {
        val key = phoneResult ?: return
        val route = target ?: return
        if (!visible() || !ended() || conversation == null || !samePeer(conversation, route) ||
            pending != null || answers[key]?.text != text || text.isBlank()) return
        offerOnConnect = key
        continueByVoice()
    }

    fun open(minutes: Boolean) {
        if (panel != null || !visible()) return
        val selection = MeetingSelection(transcript.lines, start)
        val chat = conversation
        val route = target
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(18), host.dp(8), host.dp(18), host.dp(12))
        }
        val scroll = ScrollView(host).apply {
            setBackgroundColor(host.getColor(R.color.surface_bg))
            addView(content)
        }
        val modes = Mode.entries
        val tabs = RadioGroup(host).apply { orientation = RadioGroup.HORIZONTAL }
        for (mode in modes) tabs.addView(RadioButton(host).apply {
            id = View.generateViewId()
            setText(mode.title)
            setTextColor(host.getColor(R.color.text_primary))
            textSize = 14f
            minHeight = host.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            filterTouchesWhenObscured = true
        }, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(tabs, -1, -2)
        val info = textLabel()
        content.addView(info, -1, -2)
        val edit = EditText(host).apply {
            isSaveEnabled = false
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(440))
            setTextColor(host.getColor(R.color.text_primary))
            minLines = 2
            maxLines = 5
        }
        content.addView(edit, -1, -2)
        val dictate = textLabel().apply {
            setText(R.string.meeting_dictate)
            setTextColor(host.getColor(R.color.agent_model_picker_accent))
            minHeight = host.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            filterTouchesWhenObscured = true
        }
        content.addView(dictate, -1, -2)
        val result = textLabel(17f).apply { setTextIsSelectable(true) }
        content.addView(result, -1, -2)
        var selectedKey: MeetingResults.Key? = null
        val followUp = textLabel(16f).apply {
            setText(R.string.meeting_continue_voice)
            setTextColor(host.getColor(R.color.agent_model_picker_accent))
            gravity = Gravity.CENTER
            minHeight = host.dp(48)
            filterTouchesWhenObscured = true
            setOnClickListener {
                val key = selectedKey?.takeIf { it.minutes } ?: return@setOnClickListener
                val minutesAnswer = answers[key]?.takeIf { it.answered }?.text ?: return@setOnClickListener
                if (!visible() || !ended() || route == null || chat == null || !samePeer(chat, route) ||
                    pending != null || result.text.toString() != minutesAnswer || minutesAnswer.isBlank() ||
                    panel?.window?.decorView?.hasWindowFocus() != true) return@setOnClickListener
                offerOnConnect = key
                this@MeetingAssistant.dismiss()
                continueByVoice()
            }
        }
        content.addView(followUp, -1, -2)
        val interval = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
        content.addView(interval, -1, -2)
        val segment = textLabel().apply {
            setTextColor(host.getColor(R.color.agent_model_picker_accent))
            minHeight = host.dp(48)
            gravity = Gravity.CENTER
            filterTouchesWhenObscured = true
            visibility = View.GONE
        }
        content.addView(segment, -1, -2)
        val preview = textLabel().apply { setTextColor(host.getColor(R.color.agent_model_picker_muted)) }
        content.addView(preview, -1, -2)
        val dialog = AlertDialog.Builder(host).setTitle(R.string.meeting_assistant)
            .setView(scroll).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.meeting_ask, null).create()
        panel = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        val send = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        send.filterTouchesWhenObscured = true
        val sections = selection.sections
        var mode = if (minutes) Mode.MINUTES else Mode.ASK
        var selected: String? = null
        var busy = false
        var localWork: Job? = null
        var dictation: Job? = null
        var refresh: Job? = null
        val offlineSpeech = external() && MeetingDictation.supported(host)
        var admission: Job? = null
        var staging = false
        fun update() {
            val minutesAnswer = answers[selectedKey]?.takeIf { it.answered && mode == Mode.MINUTES }?.text.orEmpty()
            segment.isEnabled = !busy && !staging && pending == null
            dictate.visibility = if (offlineSpeech && !ended() && mode != Mode.MINUTES) View.VISIBLE else View.GONE
            dictate.isEnabled = !busy && !staging && edit.text.isNullOrBlank()
            dictate.alpha = if (dictate.isEnabled) 1f else .55f
            followUp.visibility = if (!staging && mode == Mode.MINUTES && ended() && pending == null &&
                minutesAnswer.isNotBlank() && result.text.toString() == minutesAnswer) View.VISIBLE else View.GONE
            send.isEnabled = !busy && !staging && when (mode) {
                Mode.DRAFT -> !edit.text.isNullOrBlank()
                else -> pending == null && selected != null && chat != null && route != null &&
                    (if (mode == Mode.MINUTES) minutesAnswer.isBlank() else !edit.text.isNullOrBlank())
            }
            for (i in modes.indices) tabs.getChildAt(i).isEnabled = !staging && !busy
            for (i in 0 until interval.childCount) interval.getChildAt(i).isEnabled = !staging && !busy
            edit.isEnabled = !staging && !busy
        }
        fun endpoint(begin: Boolean) = Spinner(host).apply {
            contentDescription = host.getString(if (begin) R.string.meeting_from else R.string.meeting_until)
            adapter = ArrayAdapter(host, android.R.layout.simple_spinner_item,
                sections.map { if (begin) it.first else it.last }).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            filterTouchesWhenObscured = true
            interval.addView(this, LinearLayout.LayoutParams(0, host.dp(48), 1f))
        }
        val from = endpoint(true)
        interval.addView(textLabel().apply { text = "–" })
        val until = endpoint(false)
        var nextRange: IntRange? = null
        fun renderAnswer() {
            if (mode == Mode.DRAFT) return
            result.text = if (pending != null && selectedKey == pendingKey)
                host.getString(R.string.meeting_waiting_answer) else answers[selectedKey]?.text.orEmpty()
        }
        fun previewRange() {
            val first = from.selectedItemPosition
            val last = until.selectedItemPosition
            selected = selection.selected(first, last)
            selectedKey = selected?.takeIf { mode != Mode.DRAFT }?.let { answers.key(mode == Mode.MINUTES, it) }
            nextRange = when {
                mode != Mode.MINUTES || first > last -> null
                selected == null -> selection.segment(first)
                else -> selection.segment(last + 1)
            }
            segment.visibility = if (nextRange != null) View.VISIBLE else View.GONE
            segment.setText(if (selected == null) R.string.meeting_fit_segment else R.string.meeting_next_segment)
            renderAnswer()
            preview.text = selected ?: host.getString(when {
                sections.isEmpty() -> R.string.meeting_empty_range
                first > last -> R.string.meeting_reverse_range
                else -> R.string.meeting_shorten_range
            })
            update()
        }
        segment.setOnClickListener {
            val range = nextRange ?: return@setOnClickListener
            if (busy || staging || pending != null || mode != Mode.MINUTES) return@setOnClickListener
            from.setSelection(range.first)
            until.setSelection(range.last)
            previewRange()
        }
        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = previewRange()
            override fun onNothingSelected(parent: AdapterView<*>?) = previewRange()
        }
        from.onItemSelectedListener = listener
        until.onItemSelectedListener = listener
        edit.doAfterTextChanged {
            if (mode == Mode.DRAFT) result.text = ""
            update()
        }
        fun render() {
            val draft = mode == Mode.DRAFT
            val minutesMode = mode == Mode.MINUTES
            edit.text?.clear()
            edit.setHint(if (draft) R.string.meeting_draft_hint else R.string.meeting_ask_hint)
            edit.visibility = if (minutesMode) View.GONE else View.VISIBLE
            interval.visibility = if (draft || sections.size < 2) View.GONE else View.VISIBLE
            preview.visibility = if (draft) View.GONE else View.VISIBLE
            info.text = when {
                draft -> host.getString(R.string.meeting_draft_local)
                route == null || chat == null -> host.getString(R.string.meeting_not_paired)
                else -> host.getString(R.string.meeting_review_scope, label)
            }
            result.text = ""
            send.setText(if (draft) R.string.meeting_translate_draft else R.string.meeting_send_selected)
            if (sections.isNotEmpty()) {
                from.setSelection(if (minutesMode) 0 else sections.lastIndex)
                until.setSelection(sections.lastIndex)
            }
            previewRange()
            scroll.scrollTo(0, 0)
        }
        tabs.check(tabs.getChildAt(modes.indexOf(mode)).id)
        tabs.setOnCheckedChangeListener { group, checked ->
            val index = modes.indices.firstOrNull { group.getChildAt(it).id == checked } ?: return@setOnCheckedChangeListener
            localWork?.cancel()
            busy = false
            mode = modes[index]
            render()
        }
        showAnswer = {
            if (mode != Mode.DRAFT && panel === dialog && visible()) {
                renderAnswer()
                if (result.text.isNotBlank()) scroll.scrollTo(0, 0)
                update()
            }
        }
        fun active() = panel === dialog && dialog.isShowing && dialog.window?.decorView?.hasWindowFocus() == true && visible()
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) dictation?.cancel()
        }
        dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focus)
        dictate.setOnClickListener {
            if (!active() || !offlineSpeech || !external() || ended() || mode == Mode.MINUTES ||
                busy || staging || !edit.text.isNullOrBlank()) return@setOnClickListener
            busy = true
            update()
            result.setText(R.string.meeting_dictation_preparing)
            dictation = scope.launch {
                try {
                    val text = MeetingDictation.listen(host, ::active, releaseMic) {
                        result.setText(R.string.meeting_dictation_ready)
                    }
                    if (text != null && active()) {
                        edit.setText(text)
                        result.setText(R.string.meeting_dictation_stopped)
                    } else result.setText(R.string.meeting_dictation_failed)
                } catch (cancel: CancellationException) {
                    result.setText(R.string.meeting_dictation_failed)
                    throw cancel
                } catch (_: Exception) {
                    result.setText(R.string.meeting_dictation_failed)
                } finally {
                    busy = false
                    update()
                }
            }
        }
        send.setOnClickListener {
            if (!active() || staging || busy) return@setOnClickListener
            val input = edit.text?.toString()?.trim().orEmpty()
            if (mode == Mode.DRAFT) {
                if (input.isEmpty()) return@setOnClickListener
                busy = true
                update()
                localWork = scope.launch {
                    val translator = AttentionMlKitTranslator(toEnglish = true)
                    try {
                        if (!translator.isReady()) {
                            result.setText(R.string.meeting_download)
                            RemoteModelManager.getInstance().download(AttentionMlKitTranslator.model(),
                                DownloadConditions.Builder().requireWifi().build()).await()
                        }
                        val answer = translator.translate(input)
                        if (panel === dialog && visible()) result.text = answer
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        result.setText(R.string.meeting_failed)
                    } finally {
                        translator.close()
                        if (isActive) { busy = false; update() }
                    }
                }
                return@setOnClickListener
            }
            if (pending != null || chat == null || route == null) return@setOnClickListener
            val material = selection.selected(from.selectedItemPosition, until.selectedItemPosition)
                ?.takeIf { it == selected && it == preview.text.toString() } ?: return@setOnClickListener
            val key = answers.key(mode == Mode.MINUTES, material)
            if (key != selectedKey || key.minutes && answers[key]?.answered == true) return@setOnClickListener
            if (!VoiceInlineInput.supportsQuestions(route.route) && samePeer(chat, route)) {
                // A meeting may outlast a presence lease. Refresh only the original route, with no captions.
                busy = true
                update()
                result.setText(R.string.meeting_refresh_peer)
                refresh = scope.launch {
                    val confirmed = try {
                        GalaxySSIMqttClient.requestDesktopTools(host.applicationContext, route.desktop)
                        withTimeoutOrNull(4500L) {
                            while (!VoiceInlineInput.supportsQuestions(route.route)) delay(150)
                            true
                        } == true
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { false }
                    busy = false
                    update()
                    if (confirmed && active() && ready(chat, route) && input == edit.text?.toString()?.trim() &&
                        selected == material && preview.text.toString() == material) send.performClick()
                    else result.setText(R.string.meeting_not_paired)
                }
                return@setOnClickListener
            }
            if (!ready(chat, route)) {
                result.setText(R.string.meeting_not_paired)
                return@setOnClickListener
            }
            val goal = if (mode == Mode.MINUTES) host.getString(R.string.meeting_minutes_prompt)
                else host.getString(R.string.meeting_question_prompt, input)
            val title = if (key.minutes) host.getString(R.string.meeting_minutes_range,
                sections[from.selectedItemPosition].first, sections[until.selectedItemPosition].last) else input
            staging = true
            update()
            admission = scope.launch {
                delay(10_000)
                staging = false
                result.setText(R.string.meeting_not_started)
                update()
            }
            val attempt = admission
            val admitted = java.util.concurrent.atomic.AtomicBoolean()
            host.submitAgentGoal(pendingVoiceConversationId = chat, goalOverride = goal,
                attachmentsOverride = emptyList(), voiceRoute = route, voiceWritten = VoiceWrittenInput(material),
                displayGoalOverride = title,
                isSubmissionCancelled = {
                    !admitted.get() && (!staging || admission !== attempt || !active() || !ready(chat, route))
                },
                onTurnCreated = { turn ->
                    admitted.set(true)
                    if (target != route || !staging || admission !== attempt) return@submitAgentGoal
                    attempt?.cancel()
                    staging = false
                    pending = MeetingAnswer(chat, turn)
                    pendingKey = key
                    result.setText(R.string.meeting_waiting_answer)
                    edit.text?.clear()
                    scroll.scrollTo(0, 0)
                    update()
                })
        }
        dialog.setOnDismissListener {
            staging = false
            dialog.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }
                ?.removeOnWindowFocusChangeListener(focus)
            dictation?.cancel()
            refresh?.cancel()
            admission?.cancel()
            localWork?.cancel()
            edit.text?.clear()
            result.text = ""
            if (panel === dialog) {
                panel = null
                showAnswer = null
            }
        }
        render()
    }
}

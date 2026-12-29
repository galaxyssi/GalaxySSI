package com.galaxyssi.chat

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.*

/** A dialog-local draft. Never borrow the ordinary composer, its result callbacks, or its recipients. */
internal class MeetingMessageComposer(
    private val host: MainActivity,
    private val scope: CoroutineScope,
    private val chat: String?,
    private val transcript: MeetingTranscript,
    private val available: () -> Boolean
) {
    private val memory = VoiceMessageContext()
    private var target: VoiceTaskRoute? = null
    private var link: CodexVoiceLink? = null
    private val files = mutableListOf<AgentInputAttachment>()
    private var camera: Uri? = null
    private var picker: VoiceAttachmentReturn? = null
    val picking get() = picker != null
    private var admission: Job? = null
    private var pending: VoiceMessageContext.Message? = null
    var lastAgentAttachmentAt: Long? = null
        private set
    private var sentFiles: List<AgentInputAttachment> = emptyList()
    private var watcher: Job? = null
    private var expanded = false
    private var active = false
    private val accent = host.getColor(R.color.agent_model_picker_accent)
    private val ink = host.getColor(R.color.text_primary)
    private val muted = host.getColor(R.color.agent_model_picker_muted)
    private fun dp(n: Int) = host.dp(n)
    private fun row() = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun icon(image: Int, title: Int, action: () -> Unit) = ImageButton(host).apply {
        setBackgroundColor(Color.TRANSPARENT)
        setImageResource(image)
        setColorFilter(ink)
        contentDescription = host.getString(title)
        tooltipText = contentDescription
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setOnClickListener { action() }
    }
    private val edit = EditText(host).apply {
        hint = host.getString(R.string.meeting_message_hint)
        textSize = 15f
        setHintTextColor(muted)
        setTextColor(ink)
        background = null
        setPadding(0, dp(8), 0, dp(8))
        maxLines = 3
        minHeight = dp(46)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        isSaveEnabled = false
        setOnFocusChangeListener { _, focus -> if (focus) closeTray() }
    }
    private val add = icon(R.drawable.ic_agent_attach, R.string.agent_attachment_open_menu) {
        if (!closeTray()) {
            hideKeyboard()
            tray.visibility = View.VISIBLE
            update()
        }
    }
    private val submit = icon(R.drawable.ic_agent_camera, R.string.agent_attachment_take_photo) {
        if (hasDraft()) send() else pick(REQUEST_VOICE_MESSAGE_CAMERA)
    }
    val inputBar = row().apply {
        background = rounded((muted and 0xffffff) or 0x16000000, 23)
        setPadding(dp(2), 0, dp(5), 0)
        addView(add, dp(40), dp(44))
        addView(edit, LinearLayout.LayoutParams(0, -2, 1f))
        addView(submit, dp(38), dp(38))
    }
    private val routeButton = icon(R.drawable.ic_voice_call_speaker, R.string.meeting_private_route) {
        closeTray()
        host.agentVoiceConversation?.panel?.route?.performClick()
    }
    val tray = row().apply {
        visibility = View.GONE
        gravity = Gravity.CENTER
        fun option(drawable: Int, title: Int, block: () -> Unit) =
            addView(icon(drawable, title, block), LinearLayout.LayoutParams(0, dp(46), 1f))
        option(R.drawable.ic_agent_camera, R.string.agent_attachment_take_photo) { pick(REQUEST_VOICE_MESSAGE_CAMERA) }
        option(R.drawable.ic_process_image, R.string.agent_attachment_add_photos) { pick(REQUEST_VOICE_MESSAGE_FILES, true) }
        option(R.drawable.ic_rich_file, R.string.agent_attachment_add_file) { pick(REQUEST_VOICE_MESSAGE_FILES) }
        addView(routeButton, LinearLayout.LayoutParams(0, dp(46), 1f))
    }
    private val fileRow = row()
    private val previews = HorizontalScrollView(host).apply {
        addView(fileRow)
        visibility = View.GONE
        isHorizontalScrollBarEnabled = false
    }
    private val body = TextView(host).apply {
        textSize = 15f
        setTextColor(ink)
        setTextIsSelectable(true)
        setPadding(dp(10), 0, dp(10), dp(8))
    }
    private val scroll = object : ScrollView(host) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = minOf(dp(190), rootView.height.takeIf { it > 0 }?.div(4) ?: dp(150))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }.apply { addView(body) }
    private val heading = TextView(host).apply {
        tooltipText = host.getString(R.string.meeting_private_details)
        setTextColor(accent)
        textSize = 13f
        minHeight = dp(36)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { expand(!expanded) }
    }
    private val panel = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded((accent and 0xffffff) or 0x12000000, 8)
        visibility = View.GONE
        addView(heading, -1, -2)
        addView(scroll, -1, -2)
    }
    val details = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        addView(panel, -1, -2)
        addView(previews, -1, -2)
    }
    init {
        edit.doAfterTextChanged { update() }
        update()
    }

    private fun hideKeyboard() {
        host.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(edit.windowToken, 0)
        edit.clearFocus()
    }

    fun closeTray(): Boolean {
        if (tray.visibility != View.VISIBLE) return false
        tray.visibility = View.GONE
        update()
        return true
    }

    private fun expand(open: Boolean) {
        expanded = open
        scroll.visibility = if (open) View.VISIBLE else View.GONE
        heading.text = host.getString(if (pending != null) R.string.meeting_private_busy else R.string.meeting_private_reply)
        val arrow = host.getDrawable(if (open) R.drawable.ic_agent_progress_close else R.drawable.ic_chevron_down)?.mutate()?.apply {
            setTint(accent)
            setBounds(0, 0, dp(18), dp(18))
        }
        heading.setCompoundDrawablesRelative(null, null, arrow, null)
    }

    fun show(visible: Boolean, voice: Boolean) {
        if (active && !visible) {
            closeTray()
            hideKeyboard()
        }
        active = visible
        routeButton.visibility = if (voice) View.VISIBLE else View.GONE
        inputBar.visibility = if (visible) View.VISIBLE else View.GONE
        previews.visibility = if (visible && files.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun hasDraft() = !edit.text.isNullOrBlank() || files.isNotEmpty()

    private fun update() {
        val open = tray.visibility == View.VISIBLE
        add.setImageResource(if (open) R.drawable.ic_agent_progress_close else R.drawable.ic_agent_attach)
        add.contentDescription = host.getString(if (open) R.string.agent_attachment_close_menu else R.string.agent_attachment_open_menu)
        add.tooltipText = add.contentDescription
        val ready = hasDraft()
        submit.setImageResource(if (ready) R.drawable.ic_agent_arrow_up else R.drawable.ic_agent_camera)
        submit.contentDescription = host.getString(if (ready) R.string.common_send else R.string.agent_attachment_take_photo)
        submit.tooltipText = submit.contentDescription
        submit.background = if (ready) rounded(accent, 19) else null
        submit.setColorFilter(if (ready) Color.WHITE else ink)
        submit.isEnabled = !picking && admission == null && (!ready || pending == null)
        submit.alpha = if (submit.isEnabled) 1f else .45f
        add.isEnabled = !picking && admission == null
        edit.isEnabled = admission == null
    }

    private fun renderFiles() {
        fileRow.removeAllViews()
        files.forEachIndexed { index, file ->
            fileRow.addView(host.agentInputAttachmentCard(file,
                onPreview = { pick(REQUEST_VOICE_MESSAGE_EDIT, index = index) },
                onCrop = { pick(REQUEST_VOICE_MESSAGE_EDIT, index = index, crop = true) },
                onRemove = {
                    if (admission == null && !picking) {
                        files.remove(file)
                        renderFiles()
                    }
                }))
        }
        previews.visibility = if (active && files.isNotEmpty()) View.VISIBLE else View.GONE
        update()
    }

    private fun notice(label: Int) = Toast.makeText(host, label, Toast.LENGTH_LONG).show()

    private fun pick(code: Int, images: Boolean = false, index: Int = 0, crop: Boolean = false) {
        closeTray()
        if (!available() || picking || admission != null) return
        if (code != REQUEST_VOICE_MESSAGE_EDIT && files.size >= MAX_AGENT_ATTACHMENTS)
            return notice(R.string.agent_attachment_rejected)
        val dialog = host.agentVoiceConversation?.meeting ?: return
        if (dialog.messages !== this || target == null) return notice(R.string.meeting_not_paired)
        val session = VoiceAttachmentReturn(code)
        picker = session
        update()
        if (host.agentVoiceConversation?.prepareCaptionOverlay(dialog, dialog.sceneTitle) {
            if (picker !== session) return@prepareCaptionOverlay
            session.deliver {
                when {
                    !available() -> finishPicker()
                    code == REQUEST_VOICE_MESSAGE_EDIT -> launchEditor(files, index, false, crop)
                    code == REQUEST_VOICE_MESSAGE_CAMERA &&
                        host.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                        host.requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_VOICE_MESSAGE_CAMERA_PERMISSION)
                    else -> launchPicker(images)
                }
            }
        } != true) {
            finishPicker()
            notice(R.string.meeting_not_started)
        }
    }

    fun onForeground(value: Boolean) {
        picker?.foreground(value && !host.runtimePlaintextCleared)
    }

    fun cameraPermission(granted: Boolean) {
        val session = picker ?: return
        if (session.request != REQUEST_VOICE_MESSAGE_CAMERA || camera != null) return
        session.deliver {
            if (granted && available()) launchPicker(false) else finishPicker()
        }
    }

    private fun launchPicker(images: Boolean) {
        val request = picker?.request ?: return
        runCatching {
            val intent = if (request == REQUEST_VOICE_MESSAGE_CAMERA) {
                val uri = PrivateCameraStorage.createOutput(host)
                camera = uri
                Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                    putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    clipData = ClipData.newRawUri("photo", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            } else Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = if (images) "image/*" else "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            host.startActivityForResult(intent, request)
        }.onFailure {
            finishPicker()
            notice(R.string.agent_attachment_camera_unavailable)
        }
    }

    private fun launchEditor(selection: List<AgentInputAttachment>, index: Int, cameraShot: Boolean, crop: Boolean) {
        val session = picker ?: return
        runCatching {
            val items = selection.map { ComposerAttachmentItem.from(it.draftDescriptor()) }
            session.edit(REQUEST_VOICE_MESSAGE_EDIT, items)
            host.launchComposerEditor(items, "voice", session.id, index, cameraShot, crop, REQUEST_VOICE_MESSAGE_EDIT)
        }.onFailure {
            finishPicker()
            notice(R.string.agent_attachment_rejected)
        }
    }

    private fun finishPicker() {
        val session = picker ?: return
        picker = null
        session.cancel()
        camera?.let { runCatching { PrivateCameraStorage.finish(host, it, false) } }
        camera = null
        host.agentVoiceConversation?.meeting?.takeIf { it.messages === this }?.let {
            host.agentVoiceConversation?.releaseCaptionOverlay(it)
        }
        update()
    }

    fun picked(code: Int, result: Int, data: Intent?) {
        val session = picker ?: return
        session.receive(code) {
            if (result != Activity.RESULT_OK) return@receive finishPicker()
            runCatching {
                if (code == REQUEST_VOICE_MESSAGE_EDIT) {
                    require(data != null && data.getStringExtra(ComposerAttachmentEditorActivity.ROUTE) == "voice" &&
                        data.getStringExtra(ComposerAttachmentEditorActivity.TARGET) == session.id)
                    if (data.getBooleanExtra("retake", false)) {
                        finishPicker()
                        pick(REQUEST_VOICE_MESSAGE_CAMERA)
                        return@receive
                    }
                    val items = ComposerAttachmentItem.decode(requireNotNull(data.getStringExtra(ComposerAttachmentEditorActivity.ITEMS)))
                    require(session.accepts(items))
                    val edited = items.map { it.inputAttachment() }
                    require(edited.all { VoiceMessageContext.supported(it) && LocalAttachmentUris.resolve(host, it.uri) != null })
                    files.clear()
                    files.addAll(edited)
                    finishPicker()
                    renderFiles()
                } else {
                    val shot = code == REQUEST_VOICE_MESSAGE_CAMERA
                    val uris = if (shot) {
                        listOfNotNull(camera?.let { PrivateCameraStorage.finish(host, it, true) }).also { camera = null }
                    } else buildList {
                        data?.data?.let(::add)
                        data?.clipData?.let { clip ->
                            for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(::add)
                        }
                    }.distinct()
                    require(uris.isNotEmpty() && uris.size + files.size <= MAX_AGENT_ATTACHMENTS &&
                        uris.all { it.scheme == "content" })
                    importFiles(session, uris, shot)
                }
            }.onFailure {
                finishPicker()
                notice(R.string.agent_attachment_rejected)
            }
        }
    }

    private fun importFiles(session: VoiceAttachmentReturn, uris: List<Uri>, shot: Boolean) {
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri -> runCatching {
                    val file = host.agentAttachmentMetadata(uri)
                    ComposerAttachmentImport.retain(host.applicationContext, file, MAX_AGENT_ATTACHMENT_BYTES)
                        .takeIf { VoiceMessageContext.supported(it) }
                }.getOrNull() }
            }
            if (picker !== session) return@launch
            session.deliver {
                if (imported.size != uris.size) notice(R.string.agent_attachment_rejected)
                val image = imported.indexOfFirst { it.isImage }
                if (image >= 0) {
                    launchEditor(files + imported, files.size + image, shot, false)
                } else {
                    files.addAll(imported)
                    finishPicker()
                    renderFiles()
                }
            }
        }
    }

    fun connected(peer: CodexVoiceLink?, voice: Boolean) {
        val next = peer?.let { VoiceTaskRoute(it.desktop, it.route, "desktop", it.contact, true, it.fingerprint) }
        if (target != null && next != target) {
            clear()
            memory.reset(transcript.lines.size)
        }
        target = next
        link = peer
        if (voice && chat != null && peer != null && peer.paired(host)) {
            memory.recent().forEach { peer.privateMessage(chat, it) }
        }
    }

    fun disconnected() {
        link = null
        admission?.cancel()
        admission = null
        update()
    }

    private fun send() {
        val owner = chat ?: return notice(R.string.meeting_not_paired)
        val route = target ?: return notice(R.string.meeting_not_paired)
        val peer = link ?: return notice(R.string.meeting_not_paired)
        if (admission != null || pending != null || picking || !hasDraft()) return
        fun valid() = available() && link === peer && peer.paired(host) &&
            host.agentTranscriptStore.activeConversation().let { it.id == owner && VoicePriorTask.allowed(it) }
        if (!valid()) return notice(R.string.meeting_not_paired)
        val question = edit.text.toString().trim().ifBlank { host.getString(R.string.meeting_private_prompt) }
        val selected = files.toList()
        val submission = memory.submission(route, transcript.lines, question, selected.isNotEmpty())
            ?: return notice(R.string.meeting_private_limit)
        val admitted = java.util.concurrent.atomic.AtomicBoolean()
        closeTray()
        hideKeyboard()
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (submission.voiceRoute != null && !VoiceInlineInput.supportsMessages(route.route)) {
                    GalaxySSIMqttClient.requestDesktopTools(host.applicationContext, route.desktop)
                    withTimeoutOrNull(4500L) { while (!VoiceInlineInput.supportsMessages(route.route)) delay(150) }
                }
                if (!valid()) return@launch notice(R.string.meeting_not_paired)
                if (submission.voiceRoute != null && !VoiceInlineInput.supportsMessages(route.route)) {
                    notice(R.string.meeting_private_update_desktop)
                    return@launch
                }
                val job = coroutineContext[Job]!!
                host.submitAgentGoal(pendingVoiceConversationId = owner, goalOverride = submission.goal,
                    attachmentsOverride = selected, voiceRoute = submission.voiceRoute,
                    voiceWritten = submission.snapshot?.let { VoiceWrittenInput(it, selected) },
                    displayGoalOverride = question, isSubmissionCancelled = {
                        !admitted.get() && (!job.isActive || !valid())
                    }, onTurnCreated = { turn ->
                        admitted.set(true)
                        val message = memory.submitted(turn, question, selected.map { it.displayName })
                        pending = message
                        sentFiles = selected
                        lastAgentAttachmentAt = if (message.agentAttachment) android.os.SystemClock.elapsedRealtime() else null
                        peer.privateMessage(owner, message)
                        edit.text.clear()
                        files.clear()
                        renderFiles()
                        panel.visibility = View.VISIBLE
                        body.text = question
                        expand(false)
                        watch(owner, message)
                        job.cancel()
                    })
                delay(10_000)
                notice(R.string.meeting_not_started)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                if (!admitted.get()) notice(R.string.meeting_not_started)
            } finally {
                if (admission === coroutineContext[Job]) admission = null
                update()
            }
        }
        admission = attempt
        update()
        attempt.start()
    }

    // Transcript refresh can be deferred while the Agent page is covered or the picker is open.
    private fun watch(owner: String, message: VoiceMessageContext.Message) {
        watcher = scope.launch {
            while (pending === message) {
                delay(2000)
                val entries = withContext(Dispatchers.IO) { runCatching {
                    host.agentTranscriptStore.entriesForTurn(message.turn).map {
                        if (it.textChunkCount > 0) host.agentTranscriptStore.fullEntry(it.id) ?: it else it
                    }
                }.getOrDefault(emptyList()) }
                if (pending === message && chat == owner) accept(entries, full = true)
            }
        }
    }

    fun entries(rows: List<AgentTranscriptEntry>) = accept(rows, full = false)

    private fun accept(rows: List<AgentTranscriptEntry>, full: Boolean) {
        val item = pending ?: return
        val owner = chat ?: return
        val relevant = rows.filter { it.turnId == item.turn && it.conversationId == owner }
        if (!full && relevant.any { it.role == AgentTranscriptRole.ASSISTANT && it.textChunkCount > 0 }) return
        if (relevant.any { it.dedupeKey.startsWith("delivery-failed:") }) {
            complete(host.getString(R.string.agent_status_failed), false)
            return
        }
        MeetingAnswer(owner, item.turn).reply(relevant, item)?.let { complete(it, true) }
    }

    fun phase(owner: String, turn: String, phase: AgentPhase) {
        if (owner != chat || turn != pending?.turn) return
        val reason = when (phase) {
            AgentPhase.FAILED -> R.string.agent_status_failed
            AgentPhase.CANCELLED -> R.string.agent_status_cancelled
            AgentPhase.BLOCKED -> R.string.agent_status_blocked
            else -> return
        }
        complete(host.getString(reason), false)
    }

    private fun complete(text: String, success: Boolean) {
        val item = pending ?: return
        watcher?.cancel()
        pending = null
        if (success && chat != null) {
            item.reply = text
            link?.privateMessage(chat, item)
        } else if (!hasDraft() && !picking) {
            edit.setText(item.question)
            edit.setSelection(edit.length())
            files.addAll(sentFiles)
            renderFiles()
        }
        sentFiles = emptyList()
        body.text = item.question + "\n\n" + text
        scroll.scrollTo(0, 0)
        expand(true)
        update()
    }

    private fun clear() {
        watcher?.cancel()
        lastAgentAttachmentAt = null
        pending = null
        sentFiles = emptyList()
        finishPicker()
        files.clear()
        edit.text.clear()
        renderFiles()
        body.text = ""
        panel.visibility = View.GONE
    }

    fun dispose() {
        disconnected()
        clear()
        memory.reset(0)
    }
}

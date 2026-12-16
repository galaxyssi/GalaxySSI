package com.galaxyssi.chat

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.*
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import org.json.JSONArray

internal enum class MeetingScene(val title: Int, val icon: Int) {
    ONSITE(R.string.meeting_onsite, R.drawable.ic_hub_groups),
    CHAT(R.string.meeting_chat, R.drawable.ic_tab_chat),
    EXTERNAL(R.string.meeting_external, R.drawable.ic_voice_call_wave),
    PHONE(R.string.meeting_phone, R.drawable.ic_voice_call_end);

    fun remember(host: MainActivity) {
        if (this != PHONE) host.getSharedPreferences("galaxyssi_voice_conversation", 0)
            .edit().putString("meeting_scene", name).apply()
    }

    companion object {
        fun saved(host: MainActivity): MeetingScene {
            val name = host.getSharedPreferences("galaxyssi_voice_conversation", 0).getString("meeting_scene", "")
            return entries.firstOrNull { it != PHONE && it.name == name } ?: ONSITE
        }
    }
}

internal class MeetingCaptionsDialog(
    private val host: MainActivity,
    private val startCall: () -> Unit,
    private val muteCall: () -> Unit,
    private val stopCall: () -> Unit,
    private val journal: MeetingAgentJournal?,
    private val onClose: () -> Unit
) : Dialog(host, android.R.style.Theme_Material_Light_NoActionBar) {
    private enum class State { READY, CONNECTING, LIVE, PAUSED, ENDED }
    private var state = State.READY
    private var error = 0
    private var scene = MeetingScene.ONSITE
    val chat get() = scene == MeetingScene.CHAT
    private var chatMicOff = false
    val microphoneOff get() = state == State.PAUSED || (chat && chatMicOff)
    var repliesMuted = false
        private set
    var minimized = false
        private set
    private var disposed = false
    val ownerConversation get() = journal?.conversationId
    private var resumeWithNewPeer = false
    private var firstStart = 0L
    private var connectionStart = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val translator = AttentionMlKitTranslator()
    private val transcript = journal?.transcript ?: MeetingTranscript()
    private var closing = false
    private val rows = MeetingCaptionRows(host, transcript)
    private val pending = linkedSetOf<Int>()
    private var translateJob: Job? = null
    private var debounce: Job? = null
    private val accent = host.getColor(R.color.agent_model_picker_accent)
    private val muted = host.getColor(R.color.agent_model_picker_muted)
    private val ink = host.getColor(R.color.text_primary)
    private val surface = host.getColor(R.color.surface_bg)
    private val root = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(surface)
        clipToPadding = false
        setPadding(dp(16), dp(4), dp(16), dp(14))
    }
    private val source = label(19, ink, true)
    private val modes = intArrayOf(R.string.meeting_source, R.string.meeting_both, R.string.meeting_zh)
    private val displayMode = label(15, accent, true)
    internal var picker: PopupWindow? = null
        private set
    private val status = label(13, accent, true)
    private val elapsed = Chronometer(host).apply { textSize = 12f; setTextColor(muted) }
    private val direction = label(13, muted)
    private val notice = label(14, muted)
    private val headline = label(21, ink, true)
    private val info = label(16, muted)
    private val empty = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
    }
    private val list = RecyclerView(host).apply {
        layoutManager = LinearLayoutManager(host)
        adapter = rows
        itemAnimator = null
    }
    private val hint = label(13, muted)
    private val primary = label(16, surface, true)
    private val microphone = ImageButton(host)
    private val speaker = ImageButton(host)
    private val end = ImageButton(host)
    private var following = true

    private fun dp(value: Int) = host.dp(value)
    private fun row() = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun flex() = LinearLayout.LayoutParams(0, -2, 1f)
    private fun round(color: Int, radius: Int = 8) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun label(size: Int, color: Int, bold: Boolean = false) = TextView(host).apply {
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun TextView.symbol(drawable: Int, color: Int = accent) {
        val icon = host.getDrawable(drawable)?.mutate()?.apply {
            setTint(color)
            setBounds(0, 0, dp(19), dp(19))
        }
        compoundDrawablePadding = dp(6)
        setCompoundDrawablesRelative(icon, null, null, null)
    }

    private fun TextView.chevron(open: Boolean = false) {
        val arrow = host.getDrawable(R.drawable.ic_chevron_down)?.mutate()?.apply {
            setTint(if (this@chevron === source) muted else accent)
            setBounds(0, 0, dp(16), dp(16))
        }
        compoundDrawablePadding = dp(5)
        setCompoundDrawablesRelative(compoundDrawablesRelative[0], null, if (open && arrow != null)
            android.graphics.drawable.RotateDrawable().apply {
                drawable = arrow
                fromDegrees = 180f
                toDegrees = 180f
                setBounds(0, 0, dp(16), dp(16))
            } else arrow, null)
    }

    private fun showPicker(anchor: TextView) {
        if (closing || picker != null) return
        val scenes = anchor === source
        val options = if (scenes) MeetingScene.entries.map { it.title }.toIntArray() else modes
        val current = if (scenes) scene.ordinal else rows.mode
        val icons = if (scenes) MeetingScene.entries.map { it.icon }.toIntArray() else intArrayOf(R.drawable.ic_chat_shortcut_list,
            R.drawable.ic_settings_language, R.drawable.ic_tab_chat)
        val menu = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val popup = PopupWindow(menu, minOf(dp(if (scenes) 236 else 170), root.width - dp(12)), -2, true)
        popup.setBackgroundDrawable(round(surface, 14))
        popup.elevation = dp(8).toFloat()
        popup.isOutsideTouchable = true
        options.forEachIndexed { index, title ->
            val selected = index == current
            val phone = title == R.string.meeting_phone
            val item = row().apply {
                minimumHeight = dp(50)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                isSelected = selected
                if (selected) background = round((accent and 0xffffff) or 0x19000000)
                contentDescription = host.getString(title) + if (phone) " · " + host.getString(R.string.meeting_unavailable) else ""
                addView(ImageView(host).apply {
                    setImageResource(icons[index])
                    setColorFilter(if (selected) accent else muted)
                }, dp(19), dp(19))
                addView(LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, dp(5), 0)
                    addView(label(15, if (selected) accent else ink, selected).apply { setText(title) })
                    if (phone) addView(label(12, muted).apply { setText(R.string.meeting_unavailable) })
                }, flex())
                if (selected) addView(ImageView(host).apply {
                    setImageResource(R.drawable.ic_attention_check)
                    setColorFilter(accent)
                }, dp(18), dp(18))
                // The two microphone scenes can switch without reconnecting the live stream.
                isEnabled = !phone || (state == State.READY || state == State.ENDED) && rows.itemCount == 0
                isFocusable = isEnabled
                if (isEnabled) setOnClickListener {
                    popup.dismiss()
                    if (selected) return@setOnClickListener
                    if (scenes) switchScene(MeetingScene.entries[index])
                    else { rows.mode = index; render(); redraw() }
                } else alpha = .65f
            }
            menu.addView(item, -1, -2)
        }
        picker = popup
        anchor.chevron(true)
        popup.setOnDismissListener { anchor.chevron(); picker = null }
        popup.showAsDropDown(anchor, 0, 0, if (scenes) Gravity.START else Gravity.END)
    }

    init {
        setContentView(root)
        window?.apply {
            setLayout(-1, -1)
            statusBarColor = surface
            navigationBarColor = surface
            if (Color.red(surface) < 128) decorView.systemUiVisibility = 0
        }
        setCanceledOnTouchOutside(false)
        root.addView(row().apply {
            addView(ImageButton(host).apply {
                setImageResource(R.drawable.ic_navigation_back)
                setPaddingRelative(dp(4), 0, 0, 0)
                setColorFilter(ink)
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.meeting_exit)
                setOnClickListener { onBackPressed() }
            }, dp(40), dp(48))
            addView(FrameLayout(host).apply {
                addView(source.apply {
                    minHeight = dp(48)
                    chevron()
                    setOnClickListener { showPicker(source) }
                }, -2, -2)
            }, flex())
            addView(displayMode.apply {
                minHeight = dp(48)
                symbol(R.drawable.ic_settings_language)
                chevron()
                setOnClickListener { showPicker(displayMode) }
            })
        }, LinearLayout.LayoutParams(-1, -2).apply { marginStart = -dp(16) })
        root.addView(row().apply {
            minimumHeight = dp(36)
            addView(status, LinearLayout.LayoutParams(-2, -2))
            addView(elapsed, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            addView(Space(host), flex())
            addView(direction)
        }, -1, -2)
        notice.setOnClickListener { translatePending() }
        root.addView(notice)
        headline.gravity = Gravity.CENTER
        info.gravity = Gravity.CENTER
        info.setPadding(0, dp(14), 0, dp(14))
        empty.addView(headline)
        empty.addView(info)
        root.addView(FrameLayout(host).apply {
            addView(list, -1, -1)
            addView(ScrollView(host).apply { isFillViewport = true; addView(empty) }, -1, -1)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        rows.enablePinchZoom(list) { following }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, newState: Int) {
                following = newState == RecyclerView.SCROLL_STATE_IDLE && !view.canScrollVertically(1)
            }
        })
        primary.gravity = Gravity.CENTER
        primary.minHeight = dp(48)
        primary.setPadding(dp(16), 0, dp(16), 0)
        primary.background = round(accent, 24)
        primary.setOnClickListener { action() }
        microphone.setOnClickListener { toggleMicrophone() }
        speaker.setOnClickListener {
            if (!closing && chat && state == State.LIVE) {
                repliesMuted = !repliesMuted
                muteCall()
                render()
            }
        }
        end.apply {
            contentDescription = host.getString(R.string.meeting_stop)
            setImageResource(R.drawable.ic_screen_prompt_voice_stop)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setColorFilter(Color.rgb(202, 63, 55))
            background = round(0x25e65549, 24)
            setOnClickListener {
                if (chat) returnToAgent(stop = true) else {
                    stopCall()
                    if (state != State.ENDED) disconnected(0)
                }
            }
        }
        root.addView(row().apply {
            setPadding(0, dp(10), 0, 0)
            addView(hint, flex())
            addView(primary)
            for (button in listOf(speaker, microphone, end)) {
                addView(button, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(10) })
            }
        }, -1, -2)
        render()
    }

    fun open(initial: MeetingScene) {
        if (isShowing) return
        scene = initial
        render()
        show()
        if (scene != MeetingScene.PHONE) startCall()
    }

    private fun switchScene(next: MeetingScene) {
        val wasPaused = state == State.PAUSED || (state == State.LIVE && microphoneOff)
        val replacePeer = chat != (next == MeetingScene.CHAT)
        val active = state == State.CONNECTING || state == State.LIVE || wasPaused
        if (replacePeer && active && !resumeWithNewPeer) stopCall()
        scene = next
        scene.remember(host)
        error = 0
        if (scene == MeetingScene.PHONE) {
            render()
        } else if (wasPaused) {
            // Never resume the microphone just because the scene changed while paused.
            resumeWithNewPeer = resumeWithNewPeer || replacePeer
            state = State.PAUSED
            render()
        } else if (replacePeer || !active) startCall()
        else render()
    }

    fun toggleMicrophone() {
        if (closing || state !in setOf(State.LIVE, State.PAUSED)) return
        if (!chat || state == State.PAUSED) return action()
        chatMicOff = !chatMicOff
        muteCall()
        render()
    }

    private fun action() {
        if (closing) return
        when {
            scene == MeetingScene.PHONE -> switchScene(MeetingScene.EXTERNAL)
            state == State.PAUSED && resumeWithNewPeer -> startCall()
            state == State.LIVE || state == State.PAUSED -> {
                transcript.boundary()
                state = if (state == State.LIVE) State.PAUSED else State.LIVE
                muteCall()
                render()
            }
            !chat && state == State.ENDED && transcript.lines.isNotEmpty() -> {
                if (host.agentGoalInput.text?.isNotBlank() == true || host.agentInputAttachments.isNotEmpty()) {
                    Toast.makeText(host, R.string.meeting_busy, Toast.LENGTH_LONG).show()
                    return
                }
                val original = transcript.lines.joinToString("\n") { it.heading + " " + it.original }
                returnToAgent {
                    if (host.agentGoalInput.text.isNullOrBlank() && host.agentInputAttachments.isEmpty()) {
                        host.prefillAgentGoal(host.getString(R.string.meeting_draft, original))
                    }
                }
            }
            else -> startCall()
        }
    }

    private fun ImageButton.audioControl(off: Boolean, icon: Int, description: Int, enabled: Boolean) {
        visibility = View.VISIBLE
        isEnabled = enabled
        alpha = if (enabled) 1f else .5f
        setImageResource(icon)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setColorFilter(if (off) ink else accent)
        val fill = if (off) muted else accent
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf((fill and 0xffffff) or 0x30000000),
            round((fill and 0xffffff) or 0x20000000, 24), null)
        contentDescription = host.getString(description)
        if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = contentDescription
    }

    private fun render() {
        val active = state != State.READY && state != State.ENDED
        val phone = scene == MeetingScene.PHONE
        source.setText(scene.title)
        displayMode.setText(modes[rows.mode])
        if (chat && microphoneOff) status.symbol(R.drawable.ic_voice_call_mic_off)
        else if (state == State.LIVE) status.symbol(R.drawable.ic_voice_call_wave)
        else status.setCompoundDrawablesRelative(null, null, null, null)
        status.setText(when {
            phone -> R.string.meeting_unavailable
            error != 0 -> error
            chat && microphoneOff -> R.string.meeting_mic_off
            state == State.LIVE && chat -> R.string.voice_call_listening
            state == State.LIVE -> R.string.meeting_live
            state == State.PAUSED -> R.string.meeting_paused
            state == State.CONNECTING -> R.string.codex_voice_connecting
            state == State.ENDED -> R.string.meeting_finished
            else -> R.string.meeting_route
        })
        elapsed.visibility = if (state == State.LIVE) View.VISIBLE else View.GONE
        direction.setText(when {
            !chat -> R.string.meeting_direction
            repliesMuted -> R.string.meeting_sound_off
            else -> R.string.meeting_reply
        })
        direction.visibility = if (phone || error != 0 || (!chat && rows.mode == 0)) View.GONE else View.VISIBLE
        notice.visibility = if (notice.text.isBlank() || rows.mode == 0) View.GONE else View.VISIBLE
        empty.visibility = if (rows.itemCount > 0) View.GONE else View.VISIBLE
        (empty.parent as View).visibility = empty.visibility
        headline.setText(when {
            phone -> R.string.meeting_unavailable
            chat && microphoneOff -> R.string.meeting_mic_off
            state == State.LIVE -> R.string.meeting_wait
            active -> if (state == State.CONNECTING) R.string.codex_voice_connecting else R.string.meeting_paused
            else -> R.string.meeting_ready
        })
        info.setText(when {
            phone -> R.string.meeting_unsupported
            chat -> R.string.meeting_chat_notice
            else -> R.string.meeting_notice
        })
        val hasHistory = !chat && !active && transcript.lines.isNotEmpty()
        hint.setText(if (hasHistory) R.string.meeting_resume else R.string.meeting_silent)
        refreshRoute()
        hint.setTextColor(if (hasHistory) accent else muted)
        hint.minHeight = dp(48)
        hint.setOnClickListener(when {
            hasHistory -> View.OnClickListener { if (!closing) startCall() }
            chat && state == State.LIVE -> View.OnClickListener { host.agentVoiceConversation?.panel?.route?.performClick() }
            else -> null
        })
        hint.visibility = if (phone) View.GONE else View.VISIBLE
        primary.visibility = if (chat && active) View.GONE else View.VISIBLE
        if (chat && active) {
            speaker.audioControl(repliesMuted,
                if (repliesMuted) R.drawable.ic_voice_call_speaker_off else R.drawable.ic_voice_call_speaker,
                if (repliesMuted) R.string.meeting_sound_enable else R.string.meeting_sound_disable, state == State.LIVE)
            microphone.audioControl(microphoneOff,
                if (microphoneOff) R.drawable.ic_voice_call_mic_off else R.drawable.ic_voice_call_mic,
                if (microphoneOff) R.string.meeting_mic_enable else R.string.meeting_mic_disable, state != State.CONNECTING)
        } else {
            speaker.visibility = View.GONE
            microphone.visibility = View.GONE
        }
        primary.setText(when {
            phone -> R.string.meeting_switch
            state == State.PAUSED -> R.string.meeting_resume
            active -> R.string.meeting_pause
            hasHistory -> R.string.meeting_minutes
            else -> R.string.common_retry
        })
        primary.isEnabled = state != State.CONNECTING
        primary.alpha = if (primary.isEnabled) 1f else .55f
        if (!hasHistory && !phone) primary.symbol(if (active && state != State.PAUSED)
            R.drawable.ic_rich_pause else R.drawable.ic_rich_play, surface)
        else primary.setCompoundDrawablesRelative(null, null, null, null)
        end.contentDescription = host.getString(if (chat) R.string.meeting_chat_stop else R.string.meeting_stop)
        end.visibility = if (active) View.VISIBLE else View.GONE
    }

    fun refreshRoute() {
        if (chat) hint.text = if (state == State.LIVE || state == State.PAUSED && !resumeWithNewPeer)
            host.agentVoiceConversation?.communicationAudio?.label().orEmpty() else ""
    }

    fun conversationChanged(id: String): Boolean = journal != null && id != journal.conversationId

    fun showTaskStatus(token: String, title: String, message: Int, teamChat: String? = null,
                       attachments: List<AgentRichBlock> = emptyList()) {
        if (closing || !chat || state != State.LIVE) return
        val heading = host.getString(message) + " · " + host.getString(R.string.meeting_exit)
        val position = rows.task(token, heading, title, attachments) {
            returnToAgent {
                if (teamChat != null && host.agentTranscriptStore.conversation(teamChat)?.status == AgentConversationStatus.ACTIVE)
                    host.openAgentConversation(teamChat)
            }
        }
        if (empty.visibility == View.VISIBLE) render()
        if (position == rows.itemCount - 1) follow()
    }

    fun attachPeer(view: WebView) { root.addView(view, 1, 1) }

    fun connecting() {
        chatMicOff = false
        repliesMuted = false
        resumeWithNewPeer = false
        error = 0
        state = State.CONNECTING
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
    }

    fun connected() {
        transcript.newConnection()
        connectionStart = SystemClock.elapsedRealtime()
        if (firstStart == 0L) firstStart = connectionStart
        elapsed.base = firstStart
        elapsed.start()
        state = State.LIVE
        render()
    }

    fun disconnected(message: Int) {
        chatMicOff = false
        repliesMuted = false
        elapsed.stop()
        resumeWithNewPeer = false
        transcript.boundary()
        error = message
        state = State.ENDED
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (transcript.lines.isNotEmpty()) {
            debounce?.cancel()
            enqueue(transcript.lines.lastIndex)
            scope.launch { journal?.flush() }
        }
        render()
    }

    fun caption(raw: String, reply: Boolean = false) {
        if (state != State.LIVE || (reply && !chat) || (!reply && microphoneOff)) return
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val offset = connectionStart - firstStart
        val start = offset + data.optLong(1, SystemClock.elapsedRealtime() - connectionStart)
        val count = transcript.lines.size
        val speaker = if (!chat) "" else host.getString(if (reply) R.string.app_name else R.string.meeting_you)
        if (!transcript.append(data.optString(0), start, offset + data.optLong(2, start - offset),
                data.optString(3).takeUnless { it == "null" }.orEmpty(), speaker)) return
        journal?.changed(transcript.lines.lastIndex)
        if (transcript.lines.size > count) {
            val position = rows.itemCount - 1
            if (position > 0) rows.notifyItemChanged(position - 1)
            rows.notifyItemInserted(position)
            if (count == 0) render()
            if (count > 0) {
                journal?.changed(count - 1)
                enqueue(count - 1)
            }
        } else rows.notifyItemChanged(rows.captionPosition(count - 1))
        follow()
        debounce?.cancel()
        debounce = scope.launch {
            delay(400)
            enqueue(transcript.lines.lastIndex)
        }
    }

    fun taskMaterials() = if (chat && state == State.LIVE && isShowing && !closing)
        transcript.writtenChoices() else emptyList()

    fun reviewedMaterial(selected: List<MeetingTranscript.Written>): String? =
        if (chat && state == State.LIVE && isShowing && !closing) transcript.reviewedText(selected) else null

    fun displayText(text: String, visible: (() -> Unit)? = null) {
        if (state != State.LIVE || !chat || (!isShowing && !minimized) || closing) return
        val count = transcript.lines.size
        val index = transcript.addWritten(text, SystemClock.elapsedRealtime() - firstStart,
            host.getString(R.string.app_name)) ?: return
        val position = rows.captionPosition(index)
        if (index == count) {
            if (position > 0) rows.notifyItemChanged(position - 1)
            if (count > 0) enqueue(count - 1)
            journal?.changed(index)
            rows.notifyItemInserted(position)
            if (count == 0) render()
        }
        if (minimized || host.runtimePlaintextCleared) return
        val layout = list.layoutManager as LinearLayoutManager
        if (following) layout.scrollToPositionWithOffset(position, 0)
        val connection = connectionStart
        val deadline = SystemClock.elapsedRealtime() + 8_000
        list.doOnPreDraw {
            // A proposal dialog or a scene transition may still own focus on the first frame.
            // Recheck visibility without scrolling the user or acknowledging a different call.
            scope.launch {
                while (connection == connectionStart && state == State.LIVE && chat && !closing &&
                    isShowing && SystemClock.elapsedRealtime() < deadline) {
                    val row = layout.findViewByPosition(position)
                    if (row != null && list.hasWindowFocus() && !list.hasPendingAdapterUpdates() &&
                        row.isShown && row.getGlobalVisibleRect(android.graphics.Rect())) {
                        if (row.height > list.height) following = false
                        visible?.invoke()
                        break
                    }
                    if (visible == null) break
                    delay(120)
                }
            }
        }
        list.postInvalidateOnAnimation()
    }

    private fun enqueue(index: Int) {
        val line = transcript.lines[index]
        if (line.written) return
        if (line.translation != null || line.original.none { it in 'A'..'Z' || it in 'a'..'z' }) return
        pending.add(index)
        if (notice.text.isEmpty()) translatePending()
    }

    private fun translatePending() {
        if (pending.isEmpty() || translateJob?.isActive == true) return
        translateJob = scope.launch {
            try {
                if (!translator.isReady()) {
                    notice.setText(R.string.meeting_download)
                    render()
                    RemoteModelManager.getInstance().download(AttentionMlKitTranslator.model(),
                        DownloadConditions.Builder().requireWifi().build()).await()
                }
                notice.text = ""
                notice.visibility = View.GONE
                while (pending.isNotEmpty()) {
                    val i = pending.first()
                    val line = transcript.lines[i]
                    val text = line.original
                    val translated = translator.translate(MeetingTranscript.translationInput(text))
                    if (line.original == text) {
                        pending.remove(i)
                        line.translation = translated
                        journal?.changed(i)
                        rows.notifyItemChanged(rows.captionPosition(i))
                        follow()
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice.setText(R.string.meeting_failed)
                render()
            }
        }
    }

    private fun redraw() {
        rows.notifyItemRangeChanged(0, rows.itemCount)
        follow()
    }

    private fun follow() {
        if (following && rows.itemCount > 0) list.scrollToPosition(rows.itemCount - 1)
    }

    override fun onBackPressed() = returnToAgent()

    fun restore() {
        if (!minimized || disposed || closing) return
        minimized = false
        show()
        render()
        follow()
    }

    fun minimize(): Boolean {
        if (!chat || closing || disposed || state !in setOf(State.LIVE, State.PAUSED, State.CONNECTING)) return false
        if (!minimized) {
            minimized = true
            picker?.dismiss()
            hide()
            scope.launch { journal?.flush() }
        }
        return true
    }

    private fun returnToAgent(stop: Boolean = false, after: () -> Unit = {}) {
        if (closing) return
        if (!stop && minimize()) {
            after()
            return
        }
        closing = true
        if (state != State.READY && state != State.ENDED) {
            stopCall()
            if (state != State.ENDED) disconnected(0)
        }
        scope.launch {
            if (notice.text.isEmpty()) withTimeoutOrNull(900L) { translateJob?.join() }
            if (journal?.flush() == false) {
                closing = false
                Toast.makeText(host, R.string.meeting_write_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            dismiss()
            if (!host.isFinishing && !host.isDestroyed && !conversationChanged(host.agentRenderedConversationId)) after()
        }
    }

    override fun dismiss() {
        if (disposed || !isShowing && !minimized) return
        disposed = true
        minimized = false
        elapsed.stop()
        picker?.dismiss()
        if (state != State.ENDED) stopCall()
        if (!closing && journal != null) CoroutineScope(Dispatchers.Main.immediate).launch { journal.flush() }
        scope.cancel()
        translator.close()
        super.dismiss()
        onClose()
    }
}

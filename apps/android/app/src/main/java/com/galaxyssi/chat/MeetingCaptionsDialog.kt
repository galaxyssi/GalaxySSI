package com.galaxyssi.chat

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.*
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.OrientationHelper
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

    val persistent get() = this == PHONE || this == CHAT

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
    val sceneTitle get() = scene.title
    val chat get() = scene == MeetingScene.CHAT
    val phone get() = scene == MeetingScene.PHONE
    val persistent get() = scene.persistent
    private var phoneInput = PhoneMeetingAudio.Input.WAITING
    private var reconnecting = false
    private var chatMicOff = false
    var restoringMicrophone = false
        private set
    val microphoneOff get() = state == State.PAUSED || (chat && chatMicOff)
    private val volumePrefs = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
    private val volume = VoiceReplyVolume(volumePrefs.getInt("speaker_reply_percent", 100))
    val repliesMuted get() = volume.muted
    val replyGain get() = volume.gain
    private var volumeKey = KeyEvent.KEYCODE_UNKNOWN
    var minimized = false
        private set
    private var directMode = false
    private var disposed = false
    val ownerConversation get() = journal?.conversationId
    private var resumeWithNewPeer = false
    private var firstStart = 0L
    private var connectionStart = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val translator = AttentionMlKitTranslator()
    private val reverseTranslator = AttentionMlKitTranslator(toEnglish = true)
    private var volumeHint: Job? = null
    private val transcript = journal?.transcript ?: MeetingTranscript()
    private val floating = FloatingCaptions(transcript)
    private var overlay: MeetingCaptionOverlay? = null
    private var preparingOverlay = false
    private var awaitingOverlayPermission = false
    val canRunInBackground get() = persistent || preparingOverlay || overlay != null || messages.picking
    private val translationMode get() = if (overlay != null) 1 else rows.mode
    private var closing = false
    val assistant = MeetingAssistant(host, scope, transcript, ownerConversation,
        external = { scene == MeetingScene.EXTERNAL }, releaseMic = ::pauseForDictation,
        ended = { state == State.ENDED }, continueByVoice = { switchScene(MeetingScene.CHAT) }) {
        isShowing && !closing && !disposed && !chat &&
            state in setOf(State.LIVE, State.PAUSED, State.ENDED)
    }
    private val notes = ImageButton(host)
    private val rows = MeetingCaptionRows(host, transcript)
    private var historyPage: Job? = null
    private var historyBefore: Long? = null
    private val pending = linkedMapOf<MeetingTranscript.Line, Int?>()
    private var translateJob: Job? = null
    private var translationTick: Job? = null
    private val accent = host.getColor(R.color.agent_model_picker_accent)
    private val muted = host.getColor(R.color.agent_model_picker_muted)
    private val ink = host.getColor(R.color.text_primary)
    private val surface = host.getColor(R.color.surface_bg)
    private val pages = FrameLayout(host)
    private var minutesPage: View? = null
    private var minutesJob: Job? = null
    private var minutesAddedSecure = false
    private val root = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(surface)
        clipToPadding = false
        setPadding(dp(16), dp(4), dp(16), dp(14))
    }
    private val source = label(19, ink, true)
    private val modes = intArrayOf(R.string.meeting_source, R.string.meeting_both, R.string.meeting_zh)
    private val displayMode = label(15, accent, true)
    private val minimizeButton = ImageButton(host)
    internal var picker: PopupWindow? = null
        private set
    private val status = label(13, accent, true)
    private val elapsed = Chronometer(host).apply { textSize = 12f; setTextColor(muted) }
    private val usageButton = ImageButton(host)
    private var meter = VoiceUsage()
    private var retainUsage = false
    private var usageLink: CodexVoiceLink? = null
    private val usagePane = object : ScrollView(host) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = minOf(View.MeasureSpec.getSize(heightMeasureSpec), root.height / 3)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
        }
    }
    private var usageText: TextView? = null
    private var quotaRequest: String? = null
    private var quotaJob: Job? = null
    private var quotaResponse: ((org.json.JSONObject?) -> Unit)? = null
    private val direction = label(13, muted)
    private val notice = label(14, muted)
    private val phoneNotice = label(14, muted)
    private val headline = label(21, ink, true)
    private val info = label(16, muted)
    private val empty = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
    }
    private val list = RecyclerView(host).apply {
        layoutManager = object : LinearLayoutManager(host) {
            private val vertical = OrientationHelper.createVerticalHelper(this)

            override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
                super.onLayoutChildren(recycler, state)
                if (state.isPreLayout || !following || !rows.endsWithSpeech()) return
                // Only now are wrapping, font size, margins and the actual space above the controls known.
                val last = findViewByPosition(state.itemCount - 1) ?: return
                val overflow = vertical.getDecoratedEnd(last) - vertical.endAfterPadding
                if (overflow > 0) scrollVerticallyBy(overflow, recycler, state)
            }
        }
        adapter = rows
        itemAnimator = null
    }
    private val hint = label(13, muted)
    private val primary = label(16, surface, true)
    private val microphone = ImageButton(host)
    val messages = MeetingMessageComposer(host, scope, ownerConversation, transcript, ::showRequest, ::showResult) {
        !closing && !disposed && !minimized && isShowing && !reconnecting &&
            state in setOf(State.LIVE, State.PAUSED) && !resumeWithNewPeer && !host.runtimePlaintextCleared
    }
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
            val callOption = title == R.string.meeting_phone
            val item = row().apply {
                minimumHeight = dp(50)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                isSelected = selected
                if (selected) background = round((accent and 0xffffff) or 0x19000000)
                contentDescription = host.getString(title) + if (callOption) " · " + host.getString(R.string.meeting_phone_pickup) else ""
                addView(ImageView(host).apply {
                    setImageResource(icons[index])
                    setColorFilter(if (selected) accent else muted)
                }, dp(19), dp(19))
                addView(LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, dp(5), 0)
                    addView(label(15, if (selected) accent else ink, selected).apply { setText(title) })
                    if (callOption) addView(label(12, muted).apply { setText(R.string.meeting_phone_pickup) })
                }, flex())
                if (selected) addView(ImageView(host).apply {
                    setImageResource(R.drawable.ic_attention_check)
                    setColorFilter(accent)
                }, dp(18), dp(18))
                isFocusable = true
                setOnClickListener {
                    popup.dismiss()
                    if (selected) return@setOnClickListener
                    if (scenes) switchScene(MeetingScene.entries[index])
                    else {
                        rows.mode = index
                        if (index != 0) transcript.lines.indices.forEach(::enqueue)
                        render()
                        redraw()
                    }
                }
            }
            menu.addView(item, -1, -2)
        }
        picker = popup
        anchor.chevron(true)
        popup.setOnDismissListener { anchor.chevron(); picker = null }
        popup.showAsDropDown(anchor, 0, 0, if (scenes) Gravity.START else Gravity.END)
    }

    init {
        pages.addView(root, -1, -1)
        setContentView(pages)
        window?.apply {
            setLayout(-1, -1)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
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
            addView(minimizeButton.apply {
                setImageResource(R.drawable.ic_meeting_minimize)
                setColorFilter(accent)
                setPadding(dp(11), dp(12), dp(11), dp(12))
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.meeting_float)
                tooltipText = contentDescription
                setOnClickListener { requestOverlay() }
            }, dp(45), dp(48))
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
            addView(usageButton.apply {
                setImageResource(R.drawable.ic_health_data_chart)
                setColorFilter(muted)
                setPadding(dp(11), dp(11), dp(11), dp(11))
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.voice_usage_title)
                if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = contentDescription
                setOnClickListener { if (usagePane.visibility == View.VISIBLE) hideUsage() else presentUsage(false) }
            }, dp(40), dp(40))
            // A plain View with wrap_content height would consume all remaining dialog space.
            addView(View(host), LinearLayout.LayoutParams(0, 0, 1f))
            addView(direction.apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                minHeight = dp(40)
            }, LinearLayout.LayoutParams(-2, -2))
        }, -1, -2)
        root.addView(usagePane.apply { visibility = View.GONE }, -1, -2)
        notice.setOnClickListener { translatePending() }
        root.addView(notice)
        root.addView(phoneNotice.apply { setPadding(0, dp(6), 0, dp(8)) })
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
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                if (!chat || historyBefore == null || historyPage?.isActive == true) return
                val first = (view.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                if (first in 0..3 && (dy < 0 || !view.canScrollVertically(-1))) loadHistory()
            }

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
        direction.setOnClickListener {
            if (!closing && chat && state == State.LIVE) {
                volume.toggle()
                applyVolume()
            }
        }
        direction.setOnLongClickListener {
            chat && state == State.LIVE && host.agentVoiceConversation?.panel?.route?.performClick() == true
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
        root.addView(messages.previews, -1, -2)
        root.addView(row().apply {
            setPadding(0, dp(8), 0, 0)
            addView(messages.inputBar, flex())
            addView(hint, flex())
            messages.tray.addView(notes.apply {
                setImageResource(R.drawable.ic_agent_memory)
                setColorFilter(accent)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.meeting_assistant)
                if (android.os.Build.VERSION.SDK_INT >= 26) tooltipText = contentDescription
                setOnClickListener { assistant.open(minutes = false) }
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
            addView(primary)
            for (button in listOf(microphone, end)) {
                addView(button, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(6) })
            }
        }, -1, -2)
        root.addView(messages.tray, -1, -2)
        render()
    }

    fun open(initial: MeetingScene, direct: Boolean = false) {
        if (isShowing) return
        directMode = direct
        scene = initial
        if (direct) {
            check(chat)
            // Keep call lifecycle and journal, but never attach a transient full-screen window.
            minimized = true
            startCall()
            return
        }
        render()
        show()
        if (chat) loadHistory()
        if (scene != MeetingScene.PHONE) startCall()
    }

    private fun loadHistory() {
        val source = journal ?: return
        if (!chat || closing || disposed || host.runtimePlaintextCleared || historyPage?.isActive == true) return
        val before = historyBefore
        historyPage = scope.launch {
            val page = try {
                source.history(before, host.applicationContext)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                android.util.Log.w("GalaxySSIVoice", "Display history unavailable: " + failure.javaClass.simpleName)
                return@launch
            }
            if (!chat || closing || disposed || host.runtimePlaintextCleared || historyBefore != before) return@launch
            historyBefore = page.before
            if (page.rows.isEmpty()) return@launch
            val layout = list.layoutManager as LinearLayoutManager
            val anchor = layout.findFirstVisibleItemPosition()
            val top = layout.findViewByPosition(anchor)?.top
            rows.prepend(page.rows)
            if (empty.visibility == View.VISIBLE) render()
            if (before == null && following) follow()
            else if (anchor >= 0 && top != null)
                layout.scrollToPositionWithOffset(anchor + page.rows.size, top - list.paddingTop)
        }
    }

    private fun switchScene(next: MeetingScene) {
        if (scene == next) return
        hidePhoneMinutes()
        assistant.dismiss()
        hideUsage()
        val wasPaused = state == State.PAUSED || (state == State.LIVE && microphoneOff)
        val active = state == State.CONNECTING || state == State.LIVE || wasPaused
        // Switching modes retires the previous peer, unlike changing subtitle language or app focus.
        closeOverlay()
        floating.newScene()
        if (active && !resumeWithNewPeer) stopCall()
        historyPage?.cancel()
        historyBefore = null
        rows.clearHistory()
        scene = next
        if (chat) loadHistory()
        reconnecting = false
        scene.remember(host)
        error = 0
        if (phone) {
            state = State.READY
            resumeWithNewPeer = false
            phoneInput = PhoneMeetingAudio.Input.WAITING
            render()
        } else if (wasPaused) {
            // Never resume the microphone just because the scene changed while paused.
            resumeWithNewPeer = true
            state = State.PAUSED
            render()
        } else startCall()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        handleVolumeKey(event) || super.dispatchKeyEvent(event)

    fun handleVolumeKey(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_VOLUME_DOWN && key != KeyEvent.KEYCODE_VOLUME_UP) return false
        if (event.action == KeyEvent.ACTION_UP && key == volumeKey) {
            volumeKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || !chat ||
            state !in setOf(State.CONNECTING, State.LIVE) || closing) return false
        volume.speaker = host.agentVoiceConversation?.communicationAudio?.onSpeaker == true
        volume.step(key == KeyEvent.KEYCODE_VOLUME_UP)
        volumeKey = key
        applyVolume()
        if (minimized && event.repeatCount == 0) {
            if (directMode) host.agentVoiceConversation?.skydiveStatus(direction.text)
            else Toast.makeText(host, direction.text, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun applyVolume() {
        if (volume.speaker) volumePrefs.edit().putInt("speaker_reply_percent", volume.speakerPercent).apply()
        volumeHint?.cancel()
        volumeHint = scope.launch {
            delay(1800)
            volumeHint = null
            renderDirection()
        }
        muteCall()
        render()
    }

    fun toggleMicrophone() {
        if (closing || state !in setOf(State.LIVE, State.PAUSED)) return
        if (!chat || state == State.PAUSED) return action()
        chatMicOff = !chatMicOff
        muteCall()
        render()
    }

    private fun pauseForDictation(): Boolean {
        if (closing || disposed || scene != MeetingScene.EXTERNAL) return false
        if (state == State.PAUSED && resumeWithNewPeer) return true
        if (state !in setOf(State.PAUSED, State.LIVE)) return false
        stopCall()
        if (state != State.ENDED) return false
        resumeWithNewPeer = true
        state = State.PAUSED
        render()
        return true
    }

    fun phoneSignal(input: PhoneMeetingAudio.Input) {
        if (phone && state == State.LIVE && phoneInput != input) {
            phoneInput = input
            render()
        }
    }

    fun reconnectingPhone() {
        floating.clearPreview()
        if (!phone || disposed || closing) return
        transcript.boundary()
        reconnecting = true
        phoneInput = PhoneMeetingAudio.Input.WAITING
        render()
    }

    suspend fun flushDialogue() = !chat || journal?.flush() != false

    private var historyNotice = 0

    fun reconnectingChat() {
        if (!chat || disposed || closing) return
        floating.clearPreview()
        transcript.boundary()
        restoringMicrophone = false
        assistant.disconnected()
        usageLink = null
        // Do not call connecting(): it resets the user's microphone and speaker switches.
        state = State.CONNECTING
        reconnecting = true
        render()
    }

    private fun action() {
        if (closing) return
        when {
            state == State.PAUSED && resumeWithNewPeer -> startCall()
            state == State.LIVE || state == State.PAUSED -> {
                transcript.boundary()
                phoneInput = PhoneMeetingAudio.Input.WAITING
                state = if (state == State.LIVE) State.PAUSED else State.LIVE
                muteCall()
                render()
            }
            !chat && state == State.ENDED && hasMeetingContent() ->
                if (phone) showPhoneMinutes() else assistant.open(minutes = true)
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

    private fun hasMeetingContent() = (transcript.lines.lastIndex downTo (if (phone) floating.first else 0)).any {
        val line = transcript.lines[it]
        line.speaker.isBlank() && !line.written && line.original.isNotBlank()
    }

    private fun showPhoneMinutes() {
        if (minutesPage != null || !isShowing || closing || disposed) return
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        minutesAddedSecure = ((window?.attributes?.flags ?: 0) and secure) == 0
        window?.addFlags(secure)
        val page = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(16), dp(4), dp(16), dp(14))
        }
        page.addView(row().apply {
            addView(ImageButton(host).apply {
                setImageResource(R.drawable.ic_navigation_back)
                setColorFilter(ink)
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.meeting_back_captions)
                setOnClickListener { hidePhoneMinutes() }
            }, dp(40), dp(48))
            addView(label(19, ink, true).apply { setText(R.string.meeting_minutes) }, flex())
        }, -1, -2)
        val result = label(17, ink).apply {
            isSaveEnabled = false
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(12), 0, dp(12))
        }
        page.addView(ScrollView(host).apply { addView(result, -1, -2) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val action = label(16, accent, true).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER
            filterTouchesWhenObscured = true
        }
        page.addView(action, -1, -2)
        minutesPage = page
        root.visibility = View.GONE
        pages.addView(page, -1, -1)
        fun focused() = minutesPage === page && window?.decorView?.hasWindowFocus() == true
        fun generate() {
            if (minutesJob?.isActive == true) return
            action.visibility = View.GONE
            result.setText(R.string.meeting_minutes_generating)
            minutesJob = scope.launch {
                var canRetry = false
                try {
                    assistant.phoneMinutes(floating.first, ::focused) { text, retry ->
                        if (minutesPage === page) {
                            result.text = text
                            canRetry = retry
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    result.setText(R.string.agent_status_failed)
                    canRetry = true
                }
                if (canRetry) {
                    action.setText(R.string.common_retry)
                    action.setOnClickListener { if (focused()) generate() }
                    action.visibility = View.VISIBLE
                } else if (assistant.hasPhoneMinutes) {
                    action.setText(R.string.meeting_continue_voice)
                    action.setOnClickListener { if (focused()) assistant.followUpPhoneMinutes(result.text.toString()) }
                    action.visibility = View.VISIBLE
                }
            }
        }
        generate()
    }

    private fun hidePhoneMinutes() {
        val page = minutesPage ?: return
        minutesPage = null
        minutesJob?.cancel()
        minutesJob = null
        pages.removeView(page)
        root.visibility = View.VISIBLE
        if (minutesAddedSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun render() {
        val active = state != State.READY && state != State.ENDED
        val speakerActive = chat && active && host.agentVoiceConversation?.communicationAudio?.onSpeaker == true
        if (volume.speaker != speakerActive) {
            volume.speaker = speakerActive
            if (chat && state == State.LIVE) muteCall()
        }
        val phoneLive = phone && state == State.LIVE
        val silenced = phoneLive && phoneInput == PhoneMeetingAudio.Input.SILENCED
        source.setText(scene.title)
        minimizeButton.visibility = if (active && !resumeWithNewPeer) View.VISIBLE else View.GONE
        minimizeButton.isEnabled = state == State.LIVE && !reconnecting && !preparingOverlay
        minimizeButton.alpha = if (minimizeButton.isEnabled) 1f else .45f
        displayMode.setText(modes[rows.mode])
        if (silenced || (persistent && (microphoneOff || restoringMicrophone))) status.symbol(R.drawable.ic_voice_call_mic_off)
        else if (state == State.LIVE) status.symbol(R.drawable.ic_voice_call_wave)
        else status.setCompoundDrawablesRelative(null, null, null, null)
        status.setText(when {
            error != 0 -> error
            phone && microphoneOff -> R.string.meeting_mic_off
            reconnecting -> if (chat) R.string.codex_voice_reconnecting else R.string.meeting_phone_reconnecting
            phoneLive && phoneInput == PhoneMeetingAudio.Input.RESTORING -> R.string.meeting_mic_restoring
            silenced -> R.string.meeting_phone_silenced
            phoneLive && phoneInput == PhoneMeetingAudio.Input.WAITING -> R.string.meeting_phone_wait_audio
            phoneLive -> R.string.meeting_phone_live
            phone && state == State.READY -> R.string.meeting_phone_pickup
            chat && microphoneOff -> R.string.meeting_mic_off
            chat && restoringMicrophone -> R.string.meeting_mic_restoring
            state == State.LIVE && chat -> R.string.voice_call_listening
            state == State.LIVE -> R.string.meeting_live
            state == State.PAUSED -> R.string.meeting_paused
            state == State.CONNECTING -> R.string.codex_voice_connecting
            state == State.ENDED -> R.string.meeting_finished
            else -> R.string.meeting_route
        })
        elapsed.visibility = if (state == State.LIVE || (chat && reconnecting)) View.VISIBLE else View.GONE
        usageButton.visibility = if (!chat && usageLink != null && !phone) View.VISIBLE else View.GONE
        renderDirection()
        direction.visibility = if (error != 0 || (!chat && rows.mode == 0) || (phone && !active)) View.GONE else View.VISIBLE
        notice.visibility = if (notice.text.isBlank() || rows.mode == 0) View.GONE else View.VISIBLE
        empty.visibility = if (rows.itemCount > 0) View.GONE else View.VISIBLE
        (empty.parent as View).visibility = empty.visibility
        headline.setText(when {
            phone && microphoneOff -> R.string.meeting_mic_off
            reconnecting -> if (chat) R.string.codex_voice_reconnecting else R.string.meeting_phone_reconnecting
            phoneLive && phoneInput == PhoneMeetingAudio.Input.RESTORING -> R.string.meeting_mic_restoring
            silenced -> R.string.meeting_phone_blocked
            phone && !active -> R.string.meeting_phone_ready
            phoneLive && phoneInput == PhoneMeetingAudio.Input.WAITING -> R.string.meeting_phone_wait_audio
            chat && microphoneOff -> R.string.meeting_mic_off
            chat && restoringMicrophone -> R.string.meeting_mic_restoring
            state == State.LIVE -> R.string.meeting_wait
            active -> if (state == State.CONNECTING) R.string.codex_voice_connecting else R.string.meeting_paused
            else -> R.string.meeting_ready
        })
        info.setText(when {
            silenced -> R.string.meeting_phone_blocked_info
            phone && !active -> R.string.meeting_phone_info
            phone -> R.string.meeting_phone_capturing
            chat && historyNotice != 0 -> historyNotice
            chat -> R.string.meeting_chat_notice
            else -> R.string.meeting_notice
        })
        phoneNotice.visibility = if (phone && rows.itemCount > 0 && (!active || silenced)) View.VISIBLE else View.GONE
        if (phoneNotice.visibility == View.VISIBLE) phoneNotice.text = info.text
        val hasHistory = !chat && state == State.ENDED && hasMeetingContent()
        notes.visibility = if (!chat && state in setOf(State.LIVE, State.PAUSED))
            View.VISIBLE else View.GONE
        hint.setText(when {
            hasHistory -> R.string.meeting_resume
            phone -> R.string.meeting_phone_silent
            else -> R.string.meeting_silent
        })
        if (chat) hint.text = ""
        hint.setTextColor(if (hasHistory) accent else muted)
        hint.minHeight = dp(48)
        hint.setOnClickListener(when {
            hasHistory -> View.OnClickListener { if (!closing) startCall() }
            chat && state == State.LIVE -> View.OnClickListener { host.agentVoiceConversation?.panel?.route?.performClick() }
            else -> null
        })
        val compact = active && !resumeWithNewPeer
        hint.visibility = if (compact) View.GONE else View.VISIBLE
        messages.show(compact, chat)
        primary.visibility = if (compact) View.GONE else View.VISIBLE
        if (compact) {
            microphone.audioControl(microphoneOff,
                if (microphoneOff) R.drawable.ic_voice_call_mic_off else R.drawable.ic_voice_call_mic,
                if (microphoneOff) R.string.meeting_mic_enable else R.string.meeting_mic_disable, state != State.CONNECTING)
        } else {
            microphone.visibility = View.GONE
        }
        primary.setText(when {
            state == State.PAUSED -> R.string.meeting_resume
            active -> R.string.meeting_pause
            hasHistory -> R.string.meeting_minutes
            phone -> R.string.meeting_phone_start
            else -> R.string.common_retry
        })
        primary.isEnabled = state != State.CONNECTING
        primary.filterTouchesWhenObscured = phone && hasHistory
        primary.alpha = if (primary.isEnabled) 1f else .55f
        if (!hasHistory && !phone) primary.symbol(if (active && state != State.PAUSED)
            R.drawable.ic_rich_pause else R.drawable.ic_rich_play, surface)
        else primary.setCompoundDrawablesRelative(null, null, null, null)
        end.contentDescription = host.getString(if (chat) R.string.meeting_chat_stop else R.string.meeting_stop)
        end.visibility = if (active) View.VISIBLE else View.GONE
        refreshOverlay()
    }

    private fun renderDirection() {
        direction.isClickable = chat && state == State.LIVE
        direction.isLongClickable = direction.isClickable
        if (chat) direction.symbol(if (repliesMuted) R.drawable.ic_voice_call_speaker_off else R.drawable.ic_voice_call_speaker)
        else direction.setCompoundDrawablesRelative(null, null, null, null)
        direction.contentDescription = if (!chat) null else host.getString(
            if (repliesMuted) R.string.meeting_sound_enable else R.string.meeting_sound_disable)
        direction.text = when {
            !chat && rows.mode == 2 -> host.getString(R.string.meeting_direction_zh)
            !chat -> host.getString(R.string.meeting_direction)
            repliesMuted -> host.getString(R.string.meeting_sound_off)
            volumeHint?.isActive == true -> host.getString(R.string.meeting_reply_volume, replyGain)
            else -> host.getString(R.string.meeting_reply)
        }
    }

    fun refreshRoute() { if (chat && !disposed) render() }

    fun conversationChanged(id: String): Boolean = journal != null && id != journal.conversationId

    fun replyPlayback(token: String, enabled: Boolean) = rows.replyPlayback(token, enabled)

    fun showTaskStatus(token: String, title: String, message: Int, teamChat: String? = null,
                       attachments: List<AgentRichBlock> = emptyList(), replay: (() -> Unit)? = null,
                       stop: (() -> Unit)? = null, fileStatus: String? = null, desktopReply: Boolean = false,
                       visuals: List<AgentRichBlock> = emptyList(),
                       select: (() -> Unit)? = null) {
        if (closing || !chat || state != State.LIVE) return
        val heading = listOfNotNull(host.getString(message), fileStatus,
            host.getString(if (select == null) R.string.meeting_exit else R.string.voice_question_manual))
            .joinToString(" · ")
        val position = rows.task(token, heading, title, attachments, replay, stop, desktopReply, visuals) {
            if (select != null) select() else returnToAgent {
                if (teamChat != null && host.agentTranscriptStore.conversation(teamChat)?.status == AgentConversationStatus.ACTIVE)
                    host.openAgentConversation(teamChat)
            }
        }
        if (empty.visibility == View.VISIBLE) render()
        if (position == rows.itemCount - 1) follow()
    }

    private fun showRequest(turn: String, question: String, files: List<AgentInputAttachment>) {
        if (closing || disposed) return
        val position = rows.request(turn, elapsed.text.toString(), question, files.map { it.richBlock() })
        if (empty.visibility == View.VISIBLE) render()
        if (position == rows.itemCount - 1) follow()
    }

    private fun showResult(turn: String, answer: AgentTranscriptEntry?, failure: Int) {
        if (closing || disposed || host.runtimePlaintextCleared) return
        val position = rows.result(turn, elapsed.text.toString(), answer, failure)
        if (position == rows.itemCount - 1) follow()
    }

    fun attachPeer(view: WebView) { root.addView(view, 1, 1) }

    fun microphoneRecovery(lost: Boolean) {
        if (disposed || !chat || restoringMicrophone == lost) return
        restoringMicrophone = lost
        render()
    }

    fun connecting() {
        hidePhoneMinutes()
        historyNotice = 0
        reconnecting = false
        phoneInput = PhoneMeetingAudio.Input.WAITING
        restoringMicrophone = false
        chatMicOff = false
        volume.resetMute()
        resumeWithNewPeer = false
        error = 0
        state = State.CONNECTING
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
    }

    private fun mayRetainUsage() = !host.runtimePlaintextCleared && ownerConversation?.let { id ->
        runCatching { host.agentTranscriptStore.conversation(id)?.let { VoicePriorTask.allowed(it) } }.getOrNull()
    } == true

    fun connected(link: CodexVoiceLink? = null, historyStatus: Int = 0) {
        historyNotice = historyStatus
        reconnecting = false
        floating.clearPreview()
        transcript.newConnection()
        if (chat) assistant.chatConnected(link) else assistant.connect(link)
        messages.connected(link, chat)
        meter = VoiceUsage()
        usageLink = link
        retainUsage = !chat && link != null && mayRetainUsage()
        connectionStart = SystemClock.elapsedRealtime()
        if (firstStart == 0L) firstStart = connectionStart
        elapsed.base = firstStart
        elapsed.start()
        if (!phone || state != State.PAUSED) state = State.LIVE
        render()
    }

    fun disconnected(message: Int) {
        closeOverlay()
        reconnecting = false
        restoringMicrophone = false
        assistant.disconnected()
        messages.disconnected()
        hideUsage()
        if (usageLink != null) {
            if (retainUsage && mayRetainUsage()) {
                val snapshot = meter.encode(SystemClock.elapsedRealtime() - connectionStart)
                volumePrefs.edit().putString(VoiceUsage.LAST, snapshot).apply()
            }
            retainUsage = false
            usageLink = null
        }
        volumeHint?.cancel()
        volumeHint = null
        chatMicOff = false
        volume.resetMute()
        volumeKey = KeyEvent.KEYCODE_UNKNOWN
        elapsed.stop()
        resumeWithNewPeer = false
        transcript.boundary()
        error = message
        state = State.ENDED
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (transcript.lines.isNotEmpty()) {
            translationTick?.cancel()
            enqueue(transcript.lines.lastIndex)
            scope.launch { journal?.flush() }
        }
        render()
    }

    fun recordUsage(raw: String) {
        if (chat) return
        meter.accept(raw)
        usageText?.text = meter.summary(host)
    }

    fun receiveLimits(message: org.json.JSONObject) {
        val expected = quotaRequest ?: return
        if (message.opt("request_id") != expected) return
        quotaRequest = null
        quotaJob?.cancel()
        val data = if (message.optString("op") == "limits_denied") org.json.JSONObject().put("state", "denied")
            else message.optJSONObject("snapshot")
        quotaResponse?.invoke(data)
    }

    fun hideUsage() {
        quotaRequest = null
        quotaResponse = null
        usageText = null
        quotaJob?.cancel()
        usagePane.visibility = View.GONE
        usagePane.removeAllViews()
        usageButton.setColorFilter(muted)
        usageButton.isSelected = false
    }

    fun presentUsage(checkQuota: Boolean, read: ((String) -> Unit)? = null): Boolean {
        val target = usageLink ?: return false
        if (minimized || disposed || closing || quotaRequest != null || !isShowing ||
            host.runtimePlaintextCleared || window?.decorView?.hasWindowFocus() != true) return false
        hideUsage()
        // In chat, a spoken subscription query does not open or populate a connection meter.
        if (chat) {
            if (!checkQuota || read == null) return false
            val id = java.util.UUID.randomUUID().toString().replace("-", "")
            quotaRequest = id
            quotaResponse = { snapshot ->
                quotaResponse = null
                read(VoiceQuota.describe(host, snapshot, System.currentTimeMillis()))
            }
            target.limits(id)
            quotaJob = scope.launch {
                delay(12_000)
                if (quotaRequest == id) {
                    quotaRequest = null
                    quotaResponse?.invoke(org.json.JSONObject().put("state", "timeout"))
                }
            }
            return true
        }
        var requestedReadout = if (checkQuota) read else null
        val details = label(14, ink).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            text = meter.summary(host)
        }
        usageText = details
        val quota = label(14, ink).apply { setLineSpacing(dp(3).toFloat(), 1f) }
        val query = label(15, accent, true).apply {
            setText(R.string.voice_quota_action)
            minHeight = dp(48)
            setOnClickListener {
                if (quotaRequest != null || usageLink !== target) return@setOnClickListener
                val id = java.util.UUID.randomUUID().toString().replace("-", "")
                quotaRequest = id
                quota.setText(R.string.voice_quota_loading)
                isEnabled = false
                alpha = .55f
                target.limits(id)
                quotaJob?.cancel()
                quotaJob = scope.launch {
                    delay(12_000)
                    if (quotaRequest == id) {
                        quotaRequest = null
                        quotaResponse?.invoke(org.json.JSONObject().put("state", "timeout"))
                    }
                }
            }
        }
        quotaResponse = { snapshot ->
            quota.text = VoiceQuota.describe(host, snapshot, System.currentTimeMillis())
            requestedReadout?.invoke(quota.text.toString())
            requestedReadout = null
            quotaJob = scope.launch {
                delay(2100)
                query.isEnabled = true
                query.alpha = 1f
                while (snapshot?.optString("state") == "ok") {
                    quota.text = VoiceQuota.describe(host, snapshot, System.currentTimeMillis())
                    delay(15_000)
                }
            }
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(12))
            addView(label(14, ink, true).apply { setText(R.string.voice_usage_title) })
            addView(label(12, muted).apply { text = target.label })
            addView(Chronometer(host).apply {
                base = connectionStart
                setTextColor(ink)
                textSize = 19f
                setPadding(0, dp(6), 0, dp(12))
                start()
            })
            if (!checkQuota) addView(details)
            addView(query)
            addView(quota)
            if (checkQuota) addView(details)
        }
        usagePane.addView(body)
        usagePane.scrollTo(0, 0)
        usagePane.visibility = View.VISIBLE
        usageButton.setColorFilter(accent)
        usageButton.isSelected = true
        if (checkQuota) query.performClick() else read?.invoke(
            host.getString(R.string.voice_usage_duration, (SystemClock.elapsedRealtime() - connectionStart) / 1000) +
                "\n" + details.text)
        return true
    }

    fun captionPreview(raw: String): Boolean {
        if (state != State.LIVE || microphoneOff || (overlay == null && !phone)) return false
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return false
        val fragment = data.optString(1)
        if (overlay == null) return fragment.isNotBlank()
        val before = floating.preview?.original
        floating.delta(data.optString(0), fragment, if (chat) host.getString(R.string.meeting_you) else "")
        refreshOverlay()
        scheduleTranslation()
        return fragment.isNotBlank() && before != floating.preview?.original
    }

    fun caption(raw: String, reply: Boolean = false): Boolean {
        if (state != State.LIVE || (reply && !chat) || (!reply && microphoneOff)) return false
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return false
        val offset = connectionStart - firstStart
        val start = offset + data.optLong(1, SystemClock.elapsedRealtime() - connectionStart)
        val count = transcript.lines.size
        val speaker = if (!chat) "" else host.getString(if (reply) R.string.app_name else R.string.meeting_you)
        val id = data.optString(3).takeUnless { it == "null" }.orEmpty()
        val before = transcript.lines.lastOrNull()?.original
        if (!transcript.append(data.optString(0), start, offset + data.optLong(2, start - offset),
                id, speaker, partial = data.optBoolean(5))) return false
        floating.received(data.optBoolean(4), id)
        refreshOverlay()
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
        } else rows.textChanged(count - 1)
        follow()
        if (overlay != null && data.optBoolean(4)) enqueue(transcript.lines.lastIndex)
        scheduleTranslation()
        return count != transcript.lines.size || before != transcript.lines.lastOrNull()?.original
    }

    private fun scheduleTranslation() {
        // Sample continuous speech too; restarting a debounce on every token can starve translation.
        if (translationTick?.isActive != true) {
            translationTick = scope.launch {
                delay(if (overlay != null) 300L else 500L)
                if (transcript.lines.isNotEmpty()) enqueue(transcript.lines.lastIndex)
                floating.preview?.let { enqueue(null, it) }
            }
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
        refreshOverlay()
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
                    val row = layout.findViewByPosition(rows.captionPosition(index))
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

    private fun enqueue(index: Int) = enqueue(index, transcript.lines[index])

    private fun enqueue(index: Int?, line: MeetingTranscript.Line) {
        if (line.written || line.translation != null || translationMode == 0) return
        val chinese = MeetingTranscript.chineseSource(line.original) ?: return
        if (chinese && translationMode != 1) return
        pending[line] = index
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
                    val line = if (overlay != null) pending.keys.last() else pending.keys.first()
                    val i = pending.remove(line)
                    if (i == null && line !== floating.preview) continue
                    val text = line.original
                    val chinese = MeetingTranscript.chineseSource(text)
                    if (line.translation != null || translationMode == 0 || chinese == null || chinese && translationMode != 1) continue
                    val translated = try {
                        if (chinese) reverseTranslator.translate(text)
                        else translator.translate(MeetingTranscript.translationInput(text))
                    } catch (failure: Exception) {
                        if (i != null || line === floating.preview) pending[line] = i
                        throw failure
                    }
                    val before = line.displayTranslation
                    if (line.acceptTranslation(text, translated)) {
                        refreshOverlay()
                        if (i == null) continue
                        if (line.original == text) journal?.changed(i)
                        if (before != line.displayTranslation || line.original == text && before == null) {
                            rows.textChanged(i)
                            follow()
                        }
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
        if (!following || rows.itemCount == 0) return
        val last = rows.itemCount - 1
        if (list.findViewHolderForAdapterPosition(last) == null || !rows.endsWithSpeech()) {
            list.scrollToPosition(last)
        }
    }

    override fun onBackPressed() {
        if (messages.closeTray()) return
        if (minutesPage != null) return hidePhoneMinutes()
        if (usagePane.visibility == View.VISIBLE) hideUsage() else returnToAgent()
    }

    private fun requestOverlay() {
        if (preparingOverlay || overlay != null || !isShowing || state != State.LIVE || closing || disposed) return
        preparingOverlay = true
        val prepared = host.agentVoiceConversation?.prepareCaptionOverlay(this, scene.title) {
            if (!preparingOverlay || disposed || closing) return@prepareCaptionOverlay
            if (Settings.canDrawOverlays(host)) {
                openOverlay()
            } else {
                awaitingOverlayPermission = true
                Toast.makeText(host, R.string.meeting_float_permission, Toast.LENGTH_LONG).show()
                try {
                    host.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + host.packageName)))
                } catch (_: RuntimeException) {
                    overlayFailed()
                }
            }
        }
        if (prepared != true) overlayFailed()
    }

    fun resumeOverlayPermission() {
        if (awaitingOverlayPermission) {
            awaitingOverlayPermission = false
            if (Settings.canDrawOverlays(host)) openOverlay() else closeOverlay()
        }
    }

    private fun openOverlay() {
        if (!isShowing || state != State.LIVE || disposed || closing) return closeOverlay()
        try {
            overlay = MeetingCaptionOverlay(host, {
                if (!RealtimeVoiceService.returnToMeeting(host)) {
                    Toast.makeText(host, R.string.meeting_float_error, Toast.LENGTH_SHORT).show()
                }
            }, ::overlayFailed, phone = phone)
            refreshOverlay()
            overlay?.show()
        } catch (_: RuntimeException) {
            return overlayFailed()
        }
        preparingOverlay = false
        if (!minimize()) return closeOverlay()
        floating.recentIndices().forEach { enqueue(it) }
        host.agentVoiceConversation?.updateVoiceIcon()
        host.moveTaskToBack(true)
    }

    private fun refreshOverlay() {
        val window = overlay ?: return
        val idle = if (state == State.LIVE && !microphoneOff && !reconnecting &&
            !restoringMicrophone && (!phone || phoneInput == PhoneMeetingAudio.Input.SIGNAL))
            host.getString(R.string.meeting_wait) else status.text.toString()
        val placeholder = when {
            notice.text.isEmpty() -> R.string.meeting_float_translating
            notice.text == host.getString(R.string.meeting_download) -> R.string.meeting_download
            else -> R.string.meeting_float_failed
        }
        window.update(floating.block(idle, host.getString(placeholder)),
            restoring = phone && (reconnecting || phoneInput == PhoneMeetingAudio.Input.RESTORING))
    }

    private fun closeOverlay() {
        if (!preparingOverlay && overlay == null) return
        awaitingOverlayPermission = false
        preparingOverlay = false
        floating.clearPreview()
        overlay?.close()
        overlay = null
        host.agentVoiceConversation?.releaseCaptionOverlay(this)
    }

    private fun overlayFailed() {
        // The return intent must consume the original lease before restore() releases it.
        if (!minimized || !RealtimeVoiceService.returnToMeeting(host)) closeOverlay()
        Toast.makeText(host, R.string.meeting_float_error, Toast.LENGTH_LONG).show()
    }

    fun restore() {
        if (!minimized || disposed || closing) return
        closeOverlay()
        minimized = false
        show()
        render()
        follow()
    }

    fun minimize(): Boolean {
        if (!canRunInBackground || closing || disposed || state !in setOf(State.LIVE, State.PAUSED, State.CONNECTING)) return false
        if (!minimized) {
            minimized = true
            hideUsage()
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
        messages.dispose()
        closeOverlay()
        hidePhoneMinutes()
        assistant.dismiss()
        hideUsage()
        minimized = false
        elapsed.stop()
        picker?.dismiss()
        if (state != State.ENDED) stopCall()
        if (!closing && journal != null) CoroutineScope(Dispatchers.Main.immediate).launch { journal.flush() }
        scope.cancel()
        translator.close()
        reverseTranslator.close()
        super.dismiss()
        onClose()
    }
}

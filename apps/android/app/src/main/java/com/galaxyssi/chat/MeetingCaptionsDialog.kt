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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import org.json.JSONArray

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
    private var sourceIndex = 0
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
    private val sources = intArrayOf(R.string.meeting_onsite, R.string.meeting_external, R.string.meeting_phone)
    private val root = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(surface)
        setPadding(dp(16), dp(4), dp(16), dp(14))
    }
    private val source = label(16, ink, true)
    private val modes = row()
    private val status = label(13, accent, true)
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
    private fun TextView.symbol(drawable: Int, color: Int = accent, right: Boolean = false) {
        val icon = host.getDrawable(drawable)?.mutate()?.apply {
            setTint(color)
            setBounds(0, 0, dp(19), dp(19))
        }
        compoundDrawablePadding = dp(6)
        setCompoundDrawablesRelative(if (right) null else icon, null, if (right) icon else null, null)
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
        val size = SeekBar(host).apply {
            visibility = View.GONE
            contentDescription = host.getString(R.string.meeting_size)
            max = MeetingCaptionRows.MAX_SIZE - MeetingCaptionRows.MIN_SIZE
            progress = rows.size - MeetingCaptionRows.MIN_SIZE
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    rows.size = MeetingCaptionRows.MIN_SIZE + value
                    redraw()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        root.addView(row().apply {
            addView(ImageButton(host).apply {
                setImageResource(R.drawable.ic_navigation_back)
                setColorFilter(ink)
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.meeting_exit)
                setOnClickListener { onBackPressed() }
            }, dp(42), dp(48))
            addView(label(21, ink, true).apply { setText(R.string.meeting_title) }, flex())
            addView(label(19, ink, true).apply {
                text = "Aa"
                gravity = Gravity.CENTER
                contentDescription = host.getString(R.string.meeting_size)
                setOnClickListener { size.visibility = if (size.visibility == View.GONE) View.VISIBLE else View.GONE }
            }, dp(48), dp(48))
        }, -1, -2)
        root.addView(size, -1, dp(48))
        source.minHeight = dp(48)
        source.symbol(R.drawable.ic_chevron_down, muted, true)
        source.setOnClickListener {
            PopupMenu(host, source).apply {
                sources.forEachIndexed { i, title -> menu.add(0, i, i, title) }
                setOnMenuItemClickListener { sourceIndex = it.itemId; error = 0; render(); true }
            }.show()
        }
        root.addView(source)
        modes.setPadding(dp(3), dp(3), dp(3), dp(3))
        modes.background = round(host.getColor(R.color.page_bg))
        listOf(R.string.meeting_source, R.string.meeting_both, R.string.meeting_zh).forEachIndexed { i, title ->
            modes.addView(label(15, ink).apply {
                setText(title)
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setOnClickListener { rows.mode = i; render(); redraw() }
            }, flex())
        }
        root.addView(modes, -1, -2)
        root.addView(row().apply {
            minimumHeight = dp(44)
            addView(status, flex())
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
        end.apply {
            contentDescription = host.getString(R.string.meeting_stop)
            setImageResource(R.drawable.ic_screen_prompt_voice_stop)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setColorFilter(Color.rgb(202, 63, 55))
            background = round(0x25e65549, 24)
            setOnClickListener { stopCall() }
        }
        root.addView(row().apply {
            setPadding(0, dp(10), 0, 0)
            addView(hint, flex())
            addView(primary)
            addView(end, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(10) })
        }, -1, -2)
        render()
    }

    private fun action() {
        if (closing) return
        when {
            sourceIndex == 2 -> { sourceIndex = 1; render() }
            state == State.LIVE || state == State.PAUSED -> {
                muteCall()
                transcript.boundary()
                state = if (state == State.LIVE) State.PAUSED else State.LIVE
                render()
            }
            state == State.ENDED && rows.itemCount > 0 -> {
                if (host.agentGoalInput.text?.isNotBlank() == true || host.agentInputAttachments.isNotEmpty()) {
                    Toast.makeText(host, R.string.meeting_busy, Toast.LENGTH_LONG).show()
                    return
                }
                val original = transcript.lines.joinToString("\n") { it.time + " " + it.original }
                returnToAgent {
                    if (host.agentGoalInput.text.isNullOrBlank() && host.agentInputAttachments.isEmpty()) {
                        host.prefillAgentGoal(host.getString(R.string.meeting_draft, original))
                    }
                }
            }
            else -> startCall()
        }
    }

    private fun render() {
        val active = state != State.READY && state != State.ENDED
        val phone = sourceIndex == 2
        source.setText(sources[sourceIndex])
        source.isEnabled = !active && rows.itemCount == 0
        if (!source.isEnabled) source.setCompoundDrawablesRelative(null, null, null, null)
        else source.symbol(R.drawable.ic_chevron_down, muted, true)
        for (i in 0..2) (modes.getChildAt(i) as TextView).apply {
            isSelected = i == rows.mode
            background = if (isSelected) round(surface, 6) else null
            setTextColor(if (isSelected) accent else ink)
            setTypeface(Typeface.DEFAULT, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
        }
        status.setText(when {
            phone -> R.string.meeting_unavailable
            error != 0 -> error
            state == State.LIVE -> R.string.meeting_live
            state == State.PAUSED -> R.string.meeting_paused
            state == State.CONNECTING -> R.string.codex_voice_connecting
            state == State.ENDED -> R.string.meeting_finished
            else -> R.string.meeting_route
        })
        direction.setText(R.string.meeting_direction)
        direction.visibility = if (phone || rows.mode == 0) View.GONE else View.VISIBLE
        notice.visibility = if (notice.text.isBlank() || rows.mode == 0) View.GONE else View.VISIBLE
        empty.visibility = if (rows.itemCount > 0) View.GONE else View.VISIBLE
        (empty.parent as View).visibility = empty.visibility
        headline.setText(when {
            phone -> R.string.meeting_unavailable
            state == State.LIVE -> R.string.meeting_wait
            active -> if (state == State.CONNECTING) R.string.codex_voice_connecting else R.string.meeting_paused
            else -> R.string.meeting_ready
        })
        info.setText(if (phone) R.string.meeting_unsupported else R.string.meeting_notice)
        info.visibility = if (active) View.GONE else View.VISIBLE
        val hasHistory = !active && rows.itemCount > 0
        hint.setText(if (hasHistory) R.string.meeting_resume else R.string.meeting_silent)
        hint.setTextColor(if (hasHistory) accent else muted)
        hint.minHeight = dp(48)
        hint.setOnClickListener(if (hasHistory) View.OnClickListener { if (!closing) startCall() } else null)
        hint.visibility = if (phone) View.GONE else View.VISIBLE
        primary.setText(when {
            phone -> R.string.meeting_switch
            state == State.PAUSED -> R.string.meeting_resume
            active -> R.string.meeting_pause
            hasHistory -> R.string.meeting_minutes
            else -> R.string.meeting_start
        })
        primary.isEnabled = state != State.CONNECTING
        primary.alpha = if (primary.isEnabled) 1f else .55f
        if (!hasHistory && !phone) primary.symbol(if (active && state != State.PAUSED)
            R.drawable.ic_rich_pause else R.drawable.ic_rich_play, surface)
        else primary.setCompoundDrawablesRelative(null, null, null, null)
        end.visibility = if (active) View.VISIBLE else View.GONE
    }

    fun conversationChanged(id: String): Boolean = journal != null && id != journal.conversationId

    fun attachPeer(view: WebView) { root.addView(view, 1, 1) }

    fun connecting() {
        error = 0
        state = State.CONNECTING
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        render()
    }

    fun connected() {
        connectionStart = SystemClock.elapsedRealtime()
        if (firstStart == 0L) firstStart = connectionStart
        state = State.LIVE
        render()
    }

    fun disconnected(message: Int) {
        transcript.boundary()
        error = message
        state = State.ENDED
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (rows.itemCount > 0) {
            debounce?.cancel()
            enqueue(rows.itemCount - 1)
            scope.launch { journal?.flush() }
        }
        render()
    }

    fun caption(raw: String) {
        if (state != State.LIVE) return
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val offset = connectionStart - firstStart
        val start = offset + data.optLong(1, SystemClock.elapsedRealtime() - connectionStart)
        val count = rows.itemCount
        if (!transcript.append(data.optString(0), start, offset + data.optLong(2, start - offset),
                data.optString(3).takeUnless { it == "null" }.orEmpty())) return
        if (count > 0) rows.notifyItemChanged(count - 1)
        if (count > 0 && rows.itemCount > count) journal?.changed(count - 1)
        journal?.changed(rows.itemCount - 1)
        if (rows.itemCount > count) {
            rows.notifyItemInserted(count)
            if (count == 0) render()
            if (count > 0) enqueue(count - 1)
        }
        follow()
        debounce?.cancel()
        debounce = scope.launch {
            delay(400)
            enqueue(rows.itemCount - 1)
        }
    }

    private fun enqueue(index: Int) {
        val line = transcript.lines[index]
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
                        rows.notifyItemChanged(i)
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

    private fun returnToAgent(after: () -> Unit = {}) {
        if (closing) return
        closing = true
        if (state != State.READY && state != State.ENDED) stopCall()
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
        if (!isShowing) return
        stopCall()
        if (!closing && journal != null) CoroutineScope(Dispatchers.Main.immediate).launch { journal.flush() }
        scope.cancel()
        translator.close()
        super.dismiss()
        onClose()
    }
}

package com.galaxyssi.chat

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

internal class MeetingCaptionRows(private val host: MainActivity, private val transcript: MeetingTranscript) :
    RecyclerView.Adapter<MeetingCaptionRows.Row>() {
    var mode = 1
    companion object {
        const val MIN_SIZE = 12
        const val MAX_SIZE = 36
    }
    private val preferences = host.getSharedPreferences("galaxyssi_voice_conversation", 0)
    var size = preferences.getInt("meeting_text_sp", 16).coerceIn(MIN_SIZE, MAX_SIZE)
        set(value) {
            field = value.coerceIn(MIN_SIZE, MAX_SIZE)
            preferences.edit().putInt("meeting_text_sp", field).apply()
        }
    private val accent = host.getColor(R.color.agent_model_picker_accent)
    private val muted = host.getColor(R.color.agent_model_picker_muted)
    private val ink = host.getColor(R.color.text_primary)

    private val localIdentity by lazy { GalaxySSICrypto.localIdentitySha256() }

    class Row(root: LinearLayout, val bar: View, val avatar: ImageView, val time: TextView, val sub: TextView,
              val main: TextView, val files: LinearLayout, val replay: ImageButton) :
        RecyclerView.ViewHolder(root)

    // Tasks already have Agent entries. Keep them out of the journal, translation and export inputs.
    private data class Task(val token: String, val desktopReply: Boolean, val line: MeetingTranscript.Line,
                            val files: List<AgentRichBlock> = emptyList(), val replay: (() -> Unit)? = null,
                            val stop: (() -> Unit)? = null, val visuals: List<AgentRichBlock> = emptyList(),
                            val open: (() -> Unit)? = null, val userInputs: List<AgentRichBlock>? = null,
                            val status: Int = 0, val answerBlocks: List<AgentRichBlock>? = null)
    // Slot indices never include history. Prepending a page cannot move a reply to a different task.
    private val history = mutableListOf<VoiceDisplayHistory.Row>()
    val historyCount get() = history.size
    private val tasks = mutableMapOf<Int, Task>()
    private val slots = MeetingTaskSlots(transcript)
    private val textPayload = Any()
    private val playingReplies = mutableSetOf<String>()

    fun replyPlayback(token: String, enabled: Boolean) {
        val changed = if (enabled) playingReplies.add(token) else playingReplies.remove(token)
        if (changed) slots.position(token, true)?.let { notifyItemChanged(historyCount + it) }
    }
    private val artifacts by lazy {
        AgentRichContentView(host, {}, { action ->
            when (action.verb) {
                "preview_runtime_artifact" -> host.previewRuntimeArtifact(action.value)
                "save_runtime_artifact" -> host.saveRuntimeArtifact(action.value)
            }
        }, { _, _ -> })
    }

    fun prepend(items: List<VoiceDisplayHistory.Row>) {
        if (items.isEmpty()) return
        history.addAll(0, items)
        notifyItemRangeInserted(0, items.size)
    }

    fun clearHistory() {
        val count = historyCount
        history.clear()
        if (count > 0) notifyItemRangeRemoved(0, count)
    }

    override fun getItemCount() = historyCount + slots.size

    fun captionPosition(index: Int) = historyCount + slots.captionPosition(index)

    fun textChanged(index: Int) = notifyItemChanged(captionPosition(index), textPayload)

    fun endsWithSpeech(): Boolean {
        val last = transcript.lines.lastOrNull() ?: return false
        return !last.written && captionPosition(transcript.lines.lastIndex) == itemCount - 1
    }

    fun request(turn: String, time: String, text: String, inputs: List<AgentRichBlock>): Int {
        val line = MeetingTranscript.Line(time, text, 0L, host.getString(R.string.meeting_you), written = true)
        return put(Task(turn, false, line, userInputs = inputs, status = R.string.meeting_private_busy))
    }

    fun result(turn: String, time: String, answer: AgentTranscriptEntry?, failure: Int): Int? {
        val start = slots.position(turn) ?: return null
        val request = tasks[start]?.takeIf { it.userInputs != null } ?: return null
        if (request.status != R.string.meeting_private_busy || answer != null && answer.turnId != turn) return null
        tasks[start] = request.copy(status = failure)
        notifyItemChanged(historyCount + start)
        if (answer == null) return null
        val line = MeetingTranscript.Line(time, answer.text.trim(), 0L, host.getString(R.string.app_name), written = true)
        return put(Task(turn, false, line, answerBlocks = VoiceAnswerBlocks.forEntry(answer)))
    }

    fun task(token: String, heading: String, text: String, files: List<AgentRichBlock>,
             replay: (() -> Unit)? = null, stop: (() -> Unit)? = null, desktopReply: Boolean = false,
             visuals: List<AgentRichBlock> = emptyList(),
             open: () -> Unit): Int {
        if (desktopReply && slots.position(token, true) == null) {
            slots.position(token)?.let { start ->
                val request = tasks.getValue(start)
                val done = MeetingTranscript.Line(host.getString(R.string.agent_task_status_completed),
                    request.line.original, 0L, request.line.speaker, written = true)
                tasks[start] = request.copy(line = done, stop = null, replay = null, files = emptyList(), visuals = emptyList())
                notifyItemChanged(historyCount + start)
            }
        }
        val speaker = if (desktopReply) "Codex" else host.getString(R.string.app_name)
        val line = MeetingTranscript.Line(heading, text, 0L, speaker, written = true)
        return put(Task(token, desktopReply, line, files, replay, stop, visuals, open))
    }

    private fun put(task: Task): Int {
        val slot = slots.put(task.token, task.desktopReply || task.answerBlocks != null)
        val position = historyCount + slot
        val previous = tasks.put(slot, task)
        if (previous == null) {
            if (position > 0) notifyItemChanged(position - 1)
            notifyItemInserted(position)
        } else notifyItemChanged(position)
        return position
    }

    fun enablePinchZoom(list: RecyclerView, following: () -> Boolean) {
        val detector = ScaleGestureDetector(host, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var scaled = 0f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaled = size.toFloat()
                return itemCount > 0
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaled = (scaled * detector.scaleFactor).coerceIn(MIN_SIZE.toFloat(), MAX_SIZE.toFloat())
                val next = scaled.roundToInt()
                if (next == size) return true
                val anchor = list.findChildViewUnder(detector.focusX, detector.focusY)
                val position = anchor?.let(list::getChildAdapterPosition) ?: RecyclerView.NO_POSITION
                size = next
                notifyItemRangeChanged(0, itemCount)
                if (following()) {
                    list.scrollToPosition(itemCount - 1)
                } else if (anchor != null && position != RecyclerView.NO_POSITION) {
                    (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, anchor.top)
                }
                return true
            }
        }).apply {
            isQuickScaleEnabled = false
            isStylusScaleEnabled = false
        }
        list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                detector.onTouchEvent(e)
                // Take over only after the second finger lands; ordinary swipes stay with the list.
                return e.actionMasked == MotionEvent.ACTION_POINTER_DOWN
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                detector.onTouchEvent(e)
            }
        })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
        val root = LinearLayout(host)
        root.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = host.dp(12) }
        val bar = View(host)
        root.addView(bar, host.dp(3), -1)
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(12), host.dp(10), host.dp(10), host.dp(12))
        }
        root.addView(body, -1, -2)
        val avatar = ImageView(host).apply {
            background = GradientDrawable().apply { cornerRadius = host.dp(6).toFloat() }
            clipToOutline = true
        }
        val time = TextView(host).apply { textSize = 12f }
        val replay = ImageButton(host).apply {
            filterTouchesWhenObscured = true
            val attr = android.util.TypedValue()
            host.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attr, true)
            setBackgroundResource(attr.resourceId)
        }
        body.addView(LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(avatar, LinearLayout.LayoutParams(host.dp(22), host.dp(22)).apply { marginEnd = host.dp(7) })
            addView(time, LinearLayout.LayoutParams(0, -2, 1f))
            addView(replay, host.dp(48), host.dp(48))
        }, -1, -2)
        fun line() = TextView(host).also { body.addView(it, -1, -2) }
        val sub = line().apply { setTextColor(muted) }
        val main = line().apply { setTextColor(ink); setLineSpacing(0f, 1.1f) }
        val files = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        body.addView(files, -1, -2)
        return Row(root, bar, avatar, time, sub, main, files, replay)
    }

    override fun onBindViewHolder(holder: Row, position: Int, payloads: MutableList<Any>) {
        val slot = position - historyCount
        if (slot >= 0 && payloads.isNotEmpty() && payloads.all { it === textPayload } && slot !in tasks &&
            holder.files.childCount == 0 && !transcript.lines[slots.captionIndex(slot)].written) {
            bindText(holder, transcript.lines[slots.captionIndex(slot)], position == itemCount - 1)
        } else onBindViewHolder(holder, position)
    }

    private fun historicalLine(row: VoiceDisplayHistory.Row): MeetingTranscript.Line {
        val speaker = when (row.speaker) {
            VoiceDisplayHistory.Speaker.USER -> host.getString(R.string.meeting_you)
            VoiceDisplayHistory.Speaker.CODEX -> "Codex"
            VoiceDisplayHistory.Speaker.ASSISTANT -> host.getString(R.string.app_name)
        }
        val date = DateUtils.formatDateTime(host, row.timestamp, DateUtils.FORMAT_SHOW_DATE or
            DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME)
        val stamp = if (row.offset.isBlank()) date else "$date · ${row.offset}"
        return MeetingTranscript.Line(stamp, row.text, 0L, speaker, written = true)
    }

    override fun onBindViewHolder(holder: Row, position: Int) {
        val old = history.getOrNull(position)
        val slot = position - historyCount
        val task = tasks[slot]
        val action = task?.stop ?: task?.replay
        holder.replay.apply {
            visibility = if (action == null) View.GONE else View.VISIBLE
            setOnClickListener(action?.let { invoke -> View.OnClickListener { invoke() } })
            if (action != null) {
                val stop = task?.stop != null
                val codex = !stop && task?.desktopReply == true
                val playing = codex && task != null && task.token in playingReplies
                setImageResource(when {
                    stop -> R.drawable.ic_agent_progress_close
                    codex && !playing -> R.drawable.ic_voice_call_speaker_off
                    else -> R.drawable.ic_voice_call_speaker
                })
                setColorFilter(if (stop) ink else if (codex && !playing) muted else accent)
                contentDescription = host.getString(when {
                    stop -> R.string.voice_desktop_stop
                    playing -> R.string.voice_readout_stop
                    else -> R.string.voice_readout_replay
                })
                tooltipText = contentDescription
            }
        }
        val caption = old?.let(::historicalLine) ?: task?.line ?: transcript.lines[slots.captionIndex(slot)]
        val header = holder.time.parent as View
        header.setOnClickListener(task?.open?.let { open -> View.OnClickListener { open() } })
        header.isClickable = task?.open != null
        header.minimumHeight = if (header.isClickable) host.dp(44) else 0
        holder.files.removeAllViews()
        val userInput = task?.userInputs != null || old?.speaker == VoiceDisplayHistory.Speaker.USER
        val blocks = when {
            old != null -> old.blocks
            task?.userInputs != null -> task.userInputs
            task?.answerBlocks != null -> task.answerBlocks
            !caption.written -> emptyList()
            task == null || task.desktopReply || task.replay != null || task.visuals.isNotEmpty() ->
                VoiceAnswerBlocks.presentation(caption.original, task?.visuals.orEmpty())
            else -> emptyList()
        }
        if (blocks.isNotEmpty()) {
            val role = if (userInput) AgentTranscriptRole.USER else AgentTranscriptRole.ASSISTANT
            val entry = AgentTranscriptEntry("voice:$position", role,
                caption.original, old?.timestamp ?: 0L)
            holder.files.addView(artifacts.create(entry, blocks), LinearLayout.LayoutParams(-1, -2))
        }
        task?.files?.forEach { block ->
            holder.files.addView(artifacts.artifactBlock(block), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = host.dp(6)
            })
        }
        val recent = old == null && position == itemCount - 1
        holder.itemView.background = if (!recent) null else GradientDrawable().apply {
            setColor((accent and 0xffffff) or 0x19000000)
            cornerRadius = host.dp(8).toFloat()
        }
        holder.bar.setBackgroundColor(if (recent) accent else (muted and 0xffffff) or 0x40000000)
        holder.time.setTextColor(if (recent) accent else muted)
        val speaker = caption.speaker
        val reply = speaker == host.getString(R.string.app_name)
        if (holder.avatar.tag != speaker) {
            holder.avatar.tag = speaker
            holder.avatar.visibility = if (speaker.isEmpty()) View.GONE else View.VISIBLE
            when {
                speaker.isEmpty() -> holder.avatar.setImageDrawable(null)
                speaker == "Codex" -> holder.avatar.setImageResource(R.drawable.ic_avatar_codex)
                reply -> holder.avatar.setImageResource(R.drawable.galaxyssi_mark)
                else -> holder.avatar.setImageDrawable(GalaxySSIIdenticonDrawable(localIdentity))
            }
        }
        holder.time.text = when {
            speaker.isNotEmpty() -> SpannableString(caption.heading +
                (task?.status?.takeIf { it != 0 }?.let { " · " + host.getString(it) } ?: "")).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, speaker.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(if (reply) accent else ink), 0, speaker.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            recent -> caption.time + " · " + host.getString(R.string.meeting_recent)
            else -> caption.time
        }
        holder.sub.textSize = maxOf(11f, size * 0.8f)
        holder.main.textSize = size.toFloat()
        holder.main.setTypeface(Typeface.DEFAULT, if (recent && !caption.written) Typeface.BOLD else Typeface.NORMAL)
        holder.main.setTextIsSelectable(caption.written)
        holder.main.setLineSpacing(if (caption.written) host.dp(4).toFloat() else 0f, 1.1f)
        if (blocks.isEmpty() || userInput) bindText(holder, caption, recent)
        else {
            holder.sub.visibility = View.GONE
            holder.main.visibility = View.GONE
            holder.sub.text = ""
            holder.main.text = ""
        }
    }

    private fun bindText(holder: Row, caption: MeetingTranscript.Line, recent: Boolean) {
        val language = if (mode == 0 || caption.written) null else MeetingTranscript.chineseSource(caption.original)
        val bilingual = mode == 1 && language != null
        val translated = if (bilingual || mode == 2 && language == false) caption.displayTranslation else null
        // Keep the source in its own slot from the first fragment, reserving one line for the translation.
        holder.sub.visibility = if (bilingual) View.VISIBLE else View.GONE
        if (bilingual && holder.sub.text.toString() != caption.original) holder.sub.text = caption.original
        val main = translated ?: if (bilingual) "" else caption.original
        holder.main.visibility = when {
            main.isNotBlank() -> View.VISIBLE
            bilingual && recent && caption.translation == null -> View.INVISIBLE
            else -> View.GONE
        }
        if (holder.main.text.toString() != main) holder.main.text = main
    }
}

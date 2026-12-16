package com.galaxyssi.chat

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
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
              val main: TextView, val files: LinearLayout) :
        RecyclerView.ViewHolder(root)

    // Tasks already have Agent entries. Keep them out of the journal, translation and export inputs.
    private data class Task(val token: String, val line: MeetingTranscript.Line,
                            val files: List<AgentRichBlock>, val open: () -> Unit)
    private val tasks = sortedMapOf<Int, Task>()
    private val artifacts by lazy {
        AgentRichContentView(host, {}, { action ->
            when (action.verb) {
                "preview_runtime_artifact" -> host.previewRuntimeArtifact(action.value)
                "save_runtime_artifact" -> host.saveRuntimeArtifact(action.value)
            }
        }, { _, _ -> })
    }

    override fun getItemCount() = transcript.lines.size + tasks.size

    fun captionPosition(index: Int) = tasks.keys.fold(index) { position, task ->
        if (task <= position) position + 1 else position
    }

    fun task(token: String, heading: String, text: String, files: List<AgentRichBlock>, open: () -> Unit): Int {
        val position = tasks.entries.firstOrNull { it.value.token == token }?.key ?: itemCount
        val line = MeetingTranscript.Line(heading, text, 0L, host.getString(R.string.app_name), written = true)
        val previous = tasks.put(position, Task(token, line, files, open))
        if (previous == null) {
            transcript.boundary()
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
        body.addView(LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(avatar, LinearLayout.LayoutParams(host.dp(22), host.dp(22)).apply { marginEnd = host.dp(7) })
            addView(time)
        }, -1, -2)
        fun line() = TextView(host).also { body.addView(it, -1, -2) }
        val sub = line().apply { setTextColor(muted) }
        val main = line().apply { setTextColor(ink); setLineSpacing(0f, 1.1f) }
        val files = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        body.addView(files, -1, -2)
        return Row(root, bar, avatar, time, sub, main, files)
    }

    override fun onBindViewHolder(holder: Row, position: Int) {
        val task = tasks[position]
        val caption = task?.line ?: transcript.lines[position - tasks.headMap(position).size]
        val header = holder.time.parent as View
        header.setOnClickListener(task?.let { row -> View.OnClickListener { row.open() } })
        header.isClickable = task != null
        header.minimumHeight = if (task != null) host.dp(44) else 0
        holder.files.removeAllViews()
        task?.files?.forEach { block ->
            holder.files.addView(artifacts.artifactBlock(block), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = host.dp(6)
            })
        }
        holder.main.visibility = if (caption.original.isBlank()) View.GONE else View.VISIBLE
        val recent = position == itemCount - 1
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
                reply -> holder.avatar.setImageResource(R.drawable.galaxyssi_mark)
                else -> holder.avatar.setImageDrawable(GalaxySSIIdenticonDrawable(localIdentity))
            }
        }
        holder.time.text = when {
            speaker.isNotEmpty() -> SpannableString(caption.heading).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, speaker.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(if (reply) accent else ink), 0, speaker.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            recent -> caption.time + " · " + host.getString(R.string.meeting_recent)
            else -> caption.time
        }
        val translated = caption.translation?.takeIf { mode != 0 && it.isNotBlank() && it != caption.original }
        holder.sub.visibility = if (mode == 1 && translated != null) View.VISIBLE else View.GONE
        holder.sub.textSize = maxOf(11f, size * 0.8f)
        holder.sub.text = caption.original
        holder.main.textSize = size.toFloat()
        holder.main.setTypeface(Typeface.DEFAULT, if (recent && !caption.written) Typeface.BOLD else Typeface.NORMAL)
        holder.main.setTextIsSelectable(caption.written)
        holder.main.setLineSpacing(if (caption.written) host.dp(4).toFloat() else 0f, 1.1f)
        holder.main.text = translated ?: caption.original
    }
}

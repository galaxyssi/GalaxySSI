package com.galaxyssi.chat

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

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

    class Row(root: LinearLayout, val bar: View, val time: TextView, val sub: TextView, val main: TextView) :
        RecyclerView.ViewHolder(root)

    override fun getItemCount() = transcript.lines.size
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
        fun line() = TextView(host).also { body.addView(it, -1, -2) }
        return Row(root, bar, line().apply { textSize = 12f }, line().apply { setTextColor(muted) },
            line().apply { setTextColor(ink); setLineSpacing(0f, 1.1f) })
    }

    override fun onBindViewHolder(holder: Row, position: Int) {
        val caption = transcript.lines[position]
        val recent = position == itemCount - 1
        holder.itemView.background = if (!recent) null else GradientDrawable().apply {
            setColor((accent and 0xffffff) or 0x19000000)
            cornerRadius = host.dp(8).toFloat()
        }
        holder.bar.setBackgroundColor(if (recent) accent else (muted and 0xffffff) or 0x40000000)
        holder.time.setTextColor(if (recent) accent else muted)
        holder.time.text = caption.time + if (recent) " · " + host.getString(R.string.meeting_recent) else ""
        val translated = caption.translation?.takeIf { mode != 0 && it.isNotBlank() && it != caption.original }
        holder.sub.visibility = if (mode == 1 && translated != null) View.VISIBLE else View.GONE
        holder.sub.textSize = maxOf(11f, size * 0.8f)
        holder.sub.text = caption.original
        holder.main.textSize = size.toFloat()
        holder.main.setTypeface(Typeface.DEFAULT, if (recent) Typeface.BOLD else Typeface.NORMAL)
        holder.main.text = translated ?: caption.original
    }
}

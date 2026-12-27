package com.galaxyssi.chat

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal class RemoteCodexViews(val context: Context) : BaseAdapter() {
    private var rows = listOf<() -> View>()

    fun replace(content: List<() -> View>) {
        rows = content
        notifyDataSetChanged()
    }

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getView(position: Int, convertView: View?, parent: ViewGroup) = rows[position]()

    fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    fun box(fill: Int, radius: Int, border: Boolean = false) = GradientDrawable().apply {
        setColor(context.getColor(fill))
        cornerRadius = dp(radius).toFloat()
        if (border) setStroke(dp(1), context.getColor(R.color.separator))
    }

    fun row(vertical: Boolean = false) = LinearLayout(context).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }

    fun text(value: CharSequence, size: Int = 15, muted: Boolean = false, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(context.getColor(if (muted) R.color.agent_session_title else R.color.text_primary))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun icon(resource: Int, size: Int, color: Int = R.color.text_primary) = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        setImageResource(resource)
        if (resource != R.drawable.logo_codex_product) setColorFilter(context.getColor(color))
    }

    fun action(resource: Int, description: Int, click: () -> Unit) = icon(resource, 48).apply {
        setPadding(dp(13), dp(13), dp(13), dp(13))
        contentDescription = context.getString(description)
        tooltipText = contentDescription
        setOnClickListener { click() }
        isFocusable = true
    }

    fun computer(label: String, current: Boolean, click: () -> Unit): View = row().apply {
        setPadding(dp(20), 0, dp(20), 0)
        isSelected = current
        isFocusable = true
        addView(text(label, 14, bold = current).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (current) addView(icon(R.drawable.ic_attention_check, 20, R.color.composer_send_icon))
        setOnClickListener { click() }
    }

    fun section(label: Int, expanded: Boolean, click: () -> Unit): View = row().apply {
        setPadding(dp(20), dp(6), dp(20), 0)
        minimumHeight = dp(42)
        addView(text(context.getString(label), 13, muted = true, bold = true))
        addView(icon(R.drawable.ic_chevron_down, 15, R.color.agent_session_title).apply {
            translationX = dp(6).toFloat()
            if (!expanded) rotation = -90f
        })
        setOnClickListener { click() }
    }

    fun navigation(name: String, image: Int, badge: Int? = null, expanded: Boolean? = null,
                   click: () -> Unit): View = row().apply {
        setPadding(dp(20), 0, dp(20), 0)
        minimumHeight = dp(44)
        if (image != 0) addView(icon(image, 19))
        else addView(View(context).apply {
            background = box(R.color.text_primary, 6)
        }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginStart = dp(4); marginEnd = dp(3) })
        addView(text(name, 15).apply {
            setPadding(dp(12), 0, dp(6), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (badge != null && badge > 0) addView(text(badge.toString(), 12, bold = true).apply {
            contentDescription = context.getString(R.string.remote_codex_dot_unread, badge)
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setPadding(dp(6), 0, dp(6), 0)
            minWidth = dp(21)
            minHeight = dp(21)
            background = box(R.color.galaxyssi_blue, 11)
        })
        if (expanded != null) addView(icon(R.drawable.ic_chevron_down, 16, R.color.agent_session_title).apply {
            if (!expanded) rotation = -90f
        })
        setOnClickListener { click() }
    }

    private fun spinner() = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(context.getColor(R.color.agent_session_title))
        contentDescription = context.getString(R.string.remote_codex_running)
        tooltipText = contentDescription
    }

    fun indicator(value: String): View? = when (value) {
        "running" -> spinner()
        "input", "approval" -> row().apply {
            addView(icon(if (value == "input") R.drawable.ic_tab_chat else R.drawable.ic_security_shield,
                16, R.color.composer_action_camera))
            addView(text(context.getString(state(value)), 12, bold = true).apply {
                setPadding(dp(4), 0, 0, 0)
                maxWidth = dp(110)
            })
        }
        else -> null
    }

    fun chat(title: String, time: String, activity: String, selected: Boolean, unread: Boolean,
             nested: Boolean, click: () -> Unit) =
        row().apply {
            setPadding(dp(12), 0, dp(12), 0)
            addView(row().apply {
                if (selected) background = box(R.color.page_bg, 8)
                minimumHeight = dp(43)
                setPadding(dp(if (nested) 39 else 8), dp(7), dp(8), dp(7))
                addView(text(title, 14, bold = unread).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (unread) addView(View(context).apply {
                    background = box(R.color.galaxyssi_blue, 4)
                }, dp(7), dp(7))
                val trailing = indicator(activity) ?: text(
                    state(activity).takeIf { it != 0 }?.let { context.getString(it) } ?: time,
                    12, muted = true
                ).apply { maxWidth = dp(110) }
                addView(trailing, LinearLayout.LayoutParams(trailing.layoutParams ?:
                    LinearLayout.LayoutParams(-2, -2)).apply { marginStart = dp(9) })
                setOnClickListener { click() }
            }, -1, -2)
        }

    fun state(value: String): Int = when (value) {
        "sent" -> R.string.remote_codex_sent
        "queued" -> R.string.remote_codex_queued
        "approval" -> R.string.remote_codex_approval
        "input" -> R.string.remote_codex_wait_input
        "failed" -> R.string.remote_codex_failed_tool
        "interrupted" -> R.string.remote_codex_stopped
        "unknown" -> R.string.remote_codex_unknown
        else -> 0
    }

    private fun work(body: String): String {
        val counts = JSONObject(body)
        val parts = mutableListOf<String>()
        fun add(key: String, label: Int) {
            val count = counts.optInt(key)
            if (count > 0) parts.add(context.getString(label, count))
        }
        add("files", R.string.remote_codex_edited)
        add("commands", R.string.remote_codex_ran)
        add("searches", R.string.remote_codex_searched)
        add("tools", R.string.remote_codex_tools)
        add("running", R.string.remote_codex_executing)
        add("failed", R.string.remote_codex_failures)
        add("declined", R.string.remote_codex_declined)
        return parts.joinToString(" · ")
    }

    fun dotTable(body: String): View {
        val data = runCatching { JSONArray(body) }.getOrNull() ?: return text(body)
        val table = TableLayout(context)
        table.background = box(R.color.surface_bg, 6, true)
        for (i in 0 until data.length()) {
            val cells = data.optJSONArray(i) ?: continue
            val line = TableRow(context)
            if (i == 0) line.setBackgroundColor(context.getColor(R.color.page_bg))
            for (j in 0 until cells.length()) {
                val content = AgentRichInlineMarkdownRenderer.render(cells.optString(j))
                line.addView(text(content, 14, bold = i == 0).apply {
                    maxWidth = dp(236)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    setTextIsSelectable(true)
                })
            }
            table.addView(line)
        }
        return HorizontalScrollView(context).apply {
            setPadding(dp(18), dp(4), dp(18), dp(4))
            addView(table)
        }
    }

    fun entry(role: String, body: String, activity: String = ""): View = row(true).apply {
        setPadding(dp(18), dp(8), dp(18), dp(10))
        when (role) {
            "user" -> addView(text(body).apply {
                background = box(R.color.page_bg, 16)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END; marginStart = dp(36) })
            "assistant" -> {
                if (activity.isNotBlank()) addView(text(activity, 13, muted = true))
                if (body.isNotBlank()) {
                    body.split("```").forEachIndexed { index, block ->
                        if (block.isBlank()) return@forEachIndexed
                        val code = index % 2 != 0
                        val value = if (code) block.trimEnd() else AgentRichInlineMarkdownRenderer.render(block.trim())
                        addView(text(value, if (code) 14 else 15).apply {
                            setTextIsSelectable(true)
                            if (code) {
                                typeface = Typeface.MONOSPACE
                                background = box(R.color.page_bg, 8, true)
                                setPadding(dp(12), dp(9), dp(12), dp(9))
                            }
                        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
                    }
                }
            }
            "work" -> {
                setPadding(dp(18), dp(5), dp(18), dp(5))
                addView(text(work(body), 13, muted = true))
            }
            else -> {
                if (body == "inProgress") {
                    addView(spinner())
                    return@apply
                }
                val state = context.getString(when (body) {
                    "completed", "success" -> R.string.remote_codex_completed
                    "failed" -> R.string.remote_codex_failed_tool
                    "declined", "interrupted" -> R.string.remote_codex_stopped
                    else -> R.string.remote_codex_unknown
                })
                val type = if (role == "commandExecution") R.string.remote_codex_command else R.string.remote_codex_file
                addView(text(context.getString(type, state), 13, muted = true).apply {
                    background = box(R.color.page_bg, 8, true)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }, -1, -2)
            }
        }
    }
}

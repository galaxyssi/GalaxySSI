package com.galaxyssi.chat

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView

internal class CollaborationGoalSheet(
    private val host: MainActivity,
    draft: String,
    initialMode: CollaborationInputMode,
    existingTeam: Boolean
) : Dialog(host) {
    private val accent = host.getColor(R.color.composer_send_icon)
    private val ink = host.getColor(R.color.text_primary)
    private val muted = host.getColor(R.color.agent_model_picker_muted)
    private val surface = host.getColor(R.color.surface_bg)
    private var mode = initialMode
    val objective = field(R.string.collaboration_goal_objective, maxOf(4000, draft.length)).apply { setText(draft) }
    private val result = field(R.string.collaboration_goal_result, 360).apply { setTag(R.id.skydiveRole, "draft") }
    private val limits = field(R.string.collaboration_goal_limits, 360).apply { setTag(R.id.skydiveRole, "draft") }
    private val headcount = if (existingTeam) null else field(R.string.collaboration_size_auto, 12).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setSingleLine(true)
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        contentDescription = host.getString(R.string.collaboration_size)
    }
    val submit = Button(context).apply {
        setText(if (existingTeam) R.string.common_send else R.string.collaboration_goal_next)
        isAllCaps = false
        textSize = 16f
        setTextColor(surface)
        background = RippleDrawable(ColorStateList.valueOf(0x26000000), shape(accent, 25), null)
        stateListAnimator = null
        minHeight = dp(48)
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(16))
            isFocusableInTouchMode = true
            background = shape(surface, 0).apply {
                val r = dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        body.addView(View(context).apply { background = shape(host.getColor(R.color.input_stroke), 2) },
            LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        body.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_atlas_network)
                setColorFilter(accent)
            }, dp(22), dp(22))
            addView(TextView(context).apply {
                setText(R.string.collaboration_goal_input)
                setTextColor(ink)
                setTypeface(typeface, Typeface.BOLD)
                textSize = 18f
                setPaddingRelative(dp(10), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ImageButton(context).apply {
                setImageResource(R.drawable.ic_agent_progress_close)
                setColorFilter(muted)
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription = host.getString(R.string.common_close)
                setOnClickListener { cancel() }
            }, dp(48), dp(48))
        }, MATCH_PARENT, WRAP_CONTENT)
        body.addView(objective, fieldLayout())
        headcount?.let { count ->
            body.addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    setText(R.string.collaboration_size)
                    setTextColor(ink)
                    textSize = 15f
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(count, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.2f))
            }, fieldLayout())
        }
        val choices = RadioGroup(context)
        val options = listOf(
            option(CollaborationInputMode.GUIDED, R.drawable.ic_tab_chat,
                R.string.collaboration_goal_guided, R.string.collaboration_goal_guided_hint),
            option(CollaborationInputMode.AUTO, R.drawable.ic_agent_skill,
                R.string.collaboration_goal_auto, R.string.collaboration_goal_auto_hint),
            option(CollaborationInputMode.DELEGATED, R.drawable.ic_conversation_complete,
                R.string.collaboration_goal_delegate, R.string.collaboration_goal_delegate_hint)
        )
        options.forEach { choices.addView(it, MATCH_PARENT, WRAP_CONTENT) }
        body.addView(choices, MATCH_PARENT, WRAP_CONTENT)
        body.addView(result, fieldLayout())
        body.addView(limits, fieldLayout())
        choices.setOnCheckedChangeListener { _, id ->
            mode = options.firstOrNull { it.id == id }?.tag as? CollaborationInputMode
                ?: return@setOnCheckedChangeListener
            result.visibility = if (mode == CollaborationInputMode.GUIDED) View.VISIBLE else View.GONE
            limits.visibility = result.visibility
        }
        choices.check(options.first { it.tag == initialMode }.id)
        body.addView(submit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        setContentView(ScrollView(context).apply { addView(body, MATCH_PARENT, WRAP_CONTENT) })
        body.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(MATCH_PARENT, WRAP_CONTENT)
    }

    fun input(): CollaborationGoalInput? {
        val raw = headcount?.text?.toString().orEmpty()
        val count = CollaborationGoalInput.parseSize(raw)
        if (raw.isNotBlank() && count == null) {
            headcount?.requestFocus()
            headcount?.error = host.getString(R.string.collaboration_size_error, CollaborationGroup.MAX_MEMBERS)
            return null
        }
        val decisions = if (mode != CollaborationInputMode.GUIDED) "" else listOf(result, limits)
            .filter { it.text.isNotBlank() }.joinToString("\n") { "${it.hint} ${it.text.toString().trim()}" }
        return CollaborationGoalInput(mode, decisions, count)
    }

    private fun dp(value: Int) = host.dp(value)

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun fieldLayout() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(5)
        bottomMargin = dp(6)
    }

    private fun field(label: Int, limit: Int) = EditText(context).apply {
        setHint(label)
        setHintTextColor(muted)
        setTextColor(ink)
        textSize = 15f
        minLines = 1
        maxLines = 5
        minHeight = dp(48)
        filters = arrayOf(InputFilter.LengthFilter(limit))
        background = shape(host.getColor(R.color.page_bg), 8)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun option(value: CollaborationInputMode, icon: Int, label: Int, hint: Int) =
        RadioButton(context).apply {
            id = View.generateViewId()
            tag = value
            minHeight = dp(64)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setSingleLine(false)
            textSize = 15f
            setPadding(dp(2), dp(9), dp(2), dp(9))
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            val tint = ColorStateList(states, intArrayOf(accent, muted))
            setTextColor(ColorStateList(states, intArrayOf(accent, ink)))
            // Keep native RadioGroup semantics with the selection indicator on the trailing edge.
            val indicator = buttonDrawable?.mutate()
            buttonDrawable = null
            indicator?.setTintList(tint)
            val symbol = context.getDrawable(icon)!!.mutate().apply {
                setBounds(0, 0, dp(22), dp(22))
                setTintList(tint)
            }
            indicator?.setBounds(0, 0, dp(22), dp(22))
            setCompoundDrawablesRelative(symbol, null, indicator, null)
            compoundDrawablePadding = dp(11)
            text = SpannableStringBuilder(host.getString(label)).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append('\n')
                val start = length
                append(host.getString(hint))
                setSpan(RelativeSizeSpan(0.85f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(muted), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
}

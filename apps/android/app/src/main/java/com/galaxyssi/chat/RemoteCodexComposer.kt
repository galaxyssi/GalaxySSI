package com.galaxyssi.chat

import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import com.galaxyssi.chat.ui.ParagraphSelectingEditText

/** Retain the Agent editor, but Codex has just one action: start voice or send text. */
internal class RemoteCodexComposer(
    host: Activity,
    ui: RemoteCodexViews,
    private val voice: RemoteCodexVoice,
    acceptHint: View
) : LinearLayout(host) {
    val editor: ParagraphSelectingEditText
    val send: ImageButton

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.agent_input_shell_background)
        setPadding(ui.dp(12), 0, ui.dp(12), 0)
        isFocusableInTouchMode = true
        host.layoutInflater.inflate(R.layout.agent_message_input, this, true)
        editor = findViewById(R.id.agentGoalInput)
        editor.isSaveEnabled = false
        editor.setHint(R.string.remote_codex_hint)
        send = findViewById(R.id.agentSubmitButton)
        send.imageTintList = ColorStateList.valueOf(host.getColor(R.color.composer_send_icon))
        findViewById<View>(R.id.agentAttachButton).visibility = GONE
        findViewById<LinearLayout>(R.id.agentComposerRow).addView(acceptHint, 1, LayoutParams(-2, ui.dp(54)))
        findViewById<FrameLayout>(R.id.agentPrimaryActionSlot).addView(voice.button,
            FrameLayout.LayoutParams(ui.dp(52), ui.dp(54), Gravity.CENTER))
        render(canSend = false)
    }

    fun render(canSend: Boolean) {
        val hasText = editor.text.isNotBlank()
        voice.button.visibility = if (!hasText && !voice.inCall) VISIBLE else GONE
        send.visibility = if (hasText) VISIBLE else GONE
        send.isEnabled = hasText && canSend
        send.alpha = if (send.isEnabled) 1f else .42f
    }
}

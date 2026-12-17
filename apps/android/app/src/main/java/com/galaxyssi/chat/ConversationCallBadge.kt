package com.galaxyssi.chat

import android.graphics.Typeface
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Observe only attached rows; the selected conversation is not necessarily the call owner. */
internal class ConversationCallBadge(
    private val host: MainActivity,
    private val chatId: String,
    private val connected: StateFlow<String?> = RealtimeVoiceService.conversation
) : TextView(host) {
    private var observer: Job? = null

    init {
        visibility = GONE
        setText(R.string.voice_chat_in_progress)
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setSingleLine()
        val green = host.getColor(R.color.galaxyssi_green)
        setTextColor(green)
        setPaddingRelative(host.dp(6), 0, 0, 0)
        compoundDrawablePadding = host.dp(3)
        val icon = host.getDrawable(android.R.drawable.stat_sys_phone_call)?.mutate()?.apply {
            setBounds(0, 0, host.dp(16), host.dp(16))
            setTint(green)
        }
        setCompoundDrawablesRelative(icon, null, null, null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        observer = host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
            connected.collect { owner -> visibility = if (chatId == owner) VISIBLE else GONE }
        }
    }

    override fun onDetachedFromWindow() {
        observer?.cancel()
        observer = null
        super.onDetachedFromWindow()
    }
}

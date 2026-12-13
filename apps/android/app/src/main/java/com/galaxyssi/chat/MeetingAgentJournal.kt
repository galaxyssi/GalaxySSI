package com.galaxyssi.chat

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bound once to the conversation that opened the microphone. Only dirty blocks are rewritten. */
internal class MeetingAgentJournal(
    private val store: AgentTranscriptStore,
    val conversationId: String,
    private val title: String,
    private val onSaved: () -> Unit
) {
    val transcript = MeetingTranscript()
    private val key by lazy {
        val kind = if (transcript.lines.firstOrNull()?.speaker.isNullOrBlank()) "" else "chat:"
        "meeting-caption:" + kind + UUID.randomUUID()
    }
    private val dirty = linkedSetOf<Int>()
    private val timestamps = mutableMapOf<Int, Long>()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var writer: Job? = null
    private var timer: Job? = null
    private val blockSize = 5

    fun changed(index: Int) {
        val block = index / blockSize
        timestamps.getOrPut(block) { System.currentTimeMillis() }
        dirty.add(block)
        if (timer?.isActive != true && writer?.isActive != true) {
            timer = scope.launch {
                delay(650)
                write()
            }
        }
    }

    private fun snapshot(block: Int): String {
        val first = block * blockSize
        return transcript.lines.subList(first, minOf(first + blockSize, transcript.lines.size))
            .joinToString("\n\n") { line ->
                val original = line.original.trim()
                val translated = line.translation?.trim()?.takeIf { it.isNotEmpty() && it != original }
                line.heading + "  " + original + (translated?.let { "\n$it" } ?: "")
            }
    }

    private fun write() {
        if (writer?.isActive == true || dirty.isEmpty()) return
        val sessionKey = key
        writer = scope.launch {
            while (dirty.isNotEmpty()) {
                val batch = dirty.sorted().map { Triple(it, timestamps.getValue(it), snapshot(it)) }
                dirty.clear()
                try {
                    withContext(Dispatchers.IO) {
                        val conversation = checkNotNull(store.conversation(conversationId))
                        for ((block, time, text) in batch) {
                            store.upsert(AgentTranscriptRole.PROCESS, text, "$sessionKey:$block", time, conversationId)
                        }
                        if (conversation.title == "New session") store.renameConversation(conversationId, title)
                    }
                } catch (_: Exception) {
                    dirty.addAll(batch.map { it.first })
                    return@launch
                }
                onSaved()
                if (dirty.isNotEmpty() && !flushing) delay(650)
            }
        }
    }

    private var flushing = false
    suspend fun flush(): Boolean {
        flushing = true
        timer?.cancel()
        try {
            write()
            writer?.join()
            return dirty.isEmpty()
        } finally {
            flushing = false
        }
    }
}

internal fun MainActivity.meetingCaptionRow(entry: AgentTranscriptEntry): View =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, dp(8))
        if (entry.dedupeKey.endsWith(":0")) {
            addView(TextView(context).apply {
                setText(if (entry.dedupeKey.startsWith("meeting-caption:chat:")) R.string.meeting_chat
                    else R.string.meeting_title)
                textSize = 13f
                setTextColor(context.getColor(R.color.agent_model_picker_accent))
                setPadding(0, 0, 0, dp(6))
            })
        }
        addView(TextView(context).apply {
            text = entry.text
            textSize = 16f
            setTextColor(context.getColor(R.color.text_primary))
            setLineSpacing(0f, 1.12f)
            setTextIsSelectable(true)
        }, -1, -2)
    }

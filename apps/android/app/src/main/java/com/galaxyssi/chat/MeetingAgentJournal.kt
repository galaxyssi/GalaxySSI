package com.galaxyssi.chat

import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val openedAt = System.currentTimeMillis()
    private val key = UUID.randomUUID()
    private class Block(val first: Int, val dedupeKey: String, val time: Long = System.currentTimeMillis())
    private val blocks = mutableListOf<Block>()
    private var indexed = 0
    private val dirty = linkedSetOf<Int>()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var writer: Job? = null
    private var timer: Job? = null
    private val blockSize = 5

    suspend fun history(before: Long?, context: Context): VoiceDisplayHistory.Page = withContext(Dispatchers.IO) {
        fun allowed() = VoiceDisplayHistory.allowed(store.conversation(conversationId), conversationId)
        val empty = VoiceDisplayHistory.Page(emptyList(), null)
        if (!allowed()) return@withContext empty
        var cursor = before
        val results = mutableListOf<VoiceDisplayHistory.Row>()
        do {
            currentCoroutineContext().ensureActive()
            val page = store.page(conversationId, beforeSequenceExclusive = cursor, pageSize = 24)
            for (preview in page.entries) {
                if (!VoiceDisplayHistory.eligible(preview, conversationId, openedAt)) continue
                val entry = if (preview.textChunkCount > 0 || preview.richOutputChunkCount > 0)
                    store.fullEntry(preview.id) ?: continue else preview
                results += VoiceDisplayHistory.rows(entry, conversationId, openedAt) { block ->
                    runCatching {
                        val uri = Uri.parse(block.uri)
                        if (uri.scheme == "content" && LocalAttachmentUris.resolve(context, uri) != null) block.uri
                        else AgentAttachmentWorkspaceStager.restore(context, conversationId, entry.turnId,
                            listOf(block), requireExactId = true).singleOrNull()?.uri?.toString()
                    }.getOrNull()
                }
            }
            cursor = page.nextBeforeSequence
        } while (results.isEmpty() && cursor != null)
        if (allowed()) VoiceDisplayHistory.Page(results, cursor) else empty
    }

    fun changed(index: Int) {
        // A scene switch must not put meeting captions in a resumable chat block.
        while (indexed < transcript.lines.size) {
            val first = blocks.lastOrNull()?.first
            if (first == null || indexed - first >= blockSize || isChat(indexed) != isChat(first)) {
                val prefix = if (isChat(indexed)) "meeting-caption:chat:" else "meeting-caption:"
                blocks.add(Block(indexed, "$prefix$key:${blocks.size}"))
            }
            indexed++
        }
        val block = blocks.binarySearchBy(index) { it.first }.let { if (it >= 0) it else -it - 2 }
        dirty.add(block)
        if (timer?.isActive != true && writer?.isActive != true) {
            timer = scope.launch {
                delay(650)
                write()
            }
        }
    }

    private fun isChat(index: Int) = transcript.lines[index].speaker.isNotBlank()

    private fun snapshot(block: Int): String {
        val first = blocks[block].first
        return transcript.lines.subList(first, blocks.getOrNull(block + 1)?.first ?: transcript.lines.size)
            .joinToString("\n\n") { line ->
                val original = line.original.trim()
                val translated = line.translation?.trim()?.takeIf { it.isNotEmpty() && it != original }
                line.heading + "  " + original + (translated?.let { "\n$it" } ?: "")
            }
    }

    private fun write() {
        if (writer?.isActive == true || dirty.isEmpty()) return
        writer = scope.launch {
            while (dirty.isNotEmpty()) {
                val batch = dirty.sorted().map { Triple(it, blocks[it], snapshot(it)) }
                dirty.clear()
                try {
                    withContext(Dispatchers.IO) {
                        val conversation = checkNotNull(store.conversation(conversationId))
                        for ((_, block, text) in batch) {
                            store.upsert(AgentTranscriptRole.PROCESS, text, block.dedupeKey, block.time, conversationId)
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

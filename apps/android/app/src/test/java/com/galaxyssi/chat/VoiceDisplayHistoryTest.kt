package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceDisplayHistoryTest {
    private val chat = AgentConversation("chat", "Voice", 1, 2)
    private val answer = AgentTranscriptEntry("id", AgentTranscriptRole.ASSISTANT, "Hello", 3,
        conversationId = chat.id)
    private val table = "| Day | Count |\n| --- | --- |\n| Mon | 15 |"
    private fun rows(entry: AgentTranscriptEntry) = VoiceDisplayHistory.rows(entry, chat.id, 10)

    private val photo = AgentRichBlock("photo", AgentRichBlockType.IMAGE, title = "camera.jpg",
        uri = "content://local/picture", mimeType = "image/jpeg",
        metadata = mapOf("source" to "user_attachment"),
        actions = listOf(AgentRichAction("action", "Send", "send")))

    private fun uploaded(text: String, vararg inputs: AgentRichBlock) = answer.copy(role = AgentTranscriptRole.USER,
        turnId = "turn", text = text, richOutputJson = AgentRichContentCodec.encode(inputs.toList()))

    @Test fun oldImagePlaceholderIsHiddenAndLocalImageIsRestoredAsReadOnly() {
        for (text in listOf("[camera.jpg]", "请结合当前对话，分析我选择的附件。",
                "Analyze the selected attachments in the context of our conversation.", "")) {
            val row = VoiceDisplayHistory.rows(uploaded(text, photo), chat.id, 10) { it.uri }.single()
            assertEquals(VoiceDisplayHistory.Speaker.USER, row.speaker)
            assertEquals("", row.text)
            val block = row.blocks.single()
            assertEquals(photo.uri, block.uri)
            assertEquals(AgentRichBlockType.IMAGE, block.type)
            assertTrue(block.actions.isEmpty() && block.dataB64.isEmpty())
        }
    }

    @Test fun preservesRealCaptionsAndOrderEvenWhenCaptionMatchesTheOldPlaceholder() {
        val first = photo.copy(metadata = photo.metadata + ("input_caption" to "true"))
        val second = first.copy(id = "second", uri = "content://local/two", title = "two.jpg")
        for (text in listOf("Compare these", "请结合当前对话，分析我选择的附件。", "[camera.jpg]")) {
            val row = VoiceDisplayHistory.rows(uploaded(text, first, second), chat.id, 10) { it.uri }.single()
            assertEquals(text, row.text)
            assertEquals(listOf("photo", "second"), row.blocks.map { it.id })
        }
        val silent = first.copy(metadata = photo.metadata + ("input_caption" to "false"))
        assertEquals("", rows(uploaded("local storage label", silent)).single().text)
    }

    @Test fun cannotOpenUnverifiedUrlsOrRestoreAnotherChatsMedia() {
        val remote = photo.copy(uri = "https://invalid.example/image")
        val entry = uploaded("Caption", remote)
        val row = rows(entry).single()
        assertEquals("Caption", row.text)
        assertTrue(row.blocks.all { it.uri.isBlank() && it.actions.isEmpty() })
        assertTrue(VoiceDisplayHistory.rows(entry, "another", 10) { error("Not this chat") }.isEmpty())
        val unknown = uploaded("Caption", remote.copy(metadata = emptyMap()))
        assertTrue(VoiceDisplayHistory.rows(unknown, chat.id, 10) { error("Not a user attachment") }.single().blocks.isEmpty())
    }

    @Test fun filtersOtherChatsLiveBlocksAndPendingActions() {
        assertTrue(VoiceDisplayHistory.allowed(chat, chat.id))
        for (other in listOf(chat.copy(id = "other"), chat.copy(privateMode = true),
            chat.copy(trackingPaused = true), chat.copy(status = AgentConversationStatus.ARCHIVED))) {
            assertFalse(VoiceDisplayHistory.allowed(other, chat.id))
        }
        for (other in listOf(answer.copy(conversationId = "other"), answer.copy(sourceConversationId = "elsewhere"),
            answer.copy(timestampMillis = 10), answer.copy(id = "agent-stream-preview-2"),
            answer.copy(dedupeKey = "approval:1"), answer.copy(dedupeKey = "desktop-return:1"),
            answer.copy(role = AgentTranscriptRole.PROCESS, dedupeKey = "meeting-caption:1:0"))) {
            assertTrue(rows(other).isEmpty())
        }
    }

    @Test fun chatBlockPreservesBilingualAndMultilineAnswersWithoutSplittingOnParagraphs() {
        val entry = answer.copy(role = AgentTranscriptRole.PROCESS, dedupeKey = "meeting-caption:chat:1:0",
            text = "你 · 00:03  统计一下\nCount them\n\nGalaxySSI · 00:07  Results\n\n$table\n\nYou · 120:00  Thanks")
        val result = rows(entry)
        assertEquals(listOf("统计一下\nCount them", "Results\n\n$table", "Thanks"), result.map { it.text })
        assertEquals(listOf("00:03", "00:07", "120:00"), result.map { it.offset })
        assertEquals(VoiceDisplayHistory.Speaker.ASSISTANT, result[1].speaker)
        val blocks = result[1].blocks
        assertEquals(listOf("Mon", "15"), blocks.single { it.type == AgentRichBlockType.TABLE }.rows.single())
    }

    @Test fun fullReplyAndChartAreReadOnly() {
        val full = "Long reply ".repeat(4200) + "END"
        val chart = AgentRichBlock("plot", AgentRichBlockType.CHART, columns = listOf("Day", "Count"),
            rows = listOf(listOf("Mon", "15")), actions = listOf(AgentRichAction("a", "Open", "open")),
            metadata = mapOf("artifact_source_uri" to "content://local/old"))
        val rich = AgentRichContentCodec.encode(listOf(chart, AgentRichBlock("f", AgentRichBlockType.FILE, title = "old.pdf")))
        val row = rows(answer.copy(turnId = "rtvoice-direct-old", text = full, richOutputJson = rich)).single()
        assertEquals(VoiceDisplayHistory.Speaker.CODEX, row.speaker)
        assertEquals(full, row.text)
        val result = row.blocks
        assertTrue(result.all { it.actions.isEmpty() && it.metadata.isEmpty() })
        assertEquals(full, result.first().text)
        assertEquals(chart.rows, result.last().rows)
    }

    @Test fun formattedRepliesKeepTheTailBeyondThePreviewAndPromptLimits() {
        val text = "$table\n\n" + "Long reply ".repeat(4200) + "END"
        val formatted = rows(answer.copy(text = text)).single()
        assertEquals(AgentRichBlockType.TABLE, formatted.blocks.first().type)
        assertTrue(formatted.blocks.last().text.endsWith("END"))
        val tooMany = "# Section\n".repeat(110) + "END"
        val plain = rows(answer.copy(text = tooMany)).single()
        assertTrue(plain.blocks.isEmpty())
        assertEquals(tooMany, plain.text)
    }

    @Test fun plainTextRemainsSelectableAndMarkdownInATextBlockUsesNativeTable() {
        assertTrue(VoiceAnswerBlocks.presentation("Hello", emptyList()).isEmpty())
        val text = AgentRichBlock("txt", AgentRichBlockType.TEXT, text = table)
        assertEquals(AgentRichBlockType.TABLE, VoiceAnswerBlocks.presentation(table, listOf(text)).single().type)
    }
}

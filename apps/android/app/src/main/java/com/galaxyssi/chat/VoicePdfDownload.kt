package com.galaxyssi.chat

import android.content.Context
import java.io.File
import java.util.UUID

/** A user-initiated save of reviewed text, not a tool granting the planner public storage access. */
internal data class VoicePdfDownload(val literal: String?) {
    companion object {
        private val save = Regex("下载|保存到|保存至|\\b(download|save to)\\b", RegexOption.IGNORE_CASE)
        private val quoted = Regex("""[“"「]([^”"」\r\n]{1,160})[”"」]""")
        private val literalIntent = Regex("只写|只含|仅写|仅含|内容为|内容是|写着|只包含|仅包含|\\b(only|just|saying|containing)\\b",
            RegexOption.IGNORE_CASE)
        private val other = Regex("不要下载|不下载|无需下载|不保存|翻译|摘要|重写|改写|总结|发送给|发给|邮件|\\b(not|email|summarize|translate|rewrite)\\b",
            RegexOption.IGNORE_CASE)

        fun offer(item: VoiceProposal): VoicePdfDownload? {
            val goal = item.goal
            if (item.target == "desktop" || !goal.contains("pdf", true) ||
                !save.containsMatchIn(goal) || other.containsMatchIn(goal)) return null
            if (item.needsDisplay) return VoicePdfDownload(null)
            if (!literalIntent.containsMatchIn(goal)) return null
            val text = quoted.findAll(goal).singleOrNull()?.groupValues?.get(1)?.trim()
            return text?.takeIf { it.isNotEmpty() }?.let(::VoicePdfDownload)
        }
    }

    data class Result(val message: String, val downloaded: Boolean)

    fun save(context: Context, chat: String, selected: String?, publishCard: (String) -> Boolean): Result {
        val text = requireNotNull(literal ?: selected)
        require(text.isNotBlank() && text.toByteArray().size <= 256 * 1024)
        val name = literal?.takeIf { it.length <= 64 && it.matches(Regex("""[\p{L}\p{N}][\p{L}\p{N} _-]*""")) }
            ?: context.getString(R.string.voice_pdf_name)
        val tools = AgentWorkspaceFileTools(File(context.filesDir, "agent-native-workspaces").toPath())
        val workspace = AgentWorkspaceScope.id(chat)
        val input = "inputs/voice-pdf-" + UUID.randomUUID() + ".txt"
        val output = AgentWorkspaceScope.withLock(workspace) {
            check(tools.createText(workspace, input, text, createParents = true).successful)
            try {
                (tools.exportArtifact(workspace, input, "$name.pdf", plainPdf = literal != null)
                    as AgentWorkspaceFileResult.Success).value
            } finally {
                tools.delete(workspace, input)
            }
        }
        val card = AgentRuntimeArtifactUi.artifactOutput(output, zh = context.resources.configuration.locales[0].language == "zh")
        val action = AgentRichContentCodec.decode(card).single().actions.single { it.verb == "save_runtime_artifact" }
        val payload = requireNotNull(AgentRuntimeArtifactActionPayload.decode(action.value))
        check(publishCard(card))
        // Use exactly the attachment the chat's Save button would use, including integrity checks.
        val source = AgentRuntimeArtifactUi.resolve(context, payload).getOrThrow()
        return AgentRuntimeArtifactExporter(context).saveToDownloads(source, payload).fold(
            { Result(context.getString(R.string.voice_pdf_saved, it), true) },
            { Result(context.getString(R.string.voice_pdf_retry), false) }
        )
    }
}

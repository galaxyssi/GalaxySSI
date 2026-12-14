package com.galaxyssi.chat

import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** File selection is local. The realtime model cannot supply file IDs or paths. */
internal class VoiceTaskFiles(context: Context, message: String, destination: String, draft: List<AgentInputAttachment>) {
    private val choices = draft.map { file ->
        file to CheckBox(context).apply {
            text = listOf(file.displayName, AgentInputAttachment.humanSize(file.sizeBytes))
                .filter(String::isNotBlank).joinToString(" · ")
            isChecked = false
            isSaveEnabled = false
        }
    }

    val view = ScrollView(context).apply {
        val pad = (20 * resources.displayMetrics.density).toInt()
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(TextView(context).apply { text = message; textSize = 16f })
            addView(TextView(context).apply {
                setPadding(0, pad, 0, pad / 2)
                text = context.getString(R.string.voice_task_share, destination)
            })
            choices.forEach { addView(it.second) }
        })
    }

    fun selected(): List<AgentInputAttachment> = choices.filter { it.second.isChecked }.map { it.first }

    companion object {
        fun valid(target: String, selected: List<AgentInputAttachment>, draft: List<AgentInputAttachment>): Boolean {
            if (selected.isEmpty()) return true
            return target in setOf("agent", "desktop") && selected.size <= 10 &&
                selected.distinctBy { it.id }.size == selected.size && selected.all { file ->
                    file.id.isNotBlank() && !file.isHistoricalReference && file.displayName.isNotBlank() &&
                        file.displayName.none { it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' } &&
                        draft.singleOrNull { it.id == file.id } == file
                }
        }

        /** Run on the submission worker. Use the same verified bytes for transport and local tools. */
        fun stage(context: Context, chat: String, turn: String, files: List<AgentInputAttachment>): String {
            check(VoiceTaskRoute.owns(turn) && files.isNotEmpty())
            val staged = AgentAttachmentWorkspaceStager.stage(context, chat, turn, files)
            val snapshots = AgentAttachmentWorkspaceStager.restore(context, chat, turn,
                files.map(AgentInputAttachment::richBlock), requireExactId = true)
            check(snapshots.map { it.id } == files.map { it.id } &&
                snapshots.zip(files).all { (snapshot, file) -> file.sizeBytes < 0 || file.sizeBytes == snapshot.sizeBytes })
            AgentTurnAttachmentRegistry.put(turn, snapshots)
            val manifest = staged.joinToString("\n") {
                "Phone input: ${it.relativePath} | bytes=${it.sizeBytes} | sha256=${it.sha256}"
            }
            return AgentUntrustedEvidenceBoundary.wrapText("attachment_manifest", "$chat/$turn", manifest)
        }
    }
}

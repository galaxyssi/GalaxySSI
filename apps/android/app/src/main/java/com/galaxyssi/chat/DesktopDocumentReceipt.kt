package com.galaxyssi.chat

import android.content.Context

/** Transport acceptance isn't a storage receipt. Only a matching local encrypted file is evidence. */
internal object DesktopDocumentReceipt {
    private val digest = Regex("[0-9a-f]{64}")
    private val selection = Regex("[0-9a-f]{32}")

    // Match artifact_delivery._artifact_uri (RFC 3986), not form decoding where '+' means space.
    private fun segment(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    private fun bytes(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

    fun matches(input: AgentNativeJsonObject, task: String, output: AgentNativeJsonObject): Boolean {
        val name = (input["relative_path"] as? String)?.substringAfterLast('/') ?: return false
        val size = bytes(input["size_bytes"]) ?: return false
        val candidate = input["candidate_id"] as? String ?: return false
        val uri = output["artifact_uri"] as? String ?: return false
        val sha = output["sha256"] as? String ?: return false
        return task.isNotBlank() && task == output["task_id"] && name.isNotBlank() && name == output["name"] &&
            name != "." && name != ".." && name.none { it == '\\' || it.isISOControl() } &&
            size in 1L..16_777_216L && bytes(output["size_bytes"]) == size &&
            selection.matches(candidate) && uri == "galaxyssi-artifact://${segment(task)}/return/$candidate/${segment(name)}" &&
            digest.matches(sha) && output["artifact_id"] ==
                AgentAttachmentTransferProtocol.sha256((uri + "\u0000" + sha).toByteArray())
    }

    fun block(output: AgentNativeJsonObject) = AgentRichBlock(
        id = "desktop-return:" + output.getValue("artifact_id"),
        type = AgentRichBlockType.FILE, title = output.getValue("name").toString(),
        uri = output.getValue("artifact_uri").toString(), mimeType = (output["mime_type"] as? String).orEmpty(),
        metadata = mapOf("blob_task_id" to output.getValue("task_id").toString(),
            "artifact_id" to output.getValue("artifact_id").toString(),
            "size_bytes" to output.getValue("size_bytes").toString(), "sha256" to output.getValue("sha256").toString())
    )

    fun matchesSaved(card: AgentRichBlock, saved: AgentRichBlock): Boolean =
        saved.type == card.type && saved.id == card.id && saved.title == card.title &&
            saved.metadata["artifact_source_uri"] == card.uri && saved.metadata["storage"] == "app_private" &&
            card.metadata.all { (key, value) -> saved.metadata[key] == value }

    fun awaitStorage(context: Context, call: AgentNativeToolInvocation, task: String, desktop: String,
                     output: AgentNativeJsonObject, expectedSha: String? = null): AgentNativeToolExecutionResult {
        if (!matches(call.input, task, output) || (expectedSha != null && expectedSha != output["sha256"]))
            return AgentNativeToolExecutionResult.failure(
                "document_receipt_mismatch", "The receipt does not match the selected file. Do not resend.")
        val card = block(output)
        while (call.remainingTimeMillis > 300) {
            call.checkpoint()
            val file = AgentDesktopArtifactStore.localFile(context, card)
            if (file != null) {
                if (!AgentDesktopArtifactStore.verifyReturn(file, card)) break
                if (VoiceTaskRoute.owns(call.context.turnId) &&
                    !DesktopDocumentInbox.verified(context, call, task, desktop, output)) break
                return AgentNativeToolExecutionResult.success(
                    output + mapOf("desktop_id" to desktop, "phone_stored" to true),
                    "Received and verified in this phone's private storage, not public Downloads.",
                    mapOf("remote_verification_status" to "passed",
                        "remote_verification_evidence" to card.metadata))
            }
            if (output["transfer"] != "queued") break
            Thread.sleep(200)
        }
        return AgentNativeToolExecutionResult.failure("document_storage_unconfirmed",
            "Storage on this phone is not verified. Do not claim delivery or automatically resend.")
    }
}

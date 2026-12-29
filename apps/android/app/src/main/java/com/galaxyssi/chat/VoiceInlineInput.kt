package com.galaxyssi.chat

import android.os.SystemClock
import java.io.DataInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** One small, reviewed snapshot can travel in the encrypted task instead of a separate upload. */
internal object VoiceInlineInput {
    const val FIELD = "voice_input_b64"
    const val MAX_BYTES = 32 * 1024
    private const val NAME = "voice-display.txt"
    private val supportedUntil = ConcurrentHashMap<String, Long>()
    private val questionsUntil = ConcurrentHashMap<String, Long>()
    private val messagesUntil = ConcurrentHashMap<String, Long>()

    // Only authenticated Desktop status may enable this. Do not carry negotiation across process restarts.
    fun connectorStatus(route: String, payload: JSONObject, now: Long = SystemClock.elapsedRealtime()) =
        status(route, payload.opt("voice_inline_v1") == true, now,
            questions = payload.opt("result_questions_v1") == true, messages = payload.opt("private_messages_v1") == true)

    fun status(route: String, enabled: Boolean, now: Long = SystemClock.elapsedRealtime(), questions: Boolean = false,
               messages: Boolean = false) {
        if (enabled && questions && messages) messagesUntil[route] = now + 10 * 60_000L else messagesUntil.remove(route)
        if (enabled) supportedUntil[route] = now + 10 * 60_000L else supportedUntil.remove(route)
        if (enabled && questions) questionsUntil[route] = now + 10 * 60_000L else questionsUntil.remove(route)
    }

    fun supportsQuestions(route: String, now: Long = SystemClock.elapsedRealtime()) =
        now < (questionsUntil[route] ?: 0L)

    fun supportsMessages(route: String, now: Long = SystemClock.elapsedRealtime()) =
        now < (messagesUntil[route] ?: 0L)

    fun supported(route: String, now: Long = SystemClock.elapsedRealtime()) =
        now < (supportedUntil[route] ?: 0L)

    fun attach(payload: JSONObject, scope: AgentAttachmentTransferScope, inputs: List<AgentInputAttachment>,
               mode: String, prompt: String, filesDir: File): Boolean {
        val file = inputs.singleOrNull() ?: return false
        if (mode != PHONE_SUPERVISED_PROJECT_CONNECTOR_MODE || !VoiceTaskRoute.owns(scope.turnId) ||
            !supported(scope.clientRouteId) || file.isHistoricalReference || file.displayName != NAME ||
            file.mimeType != "text/plain" || file.sizeBytes !in 1L..MAX_BYTES.toLong() ||
            !prompt.contains("Read the entire voice-display.txt input") || file.uri.scheme != "file") return false
        val workspace = AgentWorkspaceScope.id(scope.conversationId)
        val path = "inputs/${scope.turnId}/$NAME"
        val source = File(filesDir, "agent-native-workspaces/$workspace/$path")
        require(source.path == file.uri.path && source.canonicalFile == source && source.length() == file.sizeBytes)
        require(scope.turnId.matches(Regex("rtvoice-[A-Za-z0-9_-]+")))
        val bytes = ByteArray(file.sizeBytes.toInt())
        try {
            DataInputStream(source.inputStream()).use {
                it.readFully(bytes)
                require(it.read() == -1)
            }
            val digest = AgentAttachmentTransferProtocol.sha256(bytes)
            require(prompt.contains("Phone input: $path | bytes=${bytes.size} | sha256=$digest"))
            val descriptor = JSONObject().put("id", file.id).put("name", NAME).put("mime_type", file.mimeType)
                .put("size", bytes.size).put("sha256", digest)
                .put("transfer_id", AgentAttachmentTransferProtocol.transferId(scope, file.id, digest))
            payload.put("attachments", JSONArray().put(descriptor))
            payload.put(FIELD, Base64.getEncoder().encodeToString(bytes))
            return true
        } finally {
            bytes.wipeSensitive()
        }
    }
}

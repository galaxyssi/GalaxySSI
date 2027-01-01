package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** Only messages explicitly sent from this dialog are referenceable by its voice peer. */
internal class VoiceMessageContext {
    data class Message(val turn: String, val question: String, val files: List<String>, var reply: String = "") {
        val agentAttachment = files.isNotEmpty() && !VoiceTaskRoute.owns(turn)
        val attachmentOnly get() = agentAttachment && question.isEmpty()
        // This is a reference for the live reader, never the ID of a second execution.
        val reference = if (agentAttachment) VoiceTaskRoute.messageReference(turn) else turn
    }

    data class Submission(val goal: String, val voiceRoute: VoiceTaskRoute?, val snapshot: String?)

    fun submission(route: VoiceTaskRoute, lines: List<MeetingTranscript.Line>, typed: String,
                   hasAttachments: Boolean): Submission? {
        // A captionless upload is intentional. Never invent a question for the live reader.
        if (hasAttachments) return Submission(typed, null, null)
        return Submission(typed, route, snapshot(lines, typed) ?: return null)
    }

    private val messages = mutableListOf<Message>()
    var firstLine = 0
        private set

    fun reset(next: Int) {
        firstLine = next
        messages.clear()
    }

    fun submitted(turn: String, question: String, files: List<String>): Message {
        val message = Message(turn, question, files.toList())
        check(VoiceTaskRoute.isMessage(message.reference))
        messages.add(message)
        return message
    }

    fun recent() = messages.takeLast(16)

    // Do not fold private text into speech rows: those also feed overlays, minutes and caption export.
    fun snapshot(lines: List<MeetingTranscript.Line>, question: String): String? {
        val speech = JSONArray()
        for (index in firstLine until lines.size) {
            val line = lines[index]
            if (line.original.isBlank()) continue
            speech.put(JSONObject().put("time", line.time).put("speaker", line.speaker)
                .put("text", line.original).put("translation", line.translation))
        }
        val prior = JSONArray()
        for (message in messages) if (message.reply.isNotEmpty()) {
            prior.put(JSONObject().put("question", message.question).put("files", JSONArray(message.files))
                .put("answer", message.reply))
        }
        return JSONObject().put("conversation", speech).put("previous_messages", prior)
            .put("question", question).toString().takeIf { it.toByteArray().size <= MAX_BYTES }
    }

    companion object {
        const val MAX_BYTES = 128 * 1024
        fun samePeer(row: JSONObject, desktop: String, route: String, contact: String, fingerprint: String): Boolean {
            val peer = row.optJSONObject("voice_route") ?: return false
            return row.opt("voice_input") == true && peer.opt("answer_only") == true &&
                peer.opt("target") == "desktop" && peer.opt("desktop") == desktop &&
                peer.opt("route") == route && peer.opt("contact") == contact &&
                peer.has("peer_digest") && VoiceTaskRoute.samePeer(peer, fingerprint)
        }

        fun supported(file: AgentInputAttachment) =
            !file.isHistoricalReference && file.sizeBytes in 1..MAX_AGENT_ATTACHMENT_BYTES
    }
}

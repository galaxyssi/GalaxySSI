package com.galaxyssi.chat

import org.json.JSONObject

/** The caller's literal read scope is not a grant. The live voice review is still mandatory. */
internal data class VoiceInboxRead(
    val period: String,
    val sender: String? = null,
    val keywords: String? = null,
    val excerpts: Boolean = false,
    val label: Label? = null
) {
    enum class Label(val wire: String, val message: Int) {
        UNREAD("unread", R.string.voice_mail_label_unread),
        STARRED("starred", R.string.voice_mail_label_starred),
        IMPORTANT("important", R.string.voice_mail_label_important);

        companion object {
            fun parse(value: Any?) = values().firstOrNull { it.wire == value }
        }
    }

    val arguments: Map<String, String> get() = buildMap {
        put("period", period)
        sender?.let { put("sender", it) }
        keywords?.let { put("keywords", it) }
        if (excerpts) put("detail", "excerpts")
        label?.let { put("gmail_label", it.wire) }
    }

    val digest get() = AgentNativeJsonCodec.sha256(arguments.toSortedMap())

    fun permits(input: JSONObject): Boolean = normalize(input.keys().asSequence().associateWith { input.opt(it) }) == arguments

    companion object {
        const val BINDING = "inbox_scope_v1"

        private fun normalize(input: Map<String, Any?>) =
            if (input["detail"] == "previews") input - "detail" else input

        fun matches(binding: JSONObject, input: Map<String, Any?>): Boolean =
            binding.opt(BINDING) == AgentNativeJsonCodec.sha256(normalize(input).toSortedMap())
    }
}

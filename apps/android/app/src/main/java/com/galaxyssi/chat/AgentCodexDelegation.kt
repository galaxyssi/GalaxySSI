package com.galaxyssi.chat

/** Classify only the user-authored destination, never the task or model-generated tool text. */
internal enum class AgentCodexDelegation {
    CURRENT, PREVIOUS;

    fun instruction(goal: String, chat: String, previous: AgentTranscriptEntry?): String? {
        if (this == CURRENT) return goal
        val entry = previous?.takeIf {
            it.role == AgentTranscriptRole.USER && it.conversationId == chat && it.turnId.isNotBlank() &&
                it.sourceEntryId.isBlank() && it.sourceConversationId.isBlank() &&
                it.text.isNotBlank() && it.richOutputJson.isBlank() && it.richOutputChunkCount == 0 &&
                !VoiceTaskRoute.isDirect(it.turnId) && parse(it.text) != PREVIOUS
        } ?: return null
        // The direct executor has a fresh task context. Include only the referenced user turn.
        return "$goal\n\nPrevious user request in this conversation:\n${entry.text}"
    }

    companion object {
        private const val TARGET = """(?:(?:\u7535\u8111|\u684c\u9762|desktop|pc)(?:\u4e0a|\u7aef|\u7248)?\u7684?\s*)?@?codex(?![a-z0-9_-])"""
        private const val SEND = """(?:\u53d1\u9001\u7ed9|\u8f6c\u53d1\u7ed9|\u53d1\u7ed9|\u4ea4\u7ed9|\u59d4\u6258\u7ed9|\u8f6c\u4ea4\u7ed9|\u8ba9|\u53eb|\u8bf7|\u59d4\u6258)"""
        private val lead = Regex(
            """^(?:(?:\u8bf7|\u9ebb\u70e6|\u5e2e\u6211|\u5e2e\u5fd9|\u76f4\u63a5|\u4f60|\u518d)\s*)*(?:$SEND\s*|(?:\u628a|\u5c06)(?:\u8fd9\u4e2a|\u8fd9\u6761|\u4e0a\u4e00\u6761|\u521a\u624d\u7684|\u4e0a\u4e00\u4e2a|\u8fd9\u4ef6)?(?:\u4efb\u52a1|\u8bf7\u6c42|\u6307\u4ee4|\u95ee\u9898|\u9700\u6c42|\u4e8b|\u5b83)?\s*$SEND\s*)$TARGET""" +
                """|^(?:/codex|@codex)(?=\s|[:\uff1a,\uff0c]|$)""" +
                """|^(?:please\s+)?(?:ask|have|let|tell|send(?:\s+(?:this|it|this task))?\s+to|delegate(?:\s+(?:this|it))?\s+to)\s+codex\b""",
            RegexOption.IGNORE_CASE
        )
        private val suffix = Regex(
            """(?:[\uff0c,\u3002;\uff1b\u5e76]|\s|^(?:\u8bf7)?(?:\u628a|\u5c06)[^\uff0c,\u3002;\uff1b\n]+?)\s*+(?:\u8bf7|\u76f4\u63a5)?$SEND\s*$TARGET\s*(?:\u53bb|\u6765)?(?:\u6267\u884c|\u5904\u7406|\u5b8c\u6210|\u505a|\u67e5)?[\u3002.!\uff01\s]*$""",
            RegexOption.IGNORE_CASE
        )
        private val reference = Regex(
            """(?:[,\uff0c:\uff1a\u3002!\uff01\s]*(?:\u8ba9|\u8bf7|\u53eb)?(?:$TARGET|\u5b83|\u4ed6)?(?:\u53bb|\u6765|\u5e2e\u6211)?(?:\u67e5\u4e00\u4e0b|\u67e5\u8be2|\u67e5|\u5904\u7406|\u6267\u884c|\u5b8c\u6210|\u7ee7\u7eed|\u505a|\u529e)?(?:\u521a\u624d\u7684|\u4e0a\u4e00\u6761|\u8fd9\u4e2a|\u4e0a\u4e00\u4e2a|\u8fd9\u4ef6)?(?:\u8bf7\u6c42|\u95ee\u9898|\u4efb\u52a1|\u6307\u4ee4|\u4e8b)?[\u3002.!\uff01\s]*|(?:to\s+)?(?:do|handle|check|run)\s+(?:it|that|this)[.! ]*)""",
            RegexOption.IGNORE_CASE
        )
        private val notAnOrder = Regex(
            """^(?:\u4e0d\u8981|\u522b|\u4e0d\u7528|\u65e0\u9700|\u7981\u6b62|\u53d6\u6d88|\u4e3a\u4ec0\u4e48|\u5982\u4f55|\u600e\u4e48|\u5047\u5982|\u5982\u679c|\u80fd\u5426|\u662f\u5426|do not\b|don't\b|never\b)|\u5417[?\uff1f\u3002]?$""",
            RegexOption.IGNORE_CASE
        )

        fun parse(input: String, mentions: List<AgentRequestedMember> = emptyList()): AgentCodexDelegation? {
            val text = if (mentions.isEmpty()) input.trim() else {
                val peer = mentions.singleOrNull() ?: return null
                if (peer.agentId != "codex" && !peer.agentId.endsWith(":codex")) return null
                // Normalize only for recognition. The dispatched text keeps the selected label.
                input.trim().replaceFirst("@" + peer.displayName, "@codex")
            }
            if (text.isEmpty() || notAnOrder.containsMatchIn(text)) return null
            val start = lead.find(text)
            if (start != null) {
                val body = text.substring(start.range.last + 1).trim()
                if (notAnOrder.containsMatchIn(body) || body.startsWith("\u662f\u4ec0\u4e48\u610f\u601d")) return null
                return if (reference.matches(body) || reference.matches(body.filterNot(Char::isWhitespace))) PREVIOUS else CURRENT
            }
            if (text.any { it in "\n\r\"\u201c\u201d\u300c\u300d" } || text.contains("\u4e0d\u8981") || text.contains("\u522b\u53d1")) return null
            return if (suffix.containsMatchIn(text)) CURRENT else null
        }
    }
}

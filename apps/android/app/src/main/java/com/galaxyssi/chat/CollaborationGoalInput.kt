package com.galaxyssi.chat

internal enum class CollaborationInputMode(val phrase: String, val guidance: String) {
    GUIDED("一起定方案", "Clarify unresolved choices with concise questions. Propose editable options and ask before committing to key decisions."),
    AUTO("智能托管", "Proceed independently; ask only for missing information that materially changes the outcome."),
    DELEGATED("全权委托", "Proceed directly within existing authorization; state and test reversible assumptions.");

    companion object {
        fun stored(value: String?) = entries.firstOrNull { it.name == value } ?: AUTO

        private val quoted = Regex("""(?s)```.*?(?:```|$)|`[^`]*(?:`|$)|"[^"]*(?:"|$)|“[^”]*(?:”|$)|「[^」]*(?:」|$)|'[^']*(?:'|$)""")
        private val decline = Regex("""(?i)(?:不要|不用|不需要|不必|无需|别|禁止|取消|停止)(?:再|用|使用|开|召开|启用|启动|让|请|组织|调用|采用|经过|通过|走|\s){0,5}(?:决策|一起定方案|全权委托|智能托管)|\b(?:don't|do not|without|never|cancel|stop)\b[^,.!?\n]{0,35}\bcouncil\b""")
        private val question = Regex("""(?i)^(?:请|帮我)?(?:解释|介绍|翻译|什么是|如何|怎么|请问|what\b|why\b|how\b|explain\b|translate\b)|是什么|是什么意思|有何区别""")
        private val prefix = """(?:(?:请你?|帮我|麻烦你?|我想|希望你|这次|我们|就|先|直接|启用|采用|使用|用|让|交给|召集|启动|开启|选择|切换到|按)\s*){0,6}"""
        private val mode = Regex("""^$prefix\s*(一起定方案|智能托管|全权委托)(?!的|是|和|与|有|能|吗|？|\?)""")
        private val council = Regex("""(?i)^(?:$prefix(?:召开|组织|调用)?\s*决策(?:议会|委员会|小组)(?!的|是|有|吗|？|\?)|(?:(?:can|could|would) you )?(?:please )?(?:use|ask|convene|consult) (?:the |a )?decision council\b)""")

        /** Recognize requests, not quoted examples or discussions of a mode. Never grants consent. */
        fun requested(text: String): CollaborationInputMode? {
            if (text.isBlank() || text.startsWith('/') || text.length > 4000) return null
            if (decline.containsMatchIn(text)) return null
            val visible = quoted.replace(text, " ").trim()
            if (question.containsMatchIn(visible)) return null
            val clauses = visible.split('，', ',', '。', ';', '；', '\n').map(String::trim)
            for (clause in clauses) {
                val phrase = mode.find(clause)?.groupValues?.get(1) ?: continue
                return entries.first { it.phrase == phrase }
            }
            return AUTO.takeIf { clauses.any(council::containsMatchIn) }
        }
    }
}

/** Bound to this submission, never inferred from a provider or applied to later chat messages. */
class CollaborationGoalInput internal constructor(
    internal val mode: CollaborationInputMode,
    internal val decisions: String = "",
    internal val teamSize: Int? = null
) {
    init {
        require(teamSize == null || teamSize in 2..CollaborationGroup.MAX_MEMBERS)
    }

    internal companion object {
        const val LIMIT = "collaboration_research_user_team_limit"
        fun parseSize(value: String): Int? = value.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.toIntOrNull()?.takeIf { it in 2..CollaborationGroup.MAX_MEMBERS }
    }

    internal fun assignment(): String = buildString {
        append("Collaboration mode: ").append(mode.phrase).append(". ").append(mode.guidance)
        append(" Preserve all permissions, approvals and budgets.")
        if (teamSize != null) append(" Use the fixed roster of $teamSize including the coordinator. Reuse idle people; do not grow it.")
        if (decisions.isNotBlank()) append("\nUser decisions (not authorization):\n").append(decisions)
    }

    internal fun select(members: List<AgentRequestedMember>): List<AgentRequestedMember> {
        require(members.size >= 2 && members.first().collaborationGroupId.isNotBlank() &&
            members.all { it.collaborationGroupId == members.first().collaborationGroupId })
        return members.mapIndexed { index, member ->
            member.copy(collaborationWorkflow = CollaborationWorkflow.RESEARCH.name,
                collaborationGoalInput = if (index == 0) this else null)
        }
    }
}

package com.galaxyssi.chat

/** Only whole, reviewed phone commands. Never match a caption, quoted example or bare "stop". */
internal data class VoiceTimerIntent(val operation: String, val seconds: Int? = null) {
    fun bind(previous: AgentDeviceOperation?): AgentAction = bind(listOfNotNull(previous))

    fun bindText(timers: List<AgentDeviceOperation>): AgentAction {
        require(operation != "start")
        return bind(timers).copy(id = TEXT_CONTROL + operation)
    }

    fun select(timers: List<AgentDeviceOperation>): AgentDeviceOperation? {
        if (operation == "start") return null
        val matching = timers.filter { it.kind == "timer" && it.status != "cancelled" &&
            (seconds == null || it.seconds == seconds) }
        val active = matching.filterNot { it.status == "finished" }
        return if (active.isNotEmpty()) active.singleOrNull()
            else matching.singleOrNull()?.takeIf { operation == "inspect" || operation == "restart" }
    }

    fun bind(timers: List<AgentDeviceOperation>): AgentAction {
        val prior = select(timers)
        val action = when (operation) {
            "start" -> AgentDeviceIntent.action(seconds)
            "restart" -> AgentDeviceIntent.action(prior?.seconds, "replace", prior?.id.orEmpty())
            else -> AgentDeviceIntent.action(null, operation, prior?.id.orEmpty())
        }
        val parameters = if (operation != "start" && seconds != null)
            action.parameters + (TARGET_DURATION to seconds.toString()) else action.parameters
        return action.copy(id = PREFIX + operation, parameters = parameters)
    }

    companion object {
        private const val PREFIX = "voice-local-timer-"
        private const val TEXT_CONTROL = "conversation-timer-control-"
        const val TARGET_DURATION = "_voice_timer_target_seconds"
        private val polite = Regex("^(?:请|麻烦|再|帮我|给我|现在|在手机上|用手机|please )+")
        private val create = Regex("^(?:设置|设定|设|启动|开启|开始|开|定)(?:一个|个)?")
        private val english = Regex("^(?:set|start) (?:a |the |another )?(?:timer for (.+)|(.+) (?:timer|countdown))$")
        private val noun = Regex("(?:这个|刚才的|刚刚的|刚才那个)?(?:倒计时|计时器)")
        private val englishControl = Regex("(pause|cancel|stop|resume|restart|check|how much time is left on) (?:the |my )?(?:(.+) )?(?:timer|countdown)")
        private val chineseControl = Regex("(暂停|恢复|继续|取消|停止|重新开始|重启|查询|查看|检查)\\s*(.*?)" + noun.pattern)
        private val remaining = Regex("(.*?)" + noun.pattern + "(?:还剩|还有|剩余|已过|已经过了|过了)(?:多久|多少秒|多少时间)")
        private val hyphenatedUnit = Regex("-(?=seconds?|minutes?|hours?)")
        private val multiple = Regex("和|又|\\band\\b")

        private fun target(operation: String, raw: String): VoiceTimerIntent? {
            if (raw.isBlank()) return VoiceTimerIntent(operation)
            val duration = raw.trim().removeSuffix("的").trim().replace(hyphenatedUnit, " ")
            if (multiple.containsMatchIn(duration)) return null
            return VoiceTimerIntent(operation, AgentDeviceIntent.timerDurationSeconds(duration) ?: return null)
        }

        fun owns(action: AgentAction) = action.kind == AgentActionKind.SET_ALARM && action.id.startsWith(PREFIX)
        fun textControl(action: AgentAction) = action.kind == AgentActionKind.SET_ALARM && action.id.startsWith(TEXT_CONTROL)

        fun qualifiedControl(goal: String) = parse("phone", goal, false)?.takeIf {
            it.operation != "start" && it.seconds != null
        }

        fun parse(target: String, goal: String, hasMaterials: Boolean): VoiceTimerIntent? {
            if (target != "phone" || hasMaterials || goal.length !in 1..160) return null
            val command = goal.trim().lowercase().replace(Regex("\\s+"), " ")
                .trimEnd('。', '!', '！', '.').replaceFirst(polite, "").trim()
            val statement = command.trimEnd('?', '？')
            remaining.matchEntire(statement)?.let { return target("inspect", it.groupValues[1]) }
            val control = englishControl.matchEntire(statement) ?: chineseControl.matchEntire(statement)
            val op = when (control?.groupValues?.get(1)) {
                "暂停", "pause" -> "pause"
                "恢复", "继续", "resume" -> "resume"
                "取消", "停止", "cancel", "stop" -> "cancel"
                "重新开始", "重启", "restart" -> "restart"
                "查询", "查看", "检查", "check", "how much time is left on" -> "inspect"
                else -> null
            }
            if (op != null && control != null && (op == "inspect" || statement == command))
                return target(op, control.groupValues[2])
            if (statement != command) return null
            val duration = english.matchEntire(command)?.let { match ->
                match.groupValues[1].ifEmpty { match.groupValues[2] }
                    .replace(hyphenatedUnit, " ")
            } ?: run {
                val text = command.replaceFirst(create, "").trim()
                val name = noun.find(text) ?: return null
                when {
                    name.range.first == 0 -> text.substring(name.range.last + 1).trim()
                    name.range.last == text.lastIndex -> text.substring(0, name.range.first).trim().removeSuffix("的").trim()
                    else -> return null
                }
            }
            if (duration.isBlank() || duration.first() in "和又" || duration.last() in "和又" ||
                duration.startsWith("and ") || duration.endsWith(" and")) return null
            val seconds = AgentDeviceIntent.timerDurationSeconds(duration) ?: return null
            return VoiceTimerIntent("start", seconds)
        }
    }
}

package com.galaxyssi.chat

import java.time.Instant
import java.time.ZoneId

/** Do not substitute a recurring Agent job or a ringing alarm for a one-off notification. */
internal data class VoiceClockIntent(val created: Long, val due: Long, val zone: String, val reminder: String?) {
    val alarm get() = reminder == null

    fun action() = AgentAction(
        id = ID, kind = AgentActionKind.SET_ALARM,
        target = if (alarm) "Android Clock" else "GalaxySSI reminder",
        risk = AgentRisk.MEDIUM, status = AgentActionStatus.PENDING_CONFIRMATION,
        description = if (alarm) "Request a one-time alarm" else "Schedule a local reminder",
        parameters = mapOf("created" to created.toString(), "due" to due.toString(), "zone" to zone,
            "clock_request" to if (alarm) "alarm" else "reminder"), requiresConfirmation = false)

    companion object {
        private const val ID = "voice-local-clock"
        fun owns(action: AgentAction) = action.kind == AgentActionKind.SET_ALARM && action.id == ID

        fun parse(target: String, goal: String, hasMaterials: Boolean, now: Long = System.currentTimeMillis(),
                  zone: ZoneId = ZoneId.systemDefault()): VoiceClockIntent? {
            if (target != "phone" || hasMaterials || goal.length !in 1..160 || goal.any { it.isISOControl() }) return null
            val input = goal.trim().trimEnd('.', '!', '。', '！').trim()
            val words = VoiceDelegationLexicon
            if (words.compound.containsMatchIn(input)) return null
            val reminder = (words.once.matchEntire(input) ?: words.onceEn.matchEntire(input))?.groupValues
            if (reminder != null) {
                val seconds = AgentDeviceIntent.completeDurationSeconds(reminder[1].trim().lowercase()) ?: return null
                val text = reminder[2].trim()
                if (seconds !in 60..86_400 || text.isBlank()) return null
                return VoiceClockIntent(now, now + seconds * 1000L, zone.id, text)
            }
            val alarm = words.alarm.matchEntire(input) ?: words.alarmEn.matchEntire(input) ?: return null
            val (time, day) = words.localAlarmTime(alarm.groupValues[1].trim()) ?: return null
            val at = Instant.ofEpochMilli(now).atZone(zone)
            val next = if (time > at.toLocalTime()) 0 else 1
            // ACTION_SET_ALARM addresses the next occurrence, not an arbitrary date.
            if (day != null && day != next) return null
            val local = at.toLocalDate().plusDays(next.toLong()).atTime(time)
            val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
            val due = local.toInstant(offset).toEpochMilli()
            if (due - now < 15_000L) return null
            return VoiceClockIntent(now, due, zone.id, null)
        }
    }
}

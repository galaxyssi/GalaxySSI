package com.galaxyssi.chat

import android.content.Context
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

/** A recurring header read, never an arbitrary prompt or a reusable foreground tool grant. */
internal data class DesktopInboxSchedule(
    val time: LocalTime, val weekdays: Boolean, val period: String, val important: Boolean, val zone: ZoneId
) {
    val trigger get() = AgentProactiveTrigger(AgentProactiveTriggerKind.CRON,
        listOf(time.minute, time.hour, "*", "*", if (weekdays) "1-5" else "*").joinToString(" "), zone.id)

    fun label(context: Context, showTime: Boolean = true): String = listOfNotNull(
        context.getString(if (weekdays) R.string.digest_weekdays else R.string.digest_daily),
        time.toString().takeIf { showTime }, zone.id, context.getString(when (period) {
            "today" -> R.string.digest_today
            "yesterday" -> R.string.digest_yesterday
            else -> R.string.digest_last_day
        })
    ).joinToString(" · ")

    fun title(context: Context) = context.getString(if (important) R.string.digest_important else R.string.digest_all)

    fun window(at: Long): Pair<Long, Long> {
        val due = Instant.ofEpochMilli(at).atZone(zone)
        val date = due.toLocalDate()
        val midnight = date.atStartOfDay(zone).toEpochSecond()
        return when (period) {
            "today" -> midnight to due.toEpochSecond()
            "yesterday" -> date.minusDays(1).atStartOfDay(zone).toEpochSecond() to midnight
            else -> due.toEpochSecond() - 86_400L to due.toEpochSecond()
        }
    }

    fun task(context: Context, chat: String, desktop: String, route: String, fingerprint: String,
             account: String, existing: AgentProactiveTask? = null): AgentProactiveTask {
        require(validMailbox(account) && chat.isNotBlank() && desktop.isNotBlank() &&
            route.isNotBlank() && fingerprint.isNotBlank())
        val config = JSONObject().put("time", time.toString()).put("days", if (weekdays) "weekdays" else "daily")
            .put("period", period).put("importance", if (important) "important" else "all")
            .put("account", account).put("desktop", desktop).put("fingerprint", fingerprint)
        val id = existing?.taskId ?: "digest-" + java.util.UUID.randomUUID()
        val action = AgentProactiveAction(AgentProactiveActionKind.NATIVE_TOOL, TOOL, prompt = title(context),
            argumentsJson = config.toString(), conversationId = chat, clientRouteId = route,
            scheduleOrigin = ORIGIN, scheduleText = label(context), deliveryMode = "notify")
        // FIRE_ONCE substitutes the wake-up time for the original occurrence.
        val policy = AgentProactivePolicy(misfire = AgentProactiveMisfirePolicy.CATCH_UP, catchUpLimit = 1,
            maxAttempts = 1, maxConsecutiveFailures = 0)
        return existing?.copy(name = title(context), trigger = trigger, action = action, policy = policy,
            revision = existing.revision + 1, consecutiveFailures = 0, enabled = true)
            ?: AgentProactiveTask(id, title(context), trigger, action, policy)
    }

    companion object {
        const val TOOL = "galaxyssi.desktop.mail.digest"
        const val ORIGIN = "reviewed_inbox_v1"
        private val address = Regex("[a-zA-Z0-9._%+-]{1,64}@[a-zA-Z0-9.-]{1,190}")
        fun validMailbox(value: String) = value.length <= 254 && address.matches(value)

        fun parse(input: JSONObject, zone: ZoneId = ZoneId.systemDefault()): DesktopInboxSchedule? {
            val raw = input.opt("time") as? String ?: return null
            if (!Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(raw)) return null
            val days = input.opt("days") as? String ?: return null
            val period = input.opt("period") as? String ?: return null
            val importance = input.opt("importance") as? String ?: return null
            if (days !in setOf("daily", "weekdays") || importance !in setOf("important", "all") ||
                period !in setOf("today", "yesterday", "last_24_hours") || period == "today" && raw == "00:00") return null
            return DesktopInboxSchedule(LocalTime.parse(raw), days == "weekdays", period, importance == "important", zone)
        }

        fun owns(task: AgentProactiveTask) = task.action.targetId == TOOL || task.action.scheduleOrigin == ORIGIN

        // A local daily schedule has one occurrence even when the wall clock rolls back.
        fun firstOccurrence(task: AgentProactiveTask, at: Long): Long =
            Instant.ofEpochMilli(at).atZone(ZoneId.of(task.trigger.timeZone))
                .withEarlierOffsetAtOverlap().toInstant().toEpochMilli()

        fun nextAfter(task: AgentProactiveTask, cron: AgentCronExpression, now: Long): Long {
            val next = cron.nextAfter(now, task.trigger.timeZone)
            return if (owns(task) && firstOccurrence(task, next) != next)
                cron.nextAfter(next, task.trigger.timeZone) else next
        }

        fun sameScope(a: AgentProactiveTask, b: AgentProactiveTask): Boolean {
            if (!owns(a) || !owns(b) || a.trigger != b.trigger ||
                a.action.conversationId != b.action.conversationId || a.action.clientRouteId != b.action.clientRouteId)
                return false
            val left = JSONObject(a.action.argumentsJson)
            val right = JSONObject(b.action.argumentsJson)
            return left.getString("account").equals(right.getString("account"), ignoreCase = true) &&
                listOf("desktop", "fingerprint", "importance", "period", "days", "time")
                    .all { left.getString(it) == right.getString(it) }
        }

        fun authorized(task: AgentProactiveTask, run: AgentProactiveRun): Boolean = runCatching {
            val cause = JSONObject(run.causeJson)
            val action = task.action
            val spec = parse(JSONObject(action.argumentsJson), ZoneId.of(task.trigger.timeZone))
            task.enabled && task.taskId == run.taskId && !run.status.terminal &&
                firstOccurrence(task, run.scheduledForMillis) == run.scheduledForMillis &&
                action.kind == AgentProactiveActionKind.NATIVE_TOOL && action.targetId == TOOL &&
                action.scheduleOrigin == ORIGIN && action.conversationId.isNotBlank() &&
                action.clientRouteId.isNotBlank() && spec?.trigger == task.trigger &&
                cause.getInt("task_revision") == task.revision && cause.getString("type") == "cron" &&
                cause.getLong("scheduled_for_millis") == run.scheduledForMillis &&
                AgentProactiveTaskScheduler.initialNextRun(task, run.scheduledForMillis - 1L) == run.scheduledForMillis
        }.getOrDefault(false)
    }
}

internal class DesktopDigestOccurrence private constructor(
    val task: AgentProactiveTask, val run: AgentProactiveRun, val desktop: String, private val fingerprint: String,
    private val spec: DesktopInboxSchedule, val arguments: AgentNativeJsonObject
) {
    @Volatile var stage: VoiceDesktopProgress.Stage? = null
        private set
    val onStage: (VoiceDesktopProgress.Stage) -> Unit = {
        stage = it
        ConversationScheduleState.notifyChanged(task.taskId)
    }

    fun current(context: Context): Boolean {
        val store = AgentProactiveTaskStore(context)
        val saved = store.task(task.taskId) ?: return false
        val pending = store.run(run.runId) ?: return false
        if (saved.action != task.action || saved.revision != task.revision || pending.status.terminal ||
            !saved.enabled || pending.scheduledForMillis != run.scheduledForMillis) return false
        val chat = AgentTranscriptStore(context).conversation(task.action.conversationId) ?: return false
        if (chat.privateMode || chat.trackingPaused || chat.globalTopicKey.isNotBlank()) return false
        val link = GalaxySSILinkProtocol.serverLink(context, desktop, task.action.clientRouteId) ?: return false
        return link.paired && link.fullDesktopExecutor && link.desktopFingerprint == fingerprint &&
            link.routes.clientRouteId == task.action.clientRouteId && GalaxySSILinkProtocol.isCryptographicallyReady(context, link)
    }

    fun outcome(context: Context, result: AgentNativeToolExecutionResult): ConversationScheduleOutcome {
        if (!result.isSuccess) {
            val code = result.error?.code.orEmpty()
            val resource = when (code) {
                "mail_login_required", "mail_account_mismatch" -> R.string.digest_login
                "desktop_tool_unavailable", "desktop_access_revoked", "mail_connector_unavailable",
                "mail_service_unavailable" -> R.string.digest_unavailable
                else -> R.string.digest_unknown
            }
            return ConversationScheduleOutcome(if (resource == R.string.digest_unknown)
                AgentProactiveRunStatus.UNVERIFIED else AgentProactiveRunStatus.FAILED, context.getString(resource), code)
        }
        val data = result.output
        val receipt = data["remote_receipt"] as Map<*, *>
        val provenance = data["remote_provenance"] as Map<*, *>
        require(receipt["invocation_id"] == run.runId && receipt["idempotency_key"] == run.runId &&
            receipt["status"] == "succeeded" && receipt["input_sha256"] == AgentNativeJsonCodec.sha256(arguments) &&
            provenance["tool_id"] == DesktopInboxSchedule.TOOL &&
            provenance["tool_version"] == AgentDesktopRemoteNativeTools.VERSION)
        val rows = data["messages"] as List<*>
        val partial = data["partial"] as Boolean
        val evidence = result.metadata["remote_verification_evidence"] as Map<*, *>
        require(result.metadata["desktop_id"] == desktop && evidence["service"] == "Gmail" &&
            evidence["partial"] == partial && evidence["count"] == data["count"] &&
            result.metadata["remote_verification_status"] == (if (partial) "skipped" else "passed") &&
            rows.size <= 10 && rows.size == (data["count"] as Number).toInt() &&
            data["importance"] == arguments["importance"] && data["untrusted_content"] == true &&
            listOf("from_epoch", "until_epoch").all { (data[it] as Number).toLong() == arguments[it] })
        val start = arguments.getValue("from_epoch") as Long
        val end = arguments.getValue("until_epoch") as Long
        val format = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(spec.zone)
        val sources = mutableSetOf<String>()
        val summary = context.getString(if (partial) R.string.digest_partial else R.string.digest_count, rows.size)
        val links = rows.mapIndexed { index, row ->
            val mail = row as Map<*, *>
            val source = mail["source"] as String
            require(source.matches(Regex("https://mail\\.google\\.com/mail/#all/[A-Za-z0-9_-]{1,96}")) &&
                sources.add(source))
            val received = Instant.parse(mail["received_at"] as String)
            require(received.epochSecond in start until end)
            fun field(key: String) = (mail[key] as String).take(160)
                .replace(Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]"), " ")
                .replace(Regex("(?i)(https?://|www\\.)\\S+"), "…")
            AgentRichBlock("inbox-$index", AgentRichBlockType.LINK, title = field("subject").ifBlank { "Gmail" },
                uri = source, metadata = mapOf("detail" to format.format(received) + " · " + field("sender"),
                    "untrusted_content" to "true"))
        }
        return ConversationScheduleOutcome(if (partial) AgentProactiveRunStatus.UNVERIFIED else
            AgentProactiveRunStatus.COMPLETED, summary, if (partial) "partial_inbox" else "",
            if (links.isEmpty()) "" else AgentRichContentCodec.encode(links))
    }

    companion object {
        fun from(task: AgentProactiveTask, run: AgentProactiveRun): DesktopDigestOccurrence {
            require(DesktopInboxSchedule.authorized(task, run))
            val config = JSONObject(task.action.argumentsJson)
            val spec = requireNotNull(DesktopInboxSchedule.parse(config, ZoneId.of(task.trigger.timeZone)))
            val (start, end) = spec.window(run.scheduledForMillis)
            val account = config.getString("account")
            require(DesktopInboxSchedule.validMailbox(account) && start < end)
            val desktop = config.getString("desktop")
            val fingerprint = config.getString("fingerprint")
            require(desktop.isNotBlank() && fingerprint.isNotBlank())
            return DesktopDigestOccurrence(task, run, desktop, fingerprint, spec, mapOf(
                "from_epoch" to start, "until_epoch" to end, "account" to account,
                "importance" to config.getString("importance")))
        }
    }
}

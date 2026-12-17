package com.galaxyssi.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** The peer deduplicates completed events before sending numeric samples. Null is not zero. */
internal class VoiceUsage {
    private val replies = Counts()
    private val transcription = Counts()
    var durationMs = 0L
        private set

    private class Counts {
        val totals = LongArray(7)
        val available = IntArray(7)
        var samples = 0

        fun accept(data: JSONArray) {
            samples++
            totals.indices.forEach { i ->
                val value = data.opt(i + 1)
                if (value is Int && value in 0..1_000_000_000) {
                    totals[i] += value
                    available[i]++
                }
            }
        }

        fun encode() = JSONObject().put("samples", samples)
            .put("counts", JSONArray(available.toList())).put("totals", JSONArray(totals.toList()))

        fun restore(data: JSONObject) {
            samples = data.getInt("samples")
            val counts = data.getJSONArray("counts")
            val sum = data.getJSONArray("totals")
            totals.indices.forEach { i ->
                totals[i] = sum.getLong(i)
                available[i] = counts.getInt(i)
                require(totals[i] >= 0 && available[i] in 0..samples)
            }
        }
    }

    fun accept(raw: String) {
        if (raw.length > 160) return
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return
        if (data.length() != 8 || data.opt(0) !is Boolean) return
        (if (data.getBoolean(0)) transcription else replies).accept(data)
    }

    fun encode(elapsed: Long): String {
        durationMs = elapsed.coerceAtLeast(0)
        return JSONObject().put("ms", durationMs).put("response", replies.encode())
            .put("asr", transcription.encode()).toString()
    }

    internal fun reported(asr: Boolean, index: Int): Long? {
        val counts = if (asr) transcription else replies
        return counts.totals[index].takeIf { counts.available[index] > 0 }
    }

    fun summary(context: Context): String = buildString {
        fun section(asr: Boolean, title: Int) {
            val counts = if (asr) transcription else replies
            if (counts.available.none { it > 0 }) return
            if (isNotEmpty()) append("\n\n")
            append(context.getString(title))
            fun line(index: Int, label: Int) {
                val value = reported(asr, index)
                if (index >= 4 && value == null) return
                append('\n').append(context.getString(label)).append("   ")
                when {
                    value == null -> append(context.getString(R.string.voice_usage_unknown))
                    index == 6 -> append(context.getString(R.string.voice_usage_seconds, value / 1000.0))
                    else -> append(value)
                }
                if (value != null && counts.available[index] < counts.samples)
                    append(context.getString(R.string.voice_usage_partial, counts.available[index], counts.samples))
            }
            line(0, R.string.voice_usage_audio_in)
            if (!asr) line(1, R.string.voice_usage_audio_out)
            line(2, R.string.voice_usage_text_in)
            if (!asr || counts.available[3] > 0) line(3, R.string.voice_usage_text_out)
            line(4, R.string.voice_usage_total_in)
            line(5, R.string.voice_usage_total_out)
            if (asr) line(6, R.string.voice_usage_asr_time)
        }
        section(false, R.string.voice_usage_replies)
        section(true, R.string.voice_usage_asr)
        if (isEmpty()) append(context.getString(R.string.voice_usage_no_tokens))
    }

    companion object {
        const val LAST = "last_realtime_usage_v1"
        fun decode(value: String?): VoiceUsage? = runCatching {
            val data = JSONObject(value ?: return null)
            VoiceUsage().apply {
                durationMs = data.getLong("ms").also { require(it >= 0) }
                replies.restore(data.getJSONObject("response"))
                transcription.restore(data.getJSONObject("asr"))
            }
        }.getOrNull()
    }
}

internal object VoiceQuota {
    fun describe(context: Context, data: JSONObject?, now: Long): String {
        when (data?.optString("state")) {
            "denied" -> return context.getString(R.string.voice_quota_denied)
            "offline" -> return context.getString(R.string.codex_voice_offline)
            "timeout" -> return context.getString(R.string.voice_quota_timeout)
            "ok" -> Unit
            else -> return context.getString(R.string.voice_quota_unavailable)
        }
        val rows = data?.optJSONArray("windows")
        val observed = data?.optLong("observed") ?: 0L
        if (rows == null || observed !in 1L..253402300799L) return context.getString(R.string.voice_quota_unavailable)
        val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val lines = (0 until rows.length()).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val key = row.optString("bucket").takeIf { it.matches(Regex("[a-zA-Z0-9._:-]{1,64}")) }
                ?: return@mapNotNull null
            val used = (row.opt("used") as? Number)?.toDouble() ?: return@mapNotNull null
            if (used !in 0.0..100.0) return@mapNotNull null
            val minutes = row.optInt("minutes", 0)
            val window = when {
                minutes <= 0 -> context.getString(if (row.optString("slot") == "secondary")
                    R.string.voice_quota_secondary else R.string.voice_quota_primary)
                minutes % 1440 == 0 -> context.getString(R.string.voice_quota_days, minutes / 1440)
                minutes % 60 == 0 -> context.getString(R.string.voice_quota_hours, minutes / 60)
                else -> context.getString(R.string.voice_quota_minutes, minutes)
            }
            val reset = row.optLong("reset", 0).takeIf { it in 1L..253402300799L }?.times(1000)
            val heading = (if (key == "codex") "Codex" else key) + " · " + window + "\n"
            if (reset != null && reset <= now) return@mapNotNull heading + context.getString(R.string.voice_quota_expired)
            val percent = java.text.NumberFormat.getPercentInstance().apply { maximumFractionDigits = 6 }
            heading + context.getString(R.string.voice_quota_used, percent.format(used / 100),
                percent.format((100 - used) / 100)) + "\n" + context.getString(R.string.voice_quota_reset,
                reset?.let { format.format(Date(it)) } ?: context.getString(R.string.voice_usage_unknown))
        }
        if (lines.isEmpty()) return context.getString(R.string.voice_quota_unavailable)
        return lines.joinToString("\n\n") + "\n\n" +
            context.getString(R.string.voice_quota_checked, format.format(Date(observed * 1000)))
    }
}

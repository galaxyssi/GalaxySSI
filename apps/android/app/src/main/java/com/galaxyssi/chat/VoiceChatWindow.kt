package com.galaxyssi.chat

import java.text.Normalizer
import java.time.DayOfWeek
import java.time.LocalDate

/** Local evidence from one approved WeChat image, never a search of the account's history. */
internal object VoiceChatWindow {
    const val BINDING = "chat_days_v1"
    const val OBSERVED = "chat_date_observed_v1"

    data class Days(val first: LocalDate, val last: LocalDate) {
        fun encode() = first.toString() + "/" + last
    }

    // Resolve once at submission. A delayed scroll or lookup must not move the requested week.
    fun bind(period: String?, today: LocalDate = LocalDate.now()): Days? {
        if (period == null || period == VoiceWindowGate.AMBIGUOUS) return null
        when (period) {
            "today" -> return Days(today, today)
            "yesterday" -> return Days(today.minusDays(1), today.minusDays(1))
            "last_7_days" -> return Days(today.minusDays(6), today)
        }
        val monday = today.with(DayOfWeek.MONDAY)
        val start = when {
            period.startsWith("last_week") -> monday.minusWeeks(1)
            period.startsWith("this_week") -> monday
            else -> return null
        }
        val suffix = period.substringAfter("week", "")
        return when (suffix) {
            "" -> Days(start, start.plusDays(6))
            "_weekend" -> Days(start.plusDays(5), start.plusDays(6))
            else -> suffix.removePrefix("_").toLongOrNull()?.takeIf { it in 0L..6L }
                ?.let { start.plusDays(it) }?.let { Days(it, it) }
        }
    }

    fun decode(value: String): Days? = runCatching {
        val days = Days(LocalDate.parse(value.substringBefore('/')), LocalDate.parse(value.substringAfter('/')))
        days.takeIf { it.encode() == value && it.last in it.first..it.first.plusDays(6) }
    }.getOrNull()

    private val timestamp = Regex(
        """(?:(\d{4})[-/.年])?(\d{1,2})[-/.月](\d{1,2})日?(?:(?:星期|周)([一二三四五六日天]))?""")
    private val clock = Regex("""(?:上午|下午|晚上|凌晨|早上|中午|AM|PM)?(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d)?(?:AM|PM)?$""")
    private val separator = Regex(
        """(?:今天|昨天|前天|TODAY|YESTERDAY|(?:星期|周)[一二三四五六日天]|\d{1,4}[年/.月-]\d{1,2}.*|(?:周|星期)?[一二三四五六日天]?|.*[:：]\d{2})""")

    private fun anchor(label: String, captureDay: LocalDate?): LocalDate? {
        when (label) {
            "今天", "TODAY" -> return captureDay
            "昨天", "YESTERDAY" -> return captureDay?.minusDays(1)
            "前天" -> return captureDay?.minusDays(2)
        }
        val parts = timestamp.matchEntire(label)?.groupValues ?: return null
        val year = parts[1].toIntOrNull() ?: captureDay?.year ?: return null
        val date = runCatching { LocalDate.of(year, parts[2].toInt(), parts[3].toInt()) }.getOrNull() ?: return null
        val weekday = parts[4].singleOrNull()
        if (weekday != null && "一二三四五六日天".indexOf(weekday).coerceAtMost(6) + 1 != date.dayOfWeek.value)
            return null
        return date.takeIf { captureDay == null || it <= captureDay }
    }

    // Stay inside the message pane. Sidebar previews, the chat title, composer and
    // date separators cannot become a clue. Never carry an anchor across screenshots.
    fun messages(ocr: AgentOcrResult, days: Days?, captureDay: LocalDate?): List<String> {
        if (ocr.width <= 0 || ocr.height <= 0) return emptyList()
        val candidates = ocr.lines.filter {
            it.left >= ocr.width * 0.35 && it.top >= ocr.height * 0.10 && it.right in (it.left + 1)..ocr.width &&
                it.bottom > it.top && it.bottom <= ocr.height * 0.78
        }.sortedBy { it.top }
        val rows = mutableListOf<String>()
        var active = days == null
        var below = 0
        for (line in candidates) {
            val text = Normalizer.normalize(line.text, Normalizer.Form.NFKC).uppercase().trim()
            if (text.isBlank()) continue
            val center = (line.left.toDouble() + line.right) / (2 * ocr.width)
            // Strip the time before spaces: "12-10 9:15" is not "12-1 09:15".
            val time = clock.find(text)
            val label = text.take(time?.range?.first ?: text.length).filterNot(Char::isWhitespace)
            if (center in 0.52..0.80 && (separator.matches(label) || time != null && label.length <= 12)) {
                val date = anchor(label, captureDay)
                active = days == null || date != null && date in days.first..days.last
                below = line.bottom
                continue
            }
            if (active && line.top >= below && text.any(Char::isLetterOrDigit)) rows.add(line.text)
        }
        return rows
    }
}

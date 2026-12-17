package com.galaxyssi.chat

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class VoiceChatWindowTest {
    private val today = LocalDate.of(2026, 12, 16)
    private val lastWeek = VoiceChatWindow.bind("last_week", today)!!

    private fun frame(vararg lines: AgentOcrLine) = AgentOcrResult("", lines.toList(), 1000, 800)
    private fun row(text: String, y: Int, x: Int = 400) = AgentOcrLine(text, x, y, x + 140, y + 20)
    private fun date(text: String, y: Int) = row(text, y, 580)

    @Test fun onlyOneSupportedMessagePeriodAppliesAndItDoesNotDriftDuringDelivery() {
        val words = VoiceDelegationLexicon
        val speech = "把上周微信客户提到的报价单发到我手机"
        assertEquals("last_week", words.chatPeriod(speech))
        assertEquals("yesterday", words.chatPeriod("整理昨天微信客户的消息"))
        assertEquals("last_7_days", words.chatPeriod("Review WeChat messages from the last seven days"))
        assertEquals("last_week_4", words.chatPeriod("请查微信里上个星期五客户说的报价单"))
        assertEquals("this_week_weekend", words.chatPeriod("微信客户这周末的消息"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, words.chatPeriod("昨天微信消息里提到的上周的文件"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, words.chatPeriod("不查昨天微信的消息"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, words.chatPeriod("Do not read yesterday's WeChat messages"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, words.chatPeriod("昨天的微信消息和淘宝订单"))
        assertNull(words.chatPeriod("不要查昨天的淘宝订单"))
        assertNull(words.chatPeriod("查昨天的淘宝订单，排除微信消息"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, words.chatPeriod("总结昨天上午的微信消息"))
        assertNull(words.chatPeriod("查一下昨天淘宝订单的物流"))
        assertNull(words.chatPeriod("查微信消息"))
        assertEquals("2026-12-07/2026-12-13", lastWeek.encode())
        assertEquals(lastWeek, VoiceChatWindow.decode(lastWeek.encode()))
        assertEquals("2026-12-11/2026-12-11", VoiceChatWindow.bind("last_week_4", today)?.encode())
        assertEquals("2026-12-12/2026-12-13", VoiceChatWindow.bind("last_week_weekend", today)?.encode())
        assertNull(VoiceChatWindow.decode("2026-12-07/2026-12-14"))
        assertNull(VoiceChatWindow.decode("2026-12-13/2026-12-07"))
        assertNull(VoiceChatWindow.decode("bad"))
    }

    @Test fun orderingAndLocationKeepSidebarDraftsAndOtherWeeksOutOfTheLookup() {
        val observed = frame(row("Q-902.pdf", 200, 95), row("Q-904.pdf", 697),
            row("Q-901", 30), row("发你编号 Q-121.pdf", 220), row("Q-903", 420),
            row("Q-905", 110), date("2026年12月10日 星期四 10:20", 150), date("昨天 10:32", 380))
        val messages = VoiceChatWindow.messages(observed, lastWeek, today)
        assertTrue(VoiceFileClue.matches("Q-121", messages))
        for (n in 901..905) assertFalse(VoiceFileClue.matches("Q-" + n, messages))
        assertEquals(listOf("Q-905", "发你编号 Q-121.pdf", "Q-903"),
            VoiceChatWindow.messages(observed, null, today))
        assertTrue(VoiceChatWindow.messages(frame(row("Q-121", 300)), lastWeek, today).isEmpty())
    }

    @Test fun couldNotDateIsDifferentFromNoRecords() {
        fun dated(label: String, captured: LocalDate?, days: VoiceChatWindow.Days = lastWeek) =
            VoiceChatWindow.messages(frame(date(label, 90), row("Q-402", 130)), days, captured)
        val yesterday = VoiceChatWindow.bind("yesterday", today)!!
        assertEquals(listOf("Q-402"), dated("昨天 13:40", today, yesterday))
        assertTrue(dated("昨天 13:40", today.plusDays(1), yesterday).isEmpty())
        assertTrue(dated("昨天 13:40", null, yesterday).isEmpty())
        assertEquals(listOf("Q-402"), dated("2026-12-10 9:15", null))
        assertEquals(listOf("Q-402"), dated("12月10日", today))
        for (label in listOf("12月10日", "2026年12月10日 星期一", "2026/12/34", "星期四 08:30", "08:30"))
            assertTrue(label, dated(label, null).isEmpty())
        val interrupted = frame(date("2026/12/10", 110), date("星期二 15:00", 200), row("Q-402", 250))
        assertTrue(VoiceChatWindow.messages(interrupted, lastWeek, today).isEmpty())
    }
}

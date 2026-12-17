package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceWindowSourceTest {
    private val words = VoiceDelegationLexicon

    @Test fun aWindowDoesNotImplyFileAccess() {
        for (item in listOf("整理昨天的微信客户消息", "查一下订单物流", "只汇总报价单消息，不要搜索文件",
            "查找微信里提到报价单的消息", "把微信里关于合同的聊天记录发到我手机",
            "Find WeChat messages about the signed quote",
            "Summarize WeChat messages about the quote, don't search files")) {
            assertFalse(item, words.wantsFileLookup(item))
        }
        for (item in listOf("把上周微信客户提到的报价单发到我手机", "到项目目录找合同定稿",
            "看微信消息，再到项目目录找对应的合同",
            "Locate the quote mentioned in WeChat", "Return the signed quote mentioned in Gmail")) {
            assertTrue(item, words.wantsFileLookup(item))
        }
    }

    @Test fun clueMustBeLiteralAndCompleteWithinOneRecognizedLine() {
        val lines = listOf("报价单编号 Q-121，定稿", "星河项目 合同", "request A-341.3")
        for (clue in listOf("Q-121", "q-121", "星河项目", "A-341.3"))
            assertTrue(clue, VoiceFileClue.matches(clue, lines))
        for (clue in listOf("Q-12", "121", "A-341", "Q", "Q-121*", "定稿星河项目", "../Q-121", " Q-121"))
            assertFalse(clue, VoiceFileClue.matches(clue, lines))
        assertFalse(VoiceFileClue.matches("Q-121", listOf("Q-1210", "Q-121-B", "ABC_Q-121")))
        assertTrue(VoiceFileClue.matches("Q-121", listOf("Q-1210, Q-121")))
        assertFalse(VoiceFileClue.matches("123", listOf("REV.123")))
        assertTrue(VoiceFileClue.matches("Q-121", listOf("报价单 Q-121.PDF。")))
        assertFalse(VoiceFileClue.matches("Q-121", listOf("Q-121.revA", "Q-121.pdf.exe")))
        for (name in listOf("报价单", "定稿.pdf", "最新报价单.pdf", "PDF", "the final quote", "attachment.docx"))
            assertFalse(name, VoiceFileClue.matches(name, listOf(name)))
    }
}

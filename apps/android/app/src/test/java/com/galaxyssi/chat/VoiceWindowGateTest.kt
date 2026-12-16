package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceWindowGateTest {
    private fun result(vararg rows: AgentOcrLine) = AgentOcrResult("", rows.toList(), 1000, 800)

    @Test fun orderNumberMustBeLabelledUniqueAndComplete() {
        val scope = requireNotNull(VoiceWindowGate.target("查一下淘宝订单号 123456789 到哪了"))
        assertEquals(scope, VoiceWindowGate.target("Check Taobao order ID 123456789"))
        assertEquals(VoiceWindowGate.AMBIGUOUS, VoiceWindowGate.target("查淘宝订单号123456789和订单号123456780"))
        assertNull(VoiceWindowGate.target("帮我看看淘宝订单，物流单号123456789"))
        assertNull(VoiceWindowGate.target("查淘宝最近30天的订单"))
        fun check(vararg rows: String) = VoiceWindowGate.recordIssue("taobao", scope,
            result(*rows.map { AgentOcrLine(it) }.toTypedArray()))
        assertNull(check("订单编号：123 456 789", "运输中"))
        assertNull(check("Order number: 123456789"))
        for (row in listOf("订单号：1234567890", "物流单号：123456789", "123456789", "订单号：12345***9"))
            assertEquals(row, R.string.voice_window_wrong_order, check(row))
        assertEquals(R.string.voice_window_wrong_order, check("订单号：123456789", "订单号：987654321"))
    }

    @Test fun chatHeaderDoesNotAcceptASidebarOrAnotherConversationsText() {
        val scope = requireNotNull(VoiceWindowGate.target("帮我整理昨天微信里客户星河科技的消息"))
        assertEquals(scope, VoiceWindowGate.target("Summarize WeChat messages from “星河科技”"))
        assertNull(VoiceWindowGate.target("整理昨天微信客户的消息"))
        assertNull(VoiceWindowGate.target("查一下微信里关于合同的聊天记录"))
        val header = AgentOcrLine("星河科技", 320, 25, 450, 68)
        fun check(line: AgentOcrLine) = VoiceWindowGate.recordIssue("wechat", scope, result(line))
        assertNull(check(header))
        assertEquals(R.string.voice_window_wrong_chat, check(header.copy(left = 30, right = 160)))
        assertEquals(R.string.voice_window_wrong_chat, check(header.copy(top = 380, bottom = 420)))
        assertEquals(R.string.voice_window_wrong_chat, check(header.copy(text = "星河科技二部")))
        val receipt = VoiceTaskRoute("pc", "route", "desktop", "contact").toJson()
        assertFalse(receipt.has(VoiceWindowGate.BINDING))
        assertFalse(receipt.toString().contains("星河科技"))
    }

    @Test fun challengesOnlyBlockAndDoNotAcceptAChatLineAsLoginProof() {
        for (lines in listOf(listOf("请使用手机微信扫码登录"), listOf("请在手机上确认登录。"),
            listOf("Scan the QR code to log in"), listOf("密码登录", "短信登录"),
            listOf("获取验证码", "立 即 登 录"), listOf("Password", "Sign In"))) {
            assertEquals(R.string.voice_window_sign_in, VoiceWindowGate.obstacle(lines))
        }
        assertEquals(R.string.voice_window_unreadable, VoiceWindowGate.obstacle(listOf("  ", "…")))
        assertNull(VoiceWindowGate.obstacle(listOf("Q-121", "他说请在手机上确认登录。")))
        assertNull(VoiceWindowGate.obstacle(listOf("Sign in", "Orders shipped")))
        assertNull(VoiceWindowGate.obstacle(listOf("WeChat - Notes", "How do I log in to WeChat?")))
    }
}

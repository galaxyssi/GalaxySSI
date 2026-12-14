package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoicePdfDownloadTest {
    private fun offer(goal: String, display: Boolean = false, target: String = "agent") =
        VoicePdfDownload.offer(VoiceProposal("a".repeat(32), target, goal, display))

    @Test fun directSaveRequiresExplicitDownloadAndOneLiteralOrReviewedMaterial() {
        val goal = "生成一个只写有“Sample text”的单页 PDF，放进聊天供我下载，再下载一遍检查。"
        assertEquals("Sample text", offer(goal)?.literal)
        assertEquals("Short text", offer("Download a PDF containing only \"Short text\"")?.literal)
        assertEquals(VoicePdfDownload(null), offer("把清单下载为 PDF", true, "phone"))
        assertNull(offer("把清单下载为 PDF"))
        assertNull(offer(goal, target = "desktop"))
        assertNull(offer("生成只含“内容”的 PDF"))
        assertNull(offer("下载只含“第一段”和“第二段”的 PDF"))
        assertNull(offer("生成只含“内容”的 PDF，不要下载"))
        assertNull(offer("把刚才的结果总结后下载为PDF", true))
        assertNull(offer("下载文件到手机", true))
    }
}

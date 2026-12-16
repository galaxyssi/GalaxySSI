package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceDocumentIntentTest {
    @Test fun numberFromTheCallerIsRequiredInSearchNameContentAndTheEncryptedBinding() {
        val intent = VoiceDocumentIntent("把报价单 Q-121 的 PDF 发到我的手机")
        assertEquals("q-121", intent.reference)
        assertTrue(intent.needsComparison)
        assertFalse(VoiceDocumentIntent("把报价单Q-1210的PDF发到我的手机").preserves(intent))
        val binding = VoiceTaskRoute("pc", "route", "desktop", "codex").toJson()
        assertFalse(binding.has(VoiceDocumentIntent.REFERENCE_BINDING))
        val digest = VoiceDocumentIntent.referenceDigest(requireNotNull(intent.reference))
        assertFalse(binding.toString().lowercase().contains("q-121"))
        val tools = AgentDesktopRemoteNativeTools
        val search = JSONObject().put("query", "Q-121")
        assertTrue(VoiceDocumentIntent.permitsReference(digest, tools.FILE_SEARCH, search))
        assertFalse(VoiceDocumentIntent.permitsReference(digest, tools.FILE_SEARCH, search.put("query", "Q-1210")))
        val check = JSONObject("""{"required_terms":["Q-121","Acme"]}""")
        assertTrue(VoiceDocumentIntent.permitsReference(digest, tools.FILE_COMPARE, check))
        assertFalse(VoiceDocumentIntent.permitsReference(digest, tools.FILE_COMPARE,
            JSONObject("""{"required_terms":["Q-1210","Acme"]}""")))
        assertFalse(intent.permitsReturn("Q-121.pdf", null))
        assertTrue(intent.permitsReturn("quote/Q-121-v2.1.pdf", check))
        val deliver = JSONObject().put("relative_path", "quote/Q-121-v2.1.pdf")
        assertTrue(VoiceDocumentIntent.permitsReference(digest, tools.FILE_RETURN, deliver))
        for (name in listOf("Q-1210.pdf", "Q-121-B.pdf", "Q-121.3.pdf", "Q-121/other.pdf")) {
            assertFalse(name, intent.permitsReturn(name, check))
            assertFalse(name, VoiceDocumentIntent.permitsReference(digest, tools.FILE_RETURN, deliver.put("relative_path", name)))
        }
        assertFalse(intent.permitsReturn("Q-121.pdf", JSONObject("""{"required_terms":["Q-122"]}""")))
        val conflict = VoiceDocumentIntent("找到 Q-121 或者 Q-122 的报价单发给我")
        assertEquals(VoiceDocumentIntent.CLARIFY, conflict.reference)
        assertFalse(conflict.permitsCheck(check))
        assertFalse(conflict.permitsReturn("Q-121.pdf", check))
    }

    @Test fun fileFormatIsBoundAtSearchComparisonAndDeliveryNotJustInThePrompt() {
        val tools = AgentDesktopRemoteNativeTools
        val intent = VoiceDocumentIntent("把上周微信客户提到的报价单 PDF 发到我手机")
        val format = intent.format
        assertEquals("pdf", format)
        assertFalse(VoiceDocumentIntent("把报价单发到我手机").preserves(intent))
        assertFalse(VoiceDocumentIntent("把报价单 DOCX 发到我手机").preserves(intent))
        assertTrue(intent.permitsReturn("approved/报价单.PDF", null))
        assertFalse(intent.permitsReturn("approved/报价单.pdf.docx", null))
        fun permits(tool: String, raw: String) = VoiceDocumentIntent.permitsFormat(format, tool, JSONObject(raw))
        assertFalse(permits(tools.FILE_SEARCH, "{}"))
        assertTrue(permits(tools.FILE_SEARCH, """{"extensions":[".PDF"]}"""))
        assertFalse(permits(tools.FILE_SEARCH, """{"extensions":["pdf","docx"]}"""))
        assertTrue(permits(tools.MAIL_DOCUMENTS, """{"extension":"pdf"}"""))
        assertFalse(permits(tools.MAIL_DOCUMENTS, """{"extension":"txt"}"""))
        assertTrue(permits(tools.FILE_COMPARE, """{"files":[{"relative_path":"a.pdf"},{"relative_path":"b.PDF"}]}"""))
        assertFalse(permits(tools.FILE_COMPARE, """{"files":[{"relative_path":"a.pdf"},{"relative_path":"b.pdf.exe"}]}"""))
        assertFalse(permits(tools.FILE_RETURN, """{"relative_path":"a.pdf/b.xlsx"}"""))
        assertTrue(permits(tools.FILE_RETURN, """{"relative_path":"quote.pdf"}"""))
        assertTrue(permits(tools.WINDOW_REVIEW, "{}"))
        val route = VoiceTaskRoute("pc", "route", "desktop", "codex")
        assertFalse(route.toJson().has(VoiceDocumentIntent.FORMAT_BINDING))
        assertFalse(route.copy(answerOnly = true).toJson().has(VoiceDocumentIntent.FORMAT_BINDING))
    }

    @Test fun ambiguousFormatsAreNotAnImplicitPermissionToPickOne() {
        val words = VoiceDelegationLexicon
        assertEquals(null, words.requestedFormat("Check myPDFclient and Q-PDF2"))
        assertEquals("xlsx", words.requestedFormat("找一下表格.xlsx，不要PDF"))
        assertEquals("pdf", words.requestedFormat("Return PDFs, not DOCX"))
        assertEquals("pdf", words.requestedFormat("请把PDF合同发到我手机上"))
        for (request in listOf("不要PDF", "Return a DOCX or a PDF", "把xlsx转成pdf发给我")) {
            val format = words.requestedFormat(request)
            assertEquals(request, VoiceDocumentIntent.CLARIFY, format)
            assertFalse(VoiceDocumentIntent.permitsFormat(format, AgentDesktopRemoteNativeTools.FILE_SEARCH,
                JSONObject("""{"extensions":["pdf"]}""")))
        }
    }

    @Test fun deliveryRequiresTheOriginalTaskNotAFileInstruction() {
        for (goal in listOf("帮我核对这个报价单", "找到后不用发到我的手机", "发给客户", "不要发给我",
            "发给我的客户", "传给我们", "Return the quote to my customer",
            "Look up the customer quote", "Send this to my customer", "Do not send it to my phone")) {
            assertFalse(goal, VoiceDocumentIntent(goal).permitsReturn("send to my phone.pdf", null))
        }
        for (goal in listOf("把报价单发到我的手机", "把这个文件发给我", "Return the quote",
            "Send the quote to my phone")) {
            assertTrue(goal, VoiceDocumentIntent(goal).permitsReturn("quote.pdf", null))
        }
    }

    @Test fun finalIsNotANewDateOrAHighVersionAndDraftPathsCannotWin() {
        assertTrue(VoiceDocumentIntent("不要草稿，定稿发给我").delivery)
        assertFalse(VoiceDocumentIntent("只看定稿，不要发给我").delivery)
        assertTrue(VoiceDocumentIntent("No drafts, send the final quote to my phone").delivery)
        val intent = VoiceDocumentIntent("找出上周微信里客户提到的报价单，去电脑项目目录核对最新定稿，把 PDF 发到我手机上")
        val check = JSONObject().put("required_terms", JSONArray(listOf("Q-121", "定稿")))
        assertFalse(intent.permitsReturn("Q-121.pdf", null))
        assertFalse(intent.permitsCheck(check))
        check.put("excluded_terms", JSONArray(listOf("草稿", "初稿", "未定稿", "非定稿", "draft", "not final")))
        assertTrue(intent.permitsReturn("approved/Q-121.pdf", check))
        for (path in listOf("草稿/Q-121.pdf", "Q-121_draft.pdf", "未定稿/Q-121.pdf", "Q-121-not-final.pdf"))
            assertFalse(path, intent.permitsReturn(path, check))
        assertFalse(intent.permitsCheck(check.put("selection", "latest_modified")))
        assertFalse(intent.permitsCheck(check.put("selection", "highest_version")))
        check.remove("selection")
        assertFalse(intent.permitsCheck(check.put("required_terms", JSONArray(listOf("Q-121")))))
    }

    @Test fun selectionCannotBeIntroducedByThePlannerOrAnExternalClue() {
        val modified = VoiceDocumentIntent("找最近修改的报价单发给我")
        val version = VoiceDocumentIntent("Return the highest filename version")
        val ordinary = VoiceDocumentIntent("把报价单发给我")
        val args = JSONObject().put("selection", "latest_modified")
        assertTrue(modified.permitsCheck(args))
        assertFalse(version.permitsCheck(args))
        assertFalse(ordinary.permitsCheck(args))
        args.put("selection", "highest_version")
        assertTrue(version.permitsCheck(args))
        assertFalse(modified.permitsCheck(args))
        assertFalse(ordinary.permitsCheck(args))
    }
}

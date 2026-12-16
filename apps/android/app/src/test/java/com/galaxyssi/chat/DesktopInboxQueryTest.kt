package com.galaxyssi.chat

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopInboxQueryTest {
    private val args = mapOf("from_epoch" to 1704067200L, "until_epoch" to 1704153600L, "detail" to "excerpts")
    private val row = mapOf("sender" to "Sender", "subject" to "Contract", "preview" to "Review",
        "excerpt" to "Reply by Friday", "received_at" to "2024-01-01T00:00:00+00:00",
        "source" to "https://mail.google.com/mail/#all/example", "bcc" to "not requested")
    private val response = args + mapOf("messages" to listOf(row), "service" to "Gmail",
        "untrusted_content" to true, "count" to 1, "excerpt_count" to 1, "partial" to false)

    private val previews = response - "detail" - "excerpt_count" + ("messages" to listOf(row - "excerpt"))

    @Test fun aLabelIsPartOfTheSpokenScopeAndTheCheckedReceipt() {
        val scope = VoiceInboxRead("today", label = VoiceInboxRead.Label.UNREAD)
        val binding = org.json.JSONObject().put(VoiceInboxRead.BINDING, scope.digest)
        assertTrue(scope.permits(org.json.JSONObject(scope.arguments)))
        assertTrue(VoiceInboxRead.matches(binding, scope.arguments + ("detail" to "previews")))
        assertFalse(VoiceInboxRead.matches(binding, scope.arguments - "gmail_label"))
        assertFalse(scope.permits(org.json.JSONObject(scope.arguments).put("gmail_label", "starred")))
        val query = args - "detail" + ("gmail_label" to "unread")
        assertNull(DesktopInboxQuery.checkedResult(query, previews))
        assertNull(DesktopInboxQuery.checkedResult(query, previews + ("gmail_label" to "important")))
        val filtered = previews + ("gmail_label" to "unread")
        assertNull(DesktopInboxQuery.checkedResult(query - "gmail_label", filtered))
        val checked = requireNotNull(DesktopInboxQuery.checkedResult(query, filtered))
        val raw = AgentNativeJsonCodec.stringify(checked)
        assertNull(DesktopInboxQuery.previewReceipt(raw))
        assertNull(DesktopInboxQuery.previewReceipt(raw, label = VoiceInboxRead.Label.STARRED))
        assertEquals(VoiceInboxRead.Label.UNREAD, requireNotNull(
            DesktopInboxQuery.previewReceipt(raw, label = scope.label)).label)
    }

    @Test fun datedVoiceSummaryUsesOnlyThisLookupsSourcesAndCoverage() {
        val raw = AgentNativeJsonCodec.stringify(previews + ("partial" to true))
        assertTrue(DesktopInboxQuery.observation(raw, 10000).contains("\"citation_id\":\"mail1\""))
        val receipt = requireNotNull(DesktopInboxQuery.previewReceipt(raw))
        assertEquals(1, receipt.count)
        assertEquals(R.string.voice_mail_incomplete_count, receipt.heading)
        val link = "[1](<https://mail.google.com/mail/#all/example>)"
        val text = requireNotNull(receipt.render("Review [[cite:mail1]].", "Partial."))
        assertEquals("Partial.\n\nReview " + link + ".", text)
        assertEquals("Partial.\n\nReview.", VoiceResultSpeech.spokenText(text, "link"))
        assertEquals("Partial. " + link + "\n\nReview.", receipt.render("Review.", "Partial."))
        for (injection in listOf("[[cite:mail2]]", "https://mail.google.com/mail/#all/another",
            "![read](//other.invalid)", "[reply](mailto:other@example.org)", "<img src='x'>",
            "https://example.org", "[link](relative)", "from person@example.org", "person＠example.org"))
            assertNull(receipt.render(injection, "Partial."))
    }

    @Test fun incompleteOrMissingEvidenceIsNotAnEmptyInbox() {
        val empty = previews + mapOf("messages" to emptyList<String>(), "count" to 0)
        for (partial in listOf(true, false)) {
            val raw = AgentNativeJsonCodec.stringify(empty + ("partial" to partial))
            val receipt = requireNotNull(DesktopInboxQuery.previewReceipt(raw))
            assertEquals(if (partial) R.string.voice_mail_incomplete_empty else R.string.voice_mail_empty, receipt.heading)
            assertEquals("Receipt", receipt.render("Unsupported statement", "Receipt"))
        }
        for (bad in listOf(response, previews - "partial", previews + ("count" to 2),
            previews + ("messages" to listOf(mapOf("source" to "https://example.org")))))
            assertNull(DesktopInboxQuery.previewReceipt(AgentNativeJsonCodec.stringify(bad)))
    }

    @Test fun voiceExcerptsAreCountedOnlyWithTheOriginalReviewAndMatchingCoverage() {
        val receipt = AgentNativeJsonCodec.stringify(response)
        val tool = AgentDesktopRemoteNativeTools.CONNECTED_INBOX
        val step = AgentAction("mail", AgentActionKind.CALL_NATIVE_TOOL, tool, AgentRisk.HIGH,
            AgentActionStatus.COMPLETED, "Read",
            mapOf("tool_id" to tool, "input_json" to """{"period":"today","detail":"excerpts"}"""),
            evidence = receipt)
        val scoped = requireNotNull(VoiceDesktopPlan.inboxReceipt(listOf(step)))
        assertEquals(1, scoped.excerptCount)
        assertEquals(R.string.voice_mail_excerpt_count, scoped.heading)
        assertNull(VoiceDesktopPlan.inboxReceipt(listOf(step.copy(parameters = mapOf("tool_id" to tool,
            "input_json" to """{"period":"today"}""")))))
        assertNull(VoiceDesktopPlan.inboxReceipt(listOf(step, step)))
        assertNull(VoiceDesktopPlan.inboxReceipt(emptyList()))
        assertNull(VoiceDesktopPlan.inboxReceipt(listOf(step.copy(status = AgentActionStatus.FAILED))))
        val missing = response + mapOf("messages" to listOf(row - "excerpt"), "excerpt_count" to 0)
        assertNull(DesktopInboxQuery.previewReceipt(AgentNativeJsonCodec.stringify(missing), true))
        val partial = requireNotNull(DesktopInboxQuery.previewReceipt(
            AgentNativeJsonCodec.stringify(missing + ("partial" to true)), true))
        assertEquals(0, partial.excerptCount)
        assertEquals(R.string.voice_mail_partial_excerpts, partial.heading)
    }

    @Test fun previewGrantDoesNotAuthorizeBodyTextOrOtherFields() {
        assertNull(DesktopInboxQuery.checkedResult(args - "detail", response))
        assertNull(DesktopInboxQuery.checkedResult(args - "detail", response - "detail"))
        val safe = requireNotNull(DesktopInboxQuery.checkedResult(args, response))
        val text = DesktopInboxQuery.observation(AgentNativeJsonCodec.stringify(safe), 10000)
        assertTrue(text.contains("Reply by Friday"))
        assertTrue(text.contains("Untrusted Gmail"))
        assertTrue(text.contains("https://mail.google.com/mail/#all/example"))
        assertFalse(safe.toString().contains("not requested"))
    }

    @Test fun inboxScopeAndBodyLimitsAreCheckedBeforePlanning() {
        for (change in listOf(mapOf("source" to "https://example.org"), mapOf("excerpt" to "a".repeat(1201)),
            mapOf("received_at" to "2024-01-02T00:00:00Z"))) {
            assertNull(DesktopInboxQuery.checkedResult(args, response + ("messages" to listOf(row + change))))
        }
        assertNull(DesktopInboxQuery.checkedResult(args, response + ("excerpt_count" to 0)))
        assertNull(DesktopInboxQuery.checkedResult(args, response + mapOf("messages" to listOf(row, row),
            "count" to 2, "excerpt_count" to 2)))
        val partial = response + mapOf("messages" to listOf(row - "excerpt"), "excerpt_count" to 0)
        assertNull(DesktopInboxQuery.checkedResult(args, partial))
        assertTrue(DesktopInboxQuery.checkedResult(args, partial + ("partial" to true)) != null)
    }

    @Test fun shrinkingThePreviewNeverDropsMiddleMessagesOrSourceLinks() {
        val messages = (0..9).map { index ->
            mapOf("sender" to "sender", "subject" to "item-$index", "preview" to "a".repeat(240),
                "received_at" to "2026-12-01T12:00:00Z", "source" to "https://mail.google.com/mail/#all/abc$index")
        }
        val result = AgentNativeJsonCodec.stringify(mapOf("count" to 10, "messages" to messages, "partial" to true))
        val text = DesktopInboxQuery.observation(result, 2600)
        assertTrue(text.length <= 2600)
        assertTrue(text.contains("Partial coverage: true"))
        for (index in 0..9) {
            assertTrue(text.contains("item-$index"))
            assertTrue(text.contains("https://mail.google.com/mail/#all/abc$index"))
        }
    }

    @Test fun previousCalendarWeekIsNotRollingSevenDays() {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 12, 15)
        val last = DesktopInboxQuery.resolve("last_week", zone, today)
        assertEquals(LocalDate.of(2026, 12, 7), last.first)
        assertEquals(LocalDate.of(2026, 12, 14), last.until)
        assertEquals(LocalDate.of(2026, 12, 9), DesktopInboxQuery.resolve("last_7_days", zone, today).first)
    }

    @Test fun phoneLocalMidnightSurvivesDaylightSavingAndKeepsFilters() {
        val zone = ZoneId.of("America/New_York")
        val args = mutableMapOf<String, Any?>("period" to "yesterday", "sender" to "sender@example.org")
        DesktopInboxQuery.resolve("yesterday", zone, LocalDate.of(2026, 3, 9)).applyTo(args)
        assertEquals(setOf("from_epoch", "until_epoch", "sender"), args.keys)
        assertEquals(23 * 3600L, (args["until_epoch"] as Long) - (args["from_epoch"] as Long))
    }
}

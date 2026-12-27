package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollaborationAssessmentNoticeTest {
    private val first = "https://example.org/paper/1"
    private val second = "https://example.net/article_(1)?q=A&x=2"
    private val raw = JSONObject().put("format", CollaborationGoalLoop.FORMAT)
        .put("summary", "Reviewed the report.\nLimitations remain.").put("decision", "achieved")
        .put("criteria", JSONArray()
            .put(JSONObject().put("id", "internal-only").put("evidence", JSONArray().put(first)
                .put("file:///private/a").put("https://user:secret@example.org/").put("javascript:alert(1)")))
            .put(JSONObject().put("evidence", JSONArray().put("See [source]($second)").put(first))))
        .toString()

    private fun entry(value: String = raw) = AgentTranscriptEntry("row", AgentTranscriptRole.ASSISTANT,
        value, 123L, conversationId = "group", taskId = "task")

    @Test fun existingNoticesShowPublicTextAndDistinctClickableSources() {
        val stored = entry()
        val visible = CollaborationPagePolicy.project(listOf(stored)).single()
        assertTrue(visible.text.startsWith("Reviewed the report.\nLimitations remain."))
        val links = AgentInlineMarkdown.parse(visible.text).filter { it.style == AgentInlineStyle.LINK }
        assertEquals(listOf(first, second), links.map { it.url })
        assertEquals(links.map { it.url }, links.map { it.text })
        for (hidden in listOf("format", "decision", "internal-only", "secret", "private", "javascript"))
            assertFalse(visible.text.contains(hidden))
        assertEquals(raw, stored.text)
        assertEquals(stored.id, visible.id)
        assertEquals(visible, CollaborationAssessmentNotice.present(visible))
    }

    @Test fun richMirrorIsReplacedButOtherContentIsKept() {
        val rich = AgentRichContentCodec.encode(listOf(
            AgentRichBlock("control", AgentRichBlockType.TEXT, text = raw),
            AgentRichBlock("note", AgentRichBlockType.TEXT, text = "Supporting note")))
        val visible = CollaborationAssessmentNotice.present(entry("Reviewed the report.").copy(richOutputJson = rich))
        assertFalse(visible.richOutputJson.contains(CollaborationGoalLoop.FORMAT))
        val blocks = AgentRichContentCodec.decode(visible.richOutputJson)
        assertTrue(blocks.first().text.contains(first))
        assertEquals("Supporting note", blocks.last().text)
    }

    @Test fun ordinaryJsonUserContentAndProcessRowsStayIntact() {
        listOf(entry("""{"format":"different","data":"${CollaborationGoalLoop.FORMAT}"}"""),
            entry("Explain " + CollaborationGoalLoop.FORMAT),
            entry().copy(role = AgentTranscriptRole.USER),
            entry().copy(role = AgentTranscriptRole.PROCESS)).forEach {
                assertSame(it, CollaborationAssessmentNotice.present(it))
            }
    }

    @Test fun chunkedAssessmentWaitsForFullRecordInsteadOfRenderingFragments() {
        val prefix = """{"summary":"Example","criteria":[{"evidence":["$first"]}]"""
        val full = prefix + ""","format":"${CollaborationGoalLoop.FORMAT}"}"""
        val preview = entry(prefix).copy(textChunkCount = 3, textLength = full.length)
        assertTrue(CollaborationAssessmentNotice.needsFullEntry(preview))
        assertFalse(CollaborationAssessmentNotice.needsFullEntry(preview.copy(text = "Other message")))
        assertFalse(CollaborationAssessmentNotice.needsFullEntry(entry(full)))
        assertTrue(CollaborationAssessmentNotice.present(entry(full)).text.startsWith("Example"))
        assertFalse(CollaborationAssessmentNotice.present(entry(full.dropLast(1))).text.contains("criteria"))
    }

    @Test fun fencedAndAlreadyLinkedSummariesDoNotDuplicateTheSource() {
        val linked = JSONObject(raw).put("summary", "See [paper]($first)").toString()
        val visible = CollaborationAssessmentNotice.present(entry("```json\n$linked\n```"))
        assertEquals(listOf(first, second), AgentInlineMarkdown.parse(visible.text).mapNotNull {
            if (it.style == AgentInlineStyle.LINK) it.url else null
        })
    }
}

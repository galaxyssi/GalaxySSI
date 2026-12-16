package com.galaxyssi.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class DesktopDocumentReceiptTest {
    private val candidate = "e".repeat(32)
    private val uri = "galaxyssi-artifact://task/return/$candidate/quote.pdf"
    private val sha = "a".repeat(64)
    private val input = mapOf("candidate_id" to candidate, "relative_path" to "final/quote.pdf", "size_bytes" to 42)
    private val result = mapOf("artifact_uri" to uri, "sha256" to sha, "name" to "quote.pdf", "size_bytes" to 42L,
        "task_id" to "task", "artifact_id" to AgentAttachmentTransferProtocol.sha256((uri + "\u0000" + sha).toByteArray()))

    @Test fun requiresOriginalSelectionTaskAndContentVersion() {
        assertTrue(DesktopDocumentReceipt.matches(input, "task", result))
        assertFalse(DesktopDocumentReceipt.matches(input, "other", result))
        assertFalse(DesktopDocumentReceipt.matches(input + ("candidate_id" to "b".repeat(32)), "task", result))
        for ((key, value) in mapOf("artifact_uri" to "file:///quote.pdf", "artifact_id" to "e".repeat(64),
                "name" to "draft.pdf", "size_bytes" to 43, "sha256" to "b".repeat(64))) {
            assertFalse(DesktopDocumentReceipt.matches(input, "task", result + (key to value)))
        }
    }

    @Test fun firstManifestPinsContentEvenWithoutAnEarlierComparison() {
        val row = JSONObject().put("name_hash", AgentNativeJsonCodec.sha256("quote.pdf"))
            .put("expires", Long.MAX_VALUE).put("task", "task").put("size", 42L)
        assertTrue(DesktopDocumentInbox.matches(row, candidate, result))
        row.put("artifact", result.getValue("artifact_id"))
        assertTrue(DesktopDocumentInbox.matches(row, candidate, result))
        val changed = "b".repeat(64)
        val replacement = result + mapOf("sha256" to changed,
            "artifact_id" to AgentAttachmentTransferProtocol.sha256((uri + "\u0000" + changed).toByteArray()))
        assertTrue(DesktopDocumentReceipt.matches(input, "task", replacement))
        assertFalse(DesktopDocumentInbox.matches(row, candidate, replacement))
        assertFalse(DesktopDocumentInbox.matches(row.put("expires", 1), candidate, result))
        assertFalse(DesktopDocumentReceipt.matches(input, "task", result + ("size_bytes" to 42.9)))
        assertFalse(DesktopDocumentReceipt.matches(input + ("size_bytes" to 42.9), "task", result))
    }

    @Test fun materializedReceiptPreservesOriginalFileAndTaskIdentity() {
        val card = DesktopDocumentReceipt.block(result)
        val local = card.copy(uri = "content://synthetic/document", metadata = card.metadata +
            mapOf("storage" to "app_private", "artifact_source_uri" to card.uri, "size" to "42 B"))
        assertTrue(DesktopDocumentReceipt.matchesSaved(card, local))
        assertFalse(DesktopDocumentReceipt.matchesSaved(card, card))
        for (key in local.metadata.keys - "size") {
            assertFalse(DesktopDocumentReceipt.matchesSaved(card, local.copy(metadata = local.metadata - key)))
        }
    }

    @Test fun pathsAreBoundEvenWhenTheSenderRecomputesTheArtifactId() {
        val name = "\u7a3f +~.pdf"
        val chosen = input + ("relative_path" to "final/$name")
        val encoded = uri.replace("quote.pdf", "%E7%A8%BF%20%2B~.pdf")
        fun accepts(path: String) = DesktopDocumentReceipt.matches(chosen, "task", result + mapOf(
            "name" to name, "artifact_uri" to path,
            "artifact_id" to AgentAttachmentTransferProtocol.sha256((path + "\u0000" + sha).toByteArray())))
        assertTrue(accepts(encoded))
        assertFalse(accepts(encoded.replace("%20", "+")))
        assertFalse(accepts(encoded.replace("task", "another")))
        assertFalse(accepts(encoded.replace(candidate, "d".repeat(32))))
    }
}

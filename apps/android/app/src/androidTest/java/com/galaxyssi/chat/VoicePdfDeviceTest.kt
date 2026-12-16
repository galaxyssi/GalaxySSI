package com.galaxyssi.chat

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import java.io.File
import java.util.UUID
import org.junit.Test

class VoicePdfDeviceTest {
    @Test fun reviewedListRendersAndOpens() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        val chat = UUID.randomUUID().toString()
        val turn = "rtvoice-$chat"
        val scope = AgentWorkspaceScope.id(chat)
        val root = File(app.filesDir, "agent-native-workspaces")
        val directory = File(root, scope)
        check(directory.mkdirs())
        val links = (1..150).map { "https://example.invalid/meeting/$it" }
        val written = MeetingTranscript()
        links.mapIndexed { i, url -> "${i + 1}. 合成会议｜人工智能与生物学研讨会｜$url" }
            .chunked(25).forEachIndexed { i, rows -> written.addWritten(rows.joinToString("\n"), i * 1000L, "GalaxySSI") }
        val selection = written.writtenChoices()
        written.addWritten("DO_NOT_EXPORT https://example.invalid/not-approved", 7000, "GalaxySSI")
        val input = VoiceWrittenInput(requireNotNull(written.reviewedText(selection)))
        try {
            VoiceTaskFiles.stage(app, chat, turn, listOf(input.file), input)
            val tools = AgentWorkspaceFileTools(root.toPath(), artifactInspector = AgentArtifactOpenability(app)::inspect)
            val registry = AgentPhoneNativeToolCatalog.createRegistry(tools, object : AgentActionExecutor {
                override fun execute(action: AgentAction, screen: ScreenContext): AgentActionResult = error("Unexpected device action")
            }, { error("No screen access") })
            val result = registry.invoke(AgentPhoneNativeToolCatalog.WORKSPACE_EXPORT,
                mapOf("workspace_id" to scope, "path" to "inputs/$turn/voice-display.txt", "pdf_name" to "会议清单.pdf"),
                AgentNativeToolInvocationContext(conversationId = chat, turnId = turn,
                    grantedPermissions = setOf(AgentPhoneNativeToolCatalog.WORKSPACE_PRIVATE_PERMISSION),
                    grantedConsents = setOf(AgentPhoneNativeToolCatalog.WORKSPACE_WRITE_CONSENT)))
            check(result.isSuccess) { result.toJson() }
            val card = AgentRichContentCodec.decode(AgentRuntimeArtifactUi.artifactOutput(result.output, zh = true)).single()
            check(card.title == "会议清单.pdf" && card.actions.any { it.verb == "open_runtime_artifact" })
            val payload = requireNotNull(AgentRuntimeArtifactActionPayload.decode(
                card.actions.single { it.verb == "save_runtime_artifact" }.value))
            val file = AgentRuntimeArtifactUi.resolve(app, payload).getOrThrow()
            val pages = PDDocument.load(file).use { pdf ->
                val urls = pdf.pages.flatMap { page -> page.annotations.filterIsInstance<PDAnnotationLink>().map {
                    check(it.rectangle.width > 0 && it.rectangle.height > 0)
                    (it.action as PDActionURI).uri
                } }
                check(urls.distinct() == links) { "Unexpected PDF link set: ${urls.distinct().size}" }
                pdf.numberOfPages
            }
            PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                check(renderer.pageCount == pages && pages > 1)
                repeat(pages) { i ->
                    renderer.openPage(i).use { page ->
                        val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        image.eraseColor(Color.WHITE)
                        page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        check((70 until image.height - 20 step 2).any { y ->
                            (24 until image.width - 24 step 2).any { x -> image.getPixel(x, y) != Color.WHITE }
                        }) { "Blank PDF body on page $i" }
                        image.recycle()
                    }
                }
            }
            inst.sendStatus(2, Bundle().apply { putInt("verifiedPages", pages); putInt("links", links.size) })
            if (InstrumentationRegistry.getArguments().getString("verifyDownloads") == "true") {
                verifyDownloads(app, file, payload)
            }
        } finally {
            AgentTurnAttachmentRegistry.remove(turn)
            directory.deleteRecursively()
        }
    }

    private fun verifyDownloads(app: Context, source: File, payload: AgentRuntimeArtifactActionPayload) {
        val resolver = app.contentResolver
        val prefix = "VoicePDF-${UUID.randomUUID()}"
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        fun rows(): Map<String, Uri> = requireNotNull(resolver.query(collection,
            arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
            "relative_path=? AND _display_name LIKE ? AND owner_package_name=?",
            arrayOf("Download/GalaxySSI/", "$prefix%", app.packageName), null)).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(1),
                ContentUris.withAppendedId(collection, cursor.getLong(0))) }
        }
        check(rows().isEmpty())
        val request = payload.copy(displayName = "$prefix.pdf")
        val exporter = AgentRuntimeArtifactExporter(app)
        try {
            val names = List(2) {
                exporter.saveToDownloads(source, request).getOrThrow().substringAfterLast('/')
            }
            val saved = rows()
            check(names.distinct().size == 2 && saved.keys == names.toSet())
            saved.values.forEach { uri ->
                val bytes = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
                check(AgentAttachmentTransferProtocol.sha256(bytes) == payload.sha256)
                PDDocument.load(bytes).use { check(it.numberOfPages > 1) }
            }
        } finally {
            rows().values.forEach { check(resolver.delete(it, null, null) == 1) }
            check(rows().isEmpty())
        }
    }
}

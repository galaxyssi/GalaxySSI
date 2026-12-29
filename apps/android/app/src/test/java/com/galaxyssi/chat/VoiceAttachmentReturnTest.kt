package com.galaxyssi.chat

import org.junit.Assert.*
import org.junit.Test

class VoiceAttachmentReturnTest {
    private val photo = ComposerAttachmentItem("a", "content://photo", "photo.jpg", "image/jpeg", 128)
    private val pdf = ComposerAttachmentItem("b", "content://report", "report.pdf", "application/pdf", 256)

    @Test fun cameraThenEditorSurviveTwoPauseResumeCyclesWithoutDoubleDelivery() {
        val session = VoiceAttachmentReturn(REQUEST_VOICE_MESSAGE_CAMERA)
        val events = mutableListOf<String>()
        session.foreground(false)
        session.receive(REQUEST_VOICE_MESSAGE_FILES) { fail("Unrelated file picker") }
        session.receive(REQUEST_VOICE_MESSAGE_CAMERA) {
            events.add("camera")
            session.edit(REQUEST_VOICE_MESSAGE_EDIT, listOf(pdf, photo))
        }
        session.receive(REQUEST_VOICE_MESSAGE_CAMERA) { fail("Duplicate camera callback") }
        assertTrue(events.isEmpty())
        session.foreground(true)
        assertEquals(listOf("camera"), events)
        session.foreground(false)
        session.receive(REQUEST_VOICE_MESSAGE_EDIT) { events.add("editor") }
        assertEquals(listOf("camera"), events)
        session.foreground(true)
        session.foreground(true)
        assertEquals(listOf("camera", "editor"), events)
    }

    @Test fun fileImportFinishingInBackgroundWaitsForResume() {
        val session = VoiceAttachmentReturn(REQUEST_VOICE_MESSAGE_FILES)
        var imports = 0
        var previews = 0
        session.foreground(false)
        session.receive(REQUEST_VOICE_MESSAGE_FILES) { imports++ }
        assertEquals(0, imports)
        session.foreground(true)
        assertEquals(1, imports)
        session.foreground(false)
        session.deliver { previews++ }
        assertEquals(0, previews)
        session.foreground(true)
        assertEquals(1, previews)
    }

    @Test fun disposedSessionDoesNotReopenEditorOrAdoptLateImports() {
        val session = VoiceAttachmentReturn(REQUEST_VOICE_MESSAGE_CAMERA)
        session.foreground(false)
        session.receive(REQUEST_VOICE_MESSAGE_CAMERA) { fail("Disposed call") }
        session.cancel()
        session.foreground(true)
        session.deliver { fail("Stale import") }
        assertNotEquals(session.id, VoiceAttachmentReturn(REQUEST_VOICE_MESSAGE_CAMERA).id)
    }

    @Test fun editorPreservesOriginalQualityAndRejectsUnrelatedSourcesOrDuplicates() {
        val session = VoiceAttachmentReturn(REQUEST_VOICE_MESSAGE_EDIT)
        session.edit(REQUEST_VOICE_MESSAGE_EDIT, listOf(photo, pdf))
        val cropped = photo.cropped("content://crop", "crop.jpg", 42, "image/jpeg").copy(sendOriginal = true)
        val edited = ComposerAttachmentItem.decode(ComposerAttachmentItem.encode(listOf(pdf, cropped)))
        assertTrue(session.accepts(edited))
        assertEquals(listOf(pdf, cropped), edited)
        assertTrue(session.accepts(listOf(pdf)))
        assertTrue(session.accepts(emptyList()))
        assertFalse(session.accepts(listOf(cropped, photo)))
        assertFalse(session.accepts(listOf(pdf.copy(uri = photo.uri))))
        assertFalse(session.accepts(listOf(cropped.copy(id = "other"))))
    }
}

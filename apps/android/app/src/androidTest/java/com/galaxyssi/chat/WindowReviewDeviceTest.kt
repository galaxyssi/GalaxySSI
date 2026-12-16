package com.galaxyssi.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The review state machine with synthetic frames, no live Desktop or model. */
class WindowReviewDeviceTest {
    private val calls = mutableListOf<String>()
    private val decisions = mutableListOf<Int>()
    private var shared: DesktopControlScreenshot? = null
    private val token = "a".repeat(64)

    private fun frame(after: Boolean): JSONObject {
        val bmp = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(if (after) Color.BLUE else Color.RED)
        val buffer = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, buffer)
        bmp.recycle()
        return JSONObject().put("width", 96).put("height", 64).put("image_mime", "image/jpeg")
            .put("image_base64", Base64.getEncoder().encodeToString(buffer.toByteArray()))
    }

    private fun runReview(op: String, reject: Int = 0, swap: Boolean = false) =
        AgentWindowReview.review(op, { stage, window, revision ->
            calls.add(stage)
            assertEquals(if (stage == "identify") "" else token, window)
            assertEquals(if (stage.startsWith("scroll")) "before" else "", revision)
            JSONObject().put("window", if (swap && stage == "preview") "b".repeat(64) else token)
                .put("stage", stage).put("title", "Synthetic")
                .put("screenshot", frame(stage.startsWith("scroll")))
                .put("frame_changed", true).put("revision", "before")
        }, { title, prompt, _, image ->
            assertEquals("Synthetic", title)
            assertEquals(prompt == R.string.window_preview, image == null)
            decisions.add(prompt)
            prompt != reject
        }) { shared = it }

    @Test fun denyPreviewPreventsCapture() {
        assertFalse(runReview("inspect", R.string.window_preview).isSuccess)
        assertEquals(listOf("identify"), calls)
        assertNull(shared)
    }

    @Test fun denyScrollPreventsInputAndSharing() {
        assertFalse(runReview("scroll_down", R.string.window_down).isSuccess)
        assertEquals(listOf("identify", "preview"), calls)
        assertNull(shared)
    }

    @Test fun scrollWithoutDisclosingPixels() {
        val result = runReview("scroll_up", R.string.window_share)
        assertTrue(result.isSuccess)
        assertEquals(false, result.output["image_shared"])
        assertEquals(true, result.output["scroll_dispatched"])
        assertEquals(listOf("identify", "preview", "scroll_up"), calls)
        assertNull(shared)
    }

    @Test fun shareOnlyPostScrollFrame() {
        val result = runReview("scroll_down")
        assertTrue(result.isSuccess)
        assertEquals(listOf(R.string.window_preview, R.string.window_down, R.string.window_share), decisions)
        val data = requireNotNull(shared).jpegBytes
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size)
        assertTrue(Color.blue(bitmap.getPixel(0, 0)) > 240)
        bitmap.recycle()
    }

    @Test fun rejectWindowSubstitution() {
        assertTrue(runCatching { runReview("scroll_up", swap = true) }.isFailure)
        assertEquals(listOf("identify", "preview"), calls)
        assertNull(shared)
    }

    @Test fun voiceScopeAndReadOnlyPreview() {
        val tool = AgentDesktopRemoteNativeTools.WINDOW_REVIEW
        assertTrue(VoiceTaskRoute("pc", "route", "desktop", "contact").allowsTool(tool))
        assertFalse(VoiceTaskRoute("pc", "route", "phone", "contact").allowsTool(tool))
        assertTrue(runReview("inspect").isSuccess)
        assertEquals(listOf("identify", "preview"), calls)
        assertNotNull(shared)
    }
}

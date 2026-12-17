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

    @Test fun activationAndSharingAreTwoSeparateDecisions() {
        val choice = AgentWindowReview.Choice(token, "Taobao - Orders", false)
        fun run(reject: Int) = AgentWindowReview.review("inspect", { stage, handle, _ ->
            calls.add(stage)
            assertEquals(token, handle)
            JSONObject().put("stage", stage).put("window", handle).put("screenshot", frame(false))
        }, { title, prompt, _, image ->
            assertEquals(choice.title, title)
            assertEquals(prompt == R.string.window_share, image != null)
            decisions.add(prompt)
            prompt != reject
        }, choice) { shared = it }
        assertFalse(run(R.string.window_switch_preview).isSuccess)
        assertTrue(calls.isEmpty())
        assertFalse(run(R.string.window_share).isSuccess)
        assertEquals(listOf("open_preview"), calls)
        assertNull(shared)
        val result = run(0)
        assertTrue(result.isSuccess)
        assertFalse(result.output.toString().contains("Taobao"))
        assertNotNull(shared)
    }

    @Test fun tabSelectionNeverUsesTheGenericWindowSwitchOrAnImplicitShare() {
        val row = JSONObject().put("window", token).put("browser", "msedge")
            .put("title", "Taobao orders").put("foreground", false)
        val payload = JSONObject().put("stage", "locate_tabs").put("choices", org.json.JSONArray().put(row))
        val choice = AgentWindowReview.parseChoices(payload).single()
        assertEquals("Edge · Taobao orders", choice.label)
        fun run(reject: Int) = AgentWindowReview.review("inspect", { stage, handle, _ ->
            calls.add(stage)
            assertEquals(token, handle)
            JSONObject().put("stage", stage).put("window", handle).put("screenshot", frame(false))
        }, { _, prompt, _, image ->
            assertEquals(prompt == R.string.window_share, image != null)
            decisions.add(prompt)
            prompt != reject
        }, choice) { shared = it }
        assertFalse(run(R.string.window_tab_preview).isSuccess)
        assertTrue(calls.isEmpty())
        assertFalse(run(R.string.window_share).isSuccess)
        assertEquals(listOf("open_tab"), calls)
        assertNull(shared)
        assertTrue(run(0).isSuccess)
        assertNotNull(shared)
        assertFalse(R.string.window_switch_preview in decisions)
        row.put("foreground", true)
        assertTrue(runCatching { AgentWindowReview.parseChoices(payload) }.isFailure)
        row.put("foreground", false).put("browser", "unknown")
        assertTrue(runCatching { AgentWindowReview.parseChoices(payload) }.isFailure)
    }

    private fun namedFrame(stage: String, handle: String, source: String?): JSONObject {
        val shot = frame(false)
        val digest = GalaxySSIMqttWireChunking.sha256(Base64.getDecoder().decode(shot.getString("image_base64")))
        return JSONObject().put("stage", stage).put("window", handle).put("screenshot", shot)
            .put("checked_source_v1", source).put("revision", digest)
    }

    @Test fun rejectingMismatchedFinalFramesPrecedesOcrAndShareEvenWithoutAScrollHandle() {
        val choice = AgentWindowReview.Choice(token, "Orders", true)
        var scanned = false
        for (digest in listOf(null, "f".repeat(64))) {
            val attempt = runCatching {
                AgentWindowReview.review("inspect", { stage, handle, _ ->
                    namedFrame(stage, handle, "taobao").put("revision", digest)
                }, { _, prompt, _, _ ->
                    decisions.add(prompt)
                    true
                }, choice, requiredSource = "taobao", screen = { scanned = true }) { shared = it }
            }
            assertTrue(attempt.isFailure)
            assertNull(shared)
            assertFalse(scanned)
            assertFalse(R.string.window_share in decisions)
        }
    }

    @Test fun sourceMustBeProvenBeforeThePhoneCanOfferToShare() {
        val choice = AgentWindowReview.Choice(token, "Orders", true)
        fun inspect(source: String?) = AgentWindowReview.review("inspect", { stage, handle, _ ->
            namedFrame(stage, handle, source)
        }, { _, prompt, _, _ ->
            decisions.add(prompt)
            true
        }, choice, requiredSource = "taobao") { shared = it }
        for (source in listOf(null, "wechat", "Taobao")) {
            assertTrue(runCatching { inspect(source) }.isFailure)
            assertNull(shared)
            assertFalse(R.string.window_share in decisions)
        }
        assertEquals("taobao", inspect("taobao").output["checked_source_v1"])
        assertNotNull(shared)
    }

    @Test fun localLoginGateRunsBeforeSharingOrScrollingEvenIfTheSourceMatches() {
        val choice = AgentWindowReview.Choice(token, "Orders", true)
        val failure = runCatching {
            AgentWindowReview.review("scroll_down", { stage, handle, _ ->
                calls.add(stage)
                namedFrame(stage, handle, "taobao")
            }, { _, prompt, _, _ ->
                decisions.add(prompt)
                true
            }, choice, requiredSource = "taobao", screen = { error("Login required") }) { shared = it }
        }
        assertEquals("Login required", failure.exceptionOrNull()?.message)
        assertEquals(listOf("open_preview"), calls)
        assertEquals(listOf(R.string.window_preview), decisions)
        assertNull(shared)
    }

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

    @Test fun continuationUsesTheSharedFrameForOneScrollAndDoesNotLocateAgain() {
        val image = requireNotNull(DesktopRemoteControl.screenshotFrom(frame(false)))
        val previous = VoiceWindowFrames.Frame(token, GalaxySSIMqttWireChunking.sha256(image.jpegBytes),
            image, Long.MAX_VALUE)
        val following = "b".repeat(64)
        val after = frame(true)
        val digest = GalaxySSIMqttWireChunking.sha256(requireNotNull(DesktopRemoteControl.screenshotFrom(after)).jpegBytes)
        var saved = false
        fun scroll(reject: Int) = AgentWindowReview.review("scroll_down", { stage, handle, revision ->
            assertEquals("scroll_down", stage)
            calls.add(stage)
            assertEquals(token, handle)
            assertEquals(previous.revision, revision)
            JSONObject().put("stage", stage).put("window", token).put("revision", digest)
                .put("next_window", following).put("frame_changed", true).put("screenshot", after)
        }, { _, prompt, _, shown ->
            if (prompt == R.string.window_down) assertSame(image, shown) else assertEquals(R.string.window_share, prompt)
            prompt != reject
        }, prior = previous, remember = { handle, hash, shown ->
            assertEquals(following, handle)
            assertEquals(digest, hash)
            assertSame(shared, shown)
            saved = true
            true
        }) { shared = it }
        assertFalse(scroll(R.string.window_down).isSuccess)
        assertTrue(calls.isEmpty())
        assertEquals(false, scroll(R.string.window_share).output["scroll_available"])
        assertFalse(saved)
        assertNull(shared)
        val result = scroll(0)
        assertEquals(true, result.output["scroll_available"])
        assertTrue(saved)
        assertEquals(2, calls.size)
        for (secret in listOf(token, following, digest)) assertFalse(result.output.toString().contains(secret))
    }

    @Test fun voiceScopeAndReadOnlyPreview() {
        val tool = AgentDesktopRemoteNativeTools.WINDOW_REVIEW
        assertFalse(VoiceTaskRoute("pc", "route", "desktop", "contact").allowsTool(tool))
        assertFalse(VoiceTaskRoute("pc", "route", "phone", "contact").allowsTool(tool))
        assertTrue(runReview("inspect").isSuccess)
        assertEquals(listOf("identify", "preview"), calls)
        assertNotNull(shared)
    }
}

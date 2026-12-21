package com.galaxyssi.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class DesktopRemoteFrameInteropTest {
    @Test fun desktopFramesReachAndroidAfterColdStart() {
        val python = System.getenv("GALAXYSSI_LINK_TEST_PYTHON")
        val root = System.getenv("GALAXYSSI_LINK_TEST_BACKEND")
        assumeTrue(!python.isNullOrBlank() && !root.isNullOrBlank())
        val proc = ProcessBuilder(python, "-E", "-s", "-B", "-m", "tests.remote_frame_fixture")
            .directory(File(root!!)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val reader = proc.inputStream.bufferedReader()
            val key = DesktopControlReceiptProtocol.digest("desktop-test-public-key".toByteArray())
            val fingerprint = "a".repeat(64)
            val verifier = AgentReputationSignatureVerifier { _, _, bytes, signature ->
                DesktopControlReceiptProtocol.digest("desktop-test-signing-key".toByteArray() + bytes) == signature
            }
            for (rate in listOf(30, 3, 0)) {
                val pair = JSONObject(requireNotNull(reader.readLine()))
                val request = pair.getJSONObject("request")
                val pending = DesktopControlReceiptProtocol.pendingRequest(
                    request, "client-route-1", fingerprint, "galaxyssi:" + "a".repeat(16), "desktop_test"
                )
                val receipt = requireNotNull(GalaxySSILinkProtocol.unwrapEnvelope(pair.getJSONObject("reply")))
                if (rate > 0) {
                    val stream = DesktopScreenshotStream(rate, pending.desktopSessionId)
                    val now = request.getLong("sent_at")
                    assertTrue(stream.offer(pending, now))
                    assertEquals(pending, stream.lookup(receipt.getString("action_id"), now + 8_900))
                }
                fun verified() = DesktopControlReceiptProtocol.verify(
                    receipt, "desktop_test", key, fingerprint, pending, verifier
                )
                assertTrue(verified())
                val screenshot = receipt.getJSONObject("output").getJSONObject("screenshot")
                val image = requireNotNull(DesktopRemoteControl.screenshotFrom(screenshot))
                assertTrue(image.jpegBytes.size in 4..DESKTOP_SCREENSHOT_BYTE_LIMIT)
                assertEquals(0xff, image.jpegBytes[0].toInt() and 255)
                assertEquals(0xd8, image.jpegBytes[1].toInt() and 255)
                assertTrue(image.width > 0 && image.height > 0)
                assertEquals(3840, image.originalWidth)
                assertEquals(2160, image.originalHeight)
                screenshot.put("image_base64", "AAAA")
                assertFalse(verified())
            }
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue())
        } finally {
            proc.destroyForcibly()
        }
    }
}

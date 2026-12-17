package com.galaxyssi.chat

import android.content.Intent
import android.media.AudioManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class VoiceResultSpeechDeviceTest {
    @Test fun offlineResultsAreReadOnceInOrderAndReplayDoesNotSubmitAnything() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val host = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val audio = host.getSystemService(AudioManager::class.java)
        val levels = listOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_ALARM, AudioManager.STREAM_VOICE_CALL)
        val before = levels.map { audio.getStreamVolume(it) }
        val signals = LinkedBlockingQueue<String>()
        val fetched = AtomicInteger()
        lateinit var dialog: MeetingCaptionsDialog
        lateinit var web: WebView
        lateinit var speech: VoiceResultSpeech
        val document = host.resources.openRawResource(R.raw.codex_realtime).bufferedReader().use { it.readText() }
            .replace("startVoice().catch(fail);", """
                prepareEchoCancellation().then(() => {
                    playback.disconnect(context.destination);
                    send("ready");
                }).catch(() => send("failed"));
            """.trimIndent())
        try {
            inst.runOnMainSync {
                dialog = MeetingCaptionsDialog(host, { dialog.connecting(); dialog.connected() }, {}, {}, null) {}
                dialog.open(MeetingScene.CHAT)
                web = WebView(host)
                speech = VoiceResultSpeech(host, dialog, web) { true }
                web.settings.javaScriptEnabled = true
                web.settings.mediaPlaybackRequiresUserGesture = false
                web.webViewClient = object : CodexVoicePage() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        if (request.isForMainFrame && request.url.toString() == URL)
                            return WebResourceResponse("text/html", "UTF-8", document.byteInputStream())
                        return super.shouldInterceptRequest(view, request)
                    }
                    override fun readoutBytes(id: String): ByteArray? {
                        if (speech.take("not-the-request") != null) signals.offer("wrong-id")
                        val bytes = speech.take(id) ?: return null
                        if (speech.take(id) != null) signals.offer("duplicate")
                        fetched.incrementAndGet()
                        return bytes
                    }
                }
                web.addJavascriptInterface(object {
                    @JavascriptInterface fun event(name: String, value: String) {
                        host.handler.post {
                            if (name.startsWith("readout_")) speech.event(value, name)
                            signals.offer(name)
                        }
                    }
                }, "GalaxyVoice")
                dialog.attachPeer(web)
                web.loadUrl(CodexVoicePage.URL)
            }
            assertEquals("ready", signals.poll(10, TimeUnit.SECONDS))
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertTrue(speech.offer("one", "测试一。"))
                assertFalse(speech.offer("one", "测试一。"))
                assertTrue(speech.offer("two", "测试二。"))
            }
            repeat(2) { assertEquals("readout_done", signals.poll(25, TimeUnit.SECONDS)) }
            inst.runOnMainSync { assertTrue(speech.offer("one", "测试一。", replay = true)) }
            assertEquals("readout_done", signals.poll(25, TimeUnit.SECONDS))
            assertEquals(3, fetched.get())
            assertEquals(before, levels.map { audio.getStreamVolume(it) })
        } finally {
            inst.runOnMainSync {
                speech.close()
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.destroy()
                dialog.dismiss()
                host.finish()
            }
        }
    }
}

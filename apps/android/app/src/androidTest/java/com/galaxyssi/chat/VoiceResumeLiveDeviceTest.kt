package com.galaxyssi.chat

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in paired test. Only synthetic WAVs; no microphone grant, task handler or speaker output. */
class VoiceResumeLiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext

    private fun report(phase: String) = inst.sendStatus(2, Bundle().apply { putString("phase", phase) })

    @Test fun reconnectKnowsSpokenCode(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("live_voice_resume") == "true")
        check(Build.MODEL == args.getString("expected_model"))
        val token = UUID.fromString(args.getString("fixture_id")).toString()
        val files = (1..2).map { File(app.externalCacheDir, "voice-$token-$it.wav") }
        val expected = requireNotNull(args.getString("expected_phrase")).lowercase()
        require(expected.matches(Regex("[a-z]{3,12} [a-z]{3,12}")))
        val store = AgentTranscriptStore(app, "voice-resume-" + UUID.randomUUID())
        val chat = store.createConversation("Synthetic resume proof")
        try {
            GalaxySSIMqttClient.connect(app)
            withTimeout(45000) { while (!GalaxySSIMqttClient.isRequestReplyReady()) delay(150) }
            val first = MeetingAgentJournal(store, chat.id, "Synthetic resume proof") {}
            val target = call(first, files.first(), null, null)
            check(withContext(Dispatchers.Main) { first.flush() })
            val history = requireNotNull(VoiceConversationHistory.snapshot(store, chat.id))
            check((0 until history.length()).any {
                val item = history.getJSONObject(it)
                item.getString("role") == "user" && expected in item.getString("text").lowercase()
            }) { "First utterance missing from persisted user dialogue" }
            report("saved-" + history.length())
            delay(1800)
            val second = MeetingAgentJournal(store, chat.id, "Synthetic resume proof") {}
            call(second, files.last(), history, target)
            val lines = second.transcript.lines
            check(lines.any { it.speaker == "You" } && lines.none {
                it.speaker == "You" && expected in it.original.lowercase()
            }) { "Second question must not contain the answer" }
            check(lines.any { it.speaker == "GalaxySSI" && expected in it.original.lowercase() }) {
                "The second call did not recall the synthetic phrase"
            }
            report("independent-call-recalled")
            withContext(Dispatchers.Main) { second.flush() }
        } finally {
            store.deleteConversation(chat.id)
        }
    }

    private class Bridge(val events: Channel<Pair<String, String>>) {
        @JavascriptInterface fun event(name: String, value: String) {
            if (name in listOf("offer", "connected", "input", "output", "failed"))
                events.trySend(name to value)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun call(journal: MeetingAgentJournal, file: File, history: JSONArray?,
                             pinned: String?): String {
        require(file.length() in 1000L..1000000L)
        val audio = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        val events = Channel<Pair<String, String>>(Channel.UNLIMITED)
        val link = withTimeout(25000) {
            var found: CodexVoiceLink? = null
            while (found == null) {
                val links = CodexVoiceLink.candidates(app, journal.conversationId) {
                    events.trySend("link" to it.toString())
                }
                check(links.size <= 1) { "Ambiguous paired computer" }
                found = links.singleOrNull()
                if (found == null) delay(500)
            }
            found
        }
        val target = link.desktop + ":" + link.fingerprint + ":" + link.route
        check(pinned == null || pinned == target)
        val original = app.resources.openRawResource(R.raw.codex_realtime).bufferedReader().use { it.readText() }
        val start = "startVoice().catch(fail);"
        check(start in original)
        val html = original.replace(start, """
            let sample, fixture;
            capture = async () => {
                fixture = context.createMediaStreamDestination();
                sample = context.createBufferSource();
                sample.buffer = await context.decodeAudioData(Uint8Array.from(atob("$audio"), c => c.charCodeAt(0)).buffer);
                sample.connect(fixture);
                return fixture.stream;
            };
            $start
        """.trimIndent())
        val host = inst.startActivitySync(Intent(app, ComposerEditingTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val view = withContext(Dispatchers.Main) {
            WebView(host).apply {
                settings.javaScriptEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mediaPlaybackRequiresUserGesture = false
                webViewClient = object : CodexVoicePage() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                        if (request.isForMainFrame && request.url.toString() == CodexVoicePage.URL)
                            WebResourceResponse("text/html", "UTF-8", html.byteInputStream())
                        else super.shouldInterceptRequest(view, request)
                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript("typeof startVoice") { report("script-" + it) }
                    }
                }
                addJavascriptInterface(Bridge(events), "GalaxyVoice")
                host.setContentView(this)
                host.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                loadUrl(CodexVoicePage.URL)
            }
        }
        var connected = false
        var heard = false
        var lastBeat = SystemClock.elapsedRealtime()
        try {
            withTimeout(65000) {
                while (true) {
                    val next = withTimeoutOrNull(3000) { events.receive() }
                    if (next == null && !connected) withContext(Dispatchers.Main) {
                        view.evaluateJavascript("JSON.stringify([typeof pc,context?.state,!!mic,!!sender])") {
                            report("negotiating-" + it)
                        }
                    }
                    if (next == null && heard) break
                    if (connected && SystemClock.elapsedRealtime() - lastBeat > 10000) {
                        link.heartbeat()
                        lastBeat = SystemClock.elapsedRealtime()
                    }
                    val (name, value) = next ?: continue
                    when (name) {
                        "offer" -> {
                            report("offer")
                            check(link.offer(value) { history })
                        }
                        "link" -> {
                            val packet = JSONObject(value)
                            when (packet.getString("op")) {
                                "answer" -> {
                                    val n = packet.optInt("history_items_v1", -1)
                                    report("accepted-$n")
                                    check(n == (history?.length() ?: 0))
                                    withContext(Dispatchers.Main) {
                                        view.evaluateJavascript("muteVoice(false,true,0);voiceAnswer(" +
                                            JSONObject.quote(packet.getString("sdp")) + ")", null)
                                    }
                                }
                                "error", "closed", "task_proposal" -> error("Unexpected " +
                                    packet.getString("op") + " " + packet.optString("reason"))
                            }
                        }
                        "connected" -> if (!connected) {
                            connected = true
                            report("connected")
                            withContext(Dispatchers.Main) {
                                view.evaluateJavascript("sample.start(context.currentTime+0.8)", null)
                            }
                        }
                        "input", "output" -> {
                            val data = JSONArray(value)
                            if (name == "output") heard = true
                            withContext(Dispatchers.Main) {
                                val t = journal.transcript
                                if (t.append(data.getString(0), data.optLong(1), data.optLong(2), data.optString(3),
                                        if (name == "input") "You" else "GalaxySSI", data.optBoolean(5)))
                                    journal.changed(t.lines.lastIndex)
                            }
                        }
                        "failed" -> error("Voice transport failed: " + value.take(40))
                    }
                }
            }
        } finally {
            link.close()
            withContext(Dispatchers.Main) {
                view.removeJavascriptInterface("GalaxyVoice")
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                view.destroy()
                host.finish()
                journal.flush()
            }
        }
        return target
    }
}

package com.galaxyssi.chat

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Operator starts and ends a dedicated chat. Never creates a call or sends a request. */
class VoiceEchoTrialDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Test fun measureManualChat() {
        val tag = InstrumentationRegistry.getArguments().getString("manualEchoTrial").orEmpty()
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        assumeTrue(tag.matches(Regex("(speaker|headset)-(quiet|overlap|tail)-(10|[1-9])")))
        val script = inst.context.assets.open("voice-trial.js").bufferedReader().use { it.readText() }
        inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        report("$tag: open a new test chat and start realtime voice")
        val deadline = SystemClock.elapsedRealtime() + 120_000
        var peer: WebView? = null
        while (peer == null && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(350)
            val view = activePeer() ?: continue
            if (evaluate(view, "typeof channel !== 'undefined' && channel?.readyState === 'open'") == "true")
                peer = view
        }
        val web = checkNotNull(peer) { "No connected chat" }
        check(evaluate(web, script) == "true")
        val timeout = SystemClock.elapsedRealtime() + 8_000
        while (evaluate(web, "window.voiceTrial?.ready") != "true") {
            check(SystemClock.elapsedRealtime() < timeout) { "Probe not ready" }
            SystemClock.sleep(100)
        }
        report("$tag: ready, 45 seconds; wait at least 10 seconds after counting")
        SystemClock.sleep(45_000)
        check(activePeer() === web) { "Call no longer visible, trial incomplete" }
        val result = JSONObject(evaluate(web, "window.voiceTrial.stop()"))
        val records = result.getJSONArray("records")
        report("$tag gain " + result.getInt("gain"))
        for (i in 0 until records.length()) {
            val entry = records.getJSONArray(i)
            val event = entry.getString(1)
            check(event.matches(Regex("[a-z_]{1,32}")))
            report("$tag ${entry.getInt(0)} $event")
        }
        report("$tag: end the test call now")
        while (activePeer() === web) SystemClock.sleep(500)
        check(result.getBoolean("live") && result.getBoolean("complete")) { "Trial interrupted or trace overflowed" }
        report("$tag collected")
        // A complete timeline is not a verdict about transcription or model behavior.
    }

    private fun activePeer(): WebView? {
        fun find(view: View): WebView? {
            if (view is WebView && view.url == CodexVoicePage.URL && view.isAttachedToWindow) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) {
                find(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        var peer: WebView? = null
        inst.runOnMainSync { peer = WindowInspector.getGlobalWindowViews().mapNotNull(::find).singleOrNull() }
        return peer
    }

    private fun evaluate(view: WebView, script: String): String {
        val done = CountDownLatch(1)
        var value = ""
        inst.runOnMainSync { view.evaluateJavascript(script) { value = it.orEmpty(); done.countDown() } }
        check(done.await(4, TimeUnit.SECONDS)) { "Voice page unavailable" }
        return value
    }

    private fun report(line: String) {
        inst.sendStatus(2, Bundle().apply { putString("stream", "\n$line\n") })
    }
}

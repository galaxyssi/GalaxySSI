package com.galaxyssi.chat

import android.view.View
import androidx.core.widget.doAfterTextChanged
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteCodexComposerDeviceTest {
    @Test fun onlyDraftContentSwitchesBetweenVoiceAndSend() {
        ActivityScenario.launch(ComposerEditingTestActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                val views = RemoteCodexViews(host)
                val voice = RemoteCodexVoice(host, views, { null }, { emptyList() }, { null }, {})
                val input = RemoteCodexComposer(host, views, voice, views.text("Use", 14))
                host.setContentView(input)
                val dictation = RemoteCodexDictation(host, input, { null }, { voice.inCall }) {
                    fail("A short tap must not submit a transcript")
                }
                input.editor.doAfterTextChanged { input.render(canSend = true) }
                val more = input.findViewById<View>(R.id.agentAttachButton)
                fun only(button: View) {
                    assertEquals(listOf(button), listOf(voice.button, more, input.send).filter { it.visibility == View.VISIBLE })
                }
                assertEquals(host.input.javaClass, input.editor.javaClass)
                assertEquals(host.input.maxLines, input.editor.maxLines)
                assertEquals(host.getString(R.string.remote_codex_hint), input.editor.hint.toString())
                only(voice.button)
                val now = android.os.SystemClock.uptimeMillis()
                for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                    val event = android.view.MotionEvent.obtain(now, now, action, 5f, 5f, 0)
                    try { input.editor.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                assertTrue(input.editor.hasFocus())
                assertEquals(View.GONE, input.findViewById<View>(R.id.agentRecordingCenter).visibility)
                input.editor.hint = "Proposed next action"
                only(voice.button)
                assertFalse(input.send.isEnabled)
                input.editor.setText("First line\nSecond line")
                only(input.send)
                assertTrue(input.send.isEnabled)
                input.requestFocus()
                input.render(canSend = false)
                only(input.send)
                assertFalse(input.send.isEnabled)
                assertEquals("First line\nSecond line", input.editor.text.toString())
                input.editor.setText("  \n ")
                only(voice.button)
                input.editor.text.clear()
                only(voice.button)
                assertFalse(input.send.isEnabled)
                dictation.destroy()
            }
        }
    }
}

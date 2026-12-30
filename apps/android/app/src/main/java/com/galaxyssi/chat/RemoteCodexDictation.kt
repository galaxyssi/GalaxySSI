package com.galaxyssi.chat

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.galaxyssi.chat.ui.AppleHoldToTalkController
import com.galaxyssi.chat.ui.VoiceWaveformView

/** Edits during recognition, even typing and then clearing, require manual submission. */
internal class RemoteCodexRecording(private val target: RemoteVoiceTarget, private val revision: Long) {
    data class Result(val text: String, val send: Boolean)

    fun resolve(current: RemoteVoiceTarget?, currentRevision: Long, draft: String, editing: Boolean, text: String): Result? {
        if (current != target || text.isBlank()) return null
        return Result(AgentVoiceTranscriptPolicy.mergeDraftWithTranscript(draft, text),
            revision == currentRevision && draft.isBlank() && !editing)
    }
}

internal class RemoteCodexDictation(
    private val host: Activity,
    private val root: RemoteCodexComposer,
    private val target: () -> RemoteVoiceTarget?,
    private val inCall: () -> Boolean,
    private val onResult: (RemoteCodexRecording.Result) -> Unit
) {
    private val editor = root.editor
    private var capture: RemoteCodexRecording? = null
    private var revision = 0L
    private var recording: DesktopDraftVoice? = null
    private val hold: AppleHoldToTalkController

    init {
        val waveform = root.findViewById<VoiceWaveformView>(R.id.agentRecordingWaveform)
        waveform.useDenseRecordingStyle()
        waveform.setColors(Color.WHITE, host.getColor(R.color.apple_voice_cancel))
        hold = AppleHoldToTalkController(
            activity = host,
            pressTarget = editor,
            idleContent = root.findViewById(R.id.agentComposerRow),
            recordingGroup = root.findViewById(R.id.agentRecordingCenter),
            instruction = root.findViewById(R.id.agentRecordingInstruction),
            waveform = waveform,
            timer = root.findViewById(R.id.agentRecordingTimer),
            hasPermission = { host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            requestPermission = { host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6386) },
            startRecording = ::start,
            currentAmplitude = { recording?.amplitude() ?: 0 },
            finishRecording = { send ->
                if (!send) capture = null
                recording?.finish(send)
            },
            onRecordingStarted = {
                root.requestFocus()
                host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(editor.windowToken, 0)
            },
            onTap = {
                editor.requestFocus()
                editor.post {
                    if (editor.isShown && editor.hasFocus())
                        host.getSystemService(InputMethodManager::class.java).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
                }
            },
            stableTranscriptColor = Color.WHITE,
            idleInstructionRes = R.string.agent_voice_recording_hint,
            recordingInstructionRes = R.string.agent_voice_recording_hint,
            holdStartDelayMillis = 280L
        )
        editor.doAfterTextChanged { revision++ }
        // Decide once per gesture. A draft restored mid-press must not swallow UP or CANCEL.
        var holding = false
        editor.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                holding = editor.text.isBlank() && !inCall()
            }
            holding && hold.onTouch(view, event)
        }
    }

    private fun notice(id: Int) = Toast.makeText(host, id, Toast.LENGTH_SHORT).show()

    private fun start(): Boolean {
        val current = target()
        if (editor.text.isNotBlank()) return false
        if (current == null || inCall() || CodexVoiceLink.inUse || RealtimeVoiceService.conversation.value != null) {
            notice(if (current == null) R.string.remote_codex_voice_wait else R.string.codex_voice_busy)
            return false
        }
        val voice = recording ?: DesktopDraftVoice(host,
            onBusy = { if (it) notice(R.string.voice_status_transcribing) },
            onTranscript = ::transcript,
            onFailure = {
                capture = null
                hold.release()
                notice(R.string.voice_status_transcription_failed)
            }
        ).also { recording = it }
        if (!voice.start()) {
            notice(R.string.codex_voice_busy)
            return false
        }
        capture = RemoteCodexRecording(current, revision)
        return true
    }

    private fun transcript(text: String) {
        val source = capture ?: return
        capture = null
        if (host.isFinishing || host.isDestroyed || inCall()) return
        source.resolve(target(), revision, editor.text.toString(), editor.hasFocus(), text)?.let(onResult)
    }

    fun cancel() {
        capture = null
        hold.release()
        recording?.cancel()
    }

    fun destroy() {
        cancel()
        recording?.close()
    }
}

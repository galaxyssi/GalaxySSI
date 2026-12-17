package com.galaxyssi.chat

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.galaxyssi.chat.voice.ChineseWakePolicy
import com.galaxyssi.chat.voice.LocalWakeAvailability
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** A single locally recognized utterance. No cloud recognizer, automatic resume or voice actions. */
internal object MeetingDictation {
    fun supported(context: Context) = Build.VERSION.SDK_INT >= 33 && runCatching {
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    }.getOrDefault(false)

    @TargetApi(33)
    suspend fun listen(context: Context, active: () -> Boolean, release: () -> Boolean,
                       listening: () -> Unit): String? {
        if (!active() || !supported(context)) return null
        val audio = context.getSystemService(AudioManager::class.java) ?: return null
        val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            val language = withTimeoutOrNull(4500L) {
                suspendCancellableCoroutine<String?> { result ->
                    local.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            if (!result.isActive) return
                            val installed = ChineseWakePolicy.languageSupport(
                                support.installedOnDeviceLanguages, emptyList(), emptyList())
                            result.resume(installed.languageTag.takeIf {
                                installed.availability == LocalWakeAvailability.READY
                            })
                        }
                        override fun onError(error: Int) { if (result.isActive) result.resume(null) }
                    })
                }
            } ?: return null
            if (!active() || !release()) return null
            // Peer teardown is asynchronous. A disabled WebRTC track alone is not a mic release.
            val idle = withTimeoutOrNull(1800L) {
                do {
                    delay(100)
                    if (!active()) return@withTimeoutOrNull false
                } while (audio.mode != AudioManager.MODE_NORMAL || audio.activeRecordingConfigurations.isNotEmpty())
                true
            }
            if (idle != true || !active()) return null
            return withTimeoutOrNull(25_000L) {
                suspendCancellableCoroutine<String?> { result ->
                    local.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            if (result.isActive && active()) listening()
                        }
                        override fun onError(error: Int) { if (result.isActive) result.resume(null) }
                        override fun onResults(results: Bundle?) {
                            if (!result.isActive) return
                            val value = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim()
                            result.resume(value?.takeIf { active() && it.isNotBlank() && it.length <= 440 })
                        }
                        override fun onBeginningOfSpeech() = Unit
                        override fun onRmsChanged(rmsdB: Float) = Unit
                        override fun onBufferReceived(buffer: ByteArray?) = Unit
                        override fun onEndOfSpeech() = Unit
                        override fun onPartialResults(partialResults: Bundle?) = Unit
                        override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    })
                    local.startListening(intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language))
                }
            }
        } finally {
            runCatching { local.cancel() }
            local.destroy()
        }
    }
}

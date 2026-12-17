package com.galaxyssi.chat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Acoustic pickup only. The dialer owns the audio mode, speaker and mute switch. */
internal object PhoneMeetingAudio {
    enum class Input { WAITING, SIGNAL, SILENCED, RESTORING }

    // The level is an indicator, not a voice detector or a gate on quiet syllables.
    class Meter {
        private var lastSignal: Long? = null

        fun update(frame: ByteArray, silenced: Boolean, now: Long): Input {
            if (silenced) {
                lastSignal = null
                return Input.SILENCED
            }
            for (i in frame.indices step 2) {
                val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
                if (sample !in -63..63) {
                    lastSignal = now
                    break
                }
            }
            return if (lastSignal?.let { now - it < 2000 } == true) Input.SIGNAL else Input.WAITING
        }
    }

    private const val RATE = 16000
    private const val FRAME_BYTES = RATE * 2 / 25 // 40 ms, mono PCM16

    @SuppressLint("MissingPermission")
    suspend fun stream(context: Context, deliver: (String?, Input) -> Unit) = withContext(Dispatchers.IO) {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val audio = context.getSystemService(AudioManager::class.java)
        val raw = audio?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (raw) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val channel = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, pcm)
        check(minimum > 0)
        val recorder = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(AudioFormat.Builder().setChannelMask(channel).setEncoding(pcm).setSampleRate(RATE).build())
            .setBufferSizeInBytes(maxOf(minimum, FRAME_BYTES * 4)).build()
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val frame = ByteArray(FRAME_BYTES)
            val meter = Meter()
            var offset = 0
            var lastRead = SystemClock.elapsedRealtime()
            while (currentCoroutineContext().isActive) {
                val count = recorder.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0)
                if (count == 0) {
                    check(SystemClock.elapsedRealtime() - lastRead < 3000)
                    delay(10)
                    continue
                }
                lastRead = SystemClock.elapsedRealtime()
                offset += count
                if (offset < frame.size) continue
                offset = 0
                val silenced = Build.VERSION.SDK_INT >= 29 && recorder.activeRecordingConfiguration?.isClientSilenced == true
                val signal = meter.update(frame, silenced, lastRead)
                val data = if (silenced) null else Base64.encodeToString(frame, Base64.NO_WRAP)
                withContext(Dispatchers.Main.immediate) { deliver(data, signal) }
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }
}

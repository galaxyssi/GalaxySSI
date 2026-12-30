package com.galaxyssi.chat

import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.ViewTreeObserver
import android.webkit.WebView
import android.widget.Toast
import com.galaxyssi.chat.voice.modelstream.SpeechTextNormalizer
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface VoiceTaskReadout {
    fun offer(token: String, body: String, replay: Boolean = false, review: VoiceTurnQuestion? = null,
              stillAllowed: () -> Boolean = { true }): Boolean
    fun codexReply(token: String, body: String, replay: Boolean = false) = offer(token, body, replay)
    fun stopReply(token: String): Boolean = false
    fun releaseReview(review: VoiceTurnQuestion)
    fun supersedeTimer(key: String) = Unit
}

/** One call, one playback path. Only Codex replies use Xiaoxiao; prompts stay offline. */
internal class VoiceResultSpeech(
    private val host: MainActivity,
    private val meeting: MeetingCaptionsDialog,
    private val peer: WebView,
    private val noticeOnly: Boolean = false,
    private val permitted: () -> Boolean
) : VoiceTaskReadout {
    private val offered = mutableSetOf<String>()
    private val pending = VoiceReadoutQueue(meeting::replyPlayback)
    private val audio = AtomicReference<Pair<String, ByteArray>?>()
    private var cancelSynthesis: (() -> Unit)? = null
    private var engine: TextToSpeech? = null
    private var engineEpoch = 0L
    private var ready = false
    private var closed = false
    private var current: String? = null
    private var listening: VoiceTurnQuestion? = null
    private var source: RandomAccessFile? = null
    private val handoffTimeout = Runnable {
        // take() consumes exactly this buffer. Once consumed, the page owns its own decode
        // and playback deadlines; waiting for the user to finish speaking is not a failure.
        val id = current
        val bytes = audio.get()
        if (id != null && bytes?.first == id && audio.compareAndSet(bytes, null)) {
            cancelPlayback(id)
            skipResult("bridge_timeout")
        }
    }
    private val armTimeout = Runnable {
        listening?.let {
            it.abort(VoiceMailReview.Decision.ANSWER_UNAVAILABLE)
            android.util.Log.w("GalaxySSIVoice", "voice_prompt_failed stage=answer_listener")
        }
    }
    private val timeout = Runnable {
        if (current != null) {
            if (pending.currentReply == null) engine?.stop()
            skipResult("synthesis_timeout")
        } else unavailable()
    }
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener {
        if (!it) stop(VoiceMailReview.Decision.NOT_VISIBLE)
    }
    private val root = requireNotNull(meeting.window).decorView

    init { if (!noticeOnly) root.viewTreeObserver.addOnWindowFocusChangeListener(focus) }

    private fun visible() = noticeOnly || meeting.isShowing && root.hasWindowFocus()

    private fun eligible() = !closed && meeting.chat && visible() &&
        !meeting.repliesMuted && meeting.replyGain > 0 && permitted()

    fun announce(notice: SkydiveNotice) {
        if (!noticeOnly || !eligible()) return
        pending.add(listOf(host.getString(notice.stringId)), urgent = true)
        next()
    }

    private fun interruption(): VoiceMailReview.Decision = when {
        closed || !meeting.chat || host.isFinishing || host.isDestroyed -> VoiceMailReview.Decision.CALL_CHANGED
        !visible() -> VoiceMailReview.Decision.NOT_VISIBLE
        meeting.repliesMuted || meeting.replyGain <= 0 -> VoiceMailReview.Decision.OUTPUT_OFF
        meeting.microphoneOff || meeting.restoringMicrophone -> VoiceMailReview.Decision.MIC_OFF
        else -> VoiceMailReview.Decision.UNAVAILABLE
    }

    override fun offer(token: String, body: String, replay: Boolean, review: VoiceTurnQuestion?,
                       stillAllowed: () -> Boolean): Boolean {
        if (noticeOnly || closed || body.isBlank() || !replay && token in offered) return false
        if (!eligible() || !stillAllowed()) {
            if (replay) Toast.makeText(host, R.string.voice_readout_unavailable, Toast.LENGTH_SHORT).show()
            return false
        }
        val text = AgentObservationRedaction.redact(spokenText(body, host.getString(R.string.voice_result_link)))
        if (text.isBlank()) return false
        val parts = segments(text)
        if (parts.isEmpty()) return false
        offered.add(token)
        review?.timing?.mark(VoiceMailReview.Stage.QUEUED)
        pending.add(parts, review, urgent = token.startsWith("timer-finished:"),
            automaticKey = token.takeUnless { replay }, stillAllowed = stillAllowed)
        next()
        return true
    }

    override fun codexReply(token: String, body: String, replay: Boolean): Boolean {
        if (noticeOnly || closed || body.isBlank()) return false
        if (!eligible()) {
            pending.skipAutomatic(token)
            if (replay) Toast.makeText(host, R.string.voice_readout_unavailable, Toast.LENGTH_SHORT).show()
            return false
        }
        val text = codexText(AgentObservationRedaction.redact(body), host.getString(R.string.voice_result_link))
        if (!pending.addReply(token, segments(text), replay)) return false
        next()
        return true
    }

    override fun stopReply(token: String): Boolean {
        if (pending.removeWaitingReply(token)) return true
        if (pending.currentReply != token) return false
        current?.let(::cancelPlayback)
        skipResult("superseded")
        return true
    }

    private fun startOfflineEngine() {
        if (engine == null) {
            val epoch = ++engineEpoch
            host.handler.postDelayed(timeout, 12_000)
            try {
                engine = TextToSpeech(host.applicationContext) { status ->
                    host.handler.post {
                        if (closed || engine == null || engineEpoch != epoch) return@post
                        if (status != TextToSpeech.SUCCESS) return@post unavailable()
                        ready = true
                        engine?.setOnUtteranceProgressListener(listener)
                        next()
                    }
                }
            } catch (_: Exception) {
                unavailable()
            }
        }
    }

    private fun next() {
        if (current != null || pending.empty || listening != null) return
        if (!eligible()) return stop()
        if (!pending.allowed()) return skipResult()
        if (pending.currentReply == null && !ready) return startOfflineEngine()
        host.handler.removeCallbacks(timeout)
        val text = pending.segment()
        val id = UUID.randomUUID().toString().replace("-", "")
        current = id
        host.handler.postDelayed(timeout, 20_000)
        if (pending.currentReply != null) {
            try {
                cancelSynthesis = host.microsoftTts.synthesizeReadout(id, text) { data ->
                    host.handler.post { play(id, data) }
                }
            } catch (_: Exception) {
                skipResult("synthesis_start")
            }
            return
        }
        val tts = engine ?: return unavailable()
        // A long address or English filter must not change the language of a private question.
        val lang = pending.currentReview?.phraseLanguage ?: when (MeetingTranscript.chineseSource(text)) {
            true -> "zh"
            false -> "en"
            null -> host.resources.configuration.locales[0].language
        }
        runCatching {
            val voices = tts.voices.orEmpty().filter { voice ->
                languageMatches(lang, voice.locale.language) && !voice.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()
            }.sortedWith(compareByDescending<android.speech.tts.Voice> { lang == "zh" && it.locale.country == "CN" }
                .thenByDescending { it.quality })
            if (voices.none { candidate ->
                    runCatching { tts.setVoice(candidate) == TextToSpeech.SUCCESS }.getOrDefault(false)
                }) return skipResult("offline_voice_missing", VoiceMailReview.Decision.NO_OFFLINE_VOICE)
            // Keep a read handle, then unlink immediately after the engine takes its write handle.
            val file = File.createTempFile("readout-", ".wav", host.cacheDir)
            try {
                source = RandomAccessFile(file, "r")
                pending.currentReview?.timing?.mark(VoiceMailReview.Stage.SYNTHESIS)
                check(tts.synthesizeToFile(text, Bundle(), file, id) == TextToSpeech.SUCCESS)
            } finally { file.delete() }
        }.onFailure { skipResult("synthesis_start") }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(id: String) = Unit
        override fun onError(id: String) { host.handler.post { if (current == id) skipResult("synthesis") } }
        override fun onDone(id: String) {
            host.handler.post {
                if (id != current) return@post
                val handle = source ?: return@post skipResult()
                source = null
                host.voiceAssistantScope.launch(Dispatchers.Main.immediate) {
                    val bytes = withContext(Dispatchers.IO) {
                        runCatching {
                            handle.use {
                                val length = it.length()
                                check(length in 45L..8_388_608L)
                                ByteArray(length.toInt()).also { data -> it.readFully(data) }
                            }
                        }.getOrNull()
                    }
                    play(id, bytes)
                }
            }
        }
    }

    private fun play(id: String, bytes: ByteArray?) {
        if (current != id) return
        cancelSynthesis = null
        if (!eligible()) return stop()
        if (bytes == null || bytes.size !in 45..8_388_608) return skipResult("audio_data")
        if (!pending.allowed()) return skipResult()
        host.handler.removeCallbacks(timeout)
        pending.currentReview?.timing?.mark(VoiceMailReview.Stage.AUDIO_READY)
        audio.set(id to bytes)
        host.handler.postDelayed(handoffTimeout, 4_000)
        runCatching { peer.evaluateJavascript("readResult('$id')", null) }
            .onFailure { if (id == current) skipResult("bridge") }
    }

    /** WebView resource requests run off the main thread. */
    fun take(id: String): ByteArray? {
        val item = audio.get() ?: return null
        return if (item.first == id && audio.compareAndSet(item, null)) item.second else null
    }

    fun event(id: String, event: String) {
        if (current != id) return
        val timing = pending.currentReview?.timing
        if (event == "readout_yielded" || event == "readout_resumed") {
            timing?.mark(if (event == "readout_yielded") VoiceMailReview.Stage.PEER_WAIT else VoiceMailReview.Stage.RESUMED)
            return
        }
        if (event == "readout_interrupted") timing?.mark(VoiceMailReview.Stage.INTERRUPTED)
        host.handler.removeCallbacks(handoffTimeout)
        current = null
        audio.set(null)
        when (event) {
            "readout_done", "readout_interrupted" -> {
                if (event == "readout_interrupted") pending.currentReview?.abort(VoiceMailReview.Decision.PLAYBACK_FAILED)
                val prompt = pending.finishSegment(completed = event == "readout_done")
                if (prompt != null && eligible() && prompt.played(SystemClock.elapsedRealtime())) {
                    listening = prompt
                    host.handler.postDelayed(armTimeout, VoiceMailReview.ARM_TIMEOUT_MS)
                    runCatching {
                        peer.evaluateJavascript("armMailAnswer('" + prompt.id + "')") { armed ->
                            if (listening === prompt) {
                                host.handler.removeCallbacks(armTimeout)
                                // Completion of playout alone is not acknowledgement of an input listener.
                                when {
                                    armed != "true" -> armTimeout.run()
                                    !eligible() || meeting.microphoneOff || meeting.restoringMicrophone ->
                                        prompt.abort(interruption())
                                    else -> prompt.listenerReady(SystemClock.elapsedRealtime())
                                }
                            }
                        }
                    }.onFailure {
                        host.handler.removeCallbacks(armTimeout)
                        armTimeout.run()
                    }
                    return
                }
                prompt?.abort(if (prompt.expired(SystemClock.elapsedRealtime())) VoiceMailReview.Decision.EXPIRED
                    else interruption())
                next()
            }
            "readout_failed" -> skipResult("playback")
            else -> stop()
        }
    }

    private fun disarm(review: VoiceTurnQuestion) {
        host.handler.removeCallbacks(armTimeout)
        listening = null
        runCatching { peer.evaluateJavascript("armMailAnswer('', '" + review.id + "')", null) }
    }

    private fun cancelPlayback(id: String) {
        runCatching { peer.evaluateJavascript("endResult('interrupted', '$id')", null) }
    }

    override fun supersedeTimer(key: String) {
        if (!pending.removeAutomatic(key)) return
        // A synthesized segment may already be waiting for quiet in the page.
        engine?.stop()
        current?.let(::cancelPlayback)
        skipResult("superseded")
    }

    override fun releaseReview(review: VoiceTurnQuestion) {
        if (listening === review) {
            disarm(review)
            if (!closed) next()
        } else if (current != null && pending.currentReview === review) {
            // Do not cancel a different task's readout when the waiting invocation expires.
            engine?.stop()
            current?.let(::cancelPlayback)
            skipResult()
        }
    }

    private fun skipResult(stage: String = "eligibility",
                           reason: VoiceMailReview.Decision = VoiceMailReview.Decision.PLAYBACK_FAILED) {
        val review = pending.currentReview
        if (review != null && review.result == null)
            android.util.Log.w("GalaxySSIVoice", "voice_prompt_failed stage=" + stage)
        review?.abort(reason)
        if (!eligible()) return stop()
        host.handler.removeCallbacks(handoffTimeout)
        host.handler.removeCallbacks(timeout)
        current = null
        cancelSynthesis?.invoke()
        cancelSynthesis = null
        audio.set(null)
        runCatching { source?.close() }
        source = null
        pending.finishSegment(completed = false)
        if (!noticeOnly && review == null && stage != "superseded")
            Toast.makeText(host, R.string.voice_readout_unavailable, Toast.LENGTH_SHORT).show()
        // A missing voice for one language must not discard unrelated jobs or recursively retry synthesis.
        if (!pending.empty) host.handler.post { if (!closed) next() }
    }

    private fun unavailable() {
        if (pending.currentReview != null)
            android.util.Log.w("GalaxySSIVoice", "voice_prompt_failed stage=engine")
        pending.currentReview?.abort(VoiceMailReview.Decision.PLAYBACK_FAILED)
        val notify = pending.currentReview == null && eligible()
        stop(VoiceMailReview.Decision.PLAYBACK_FAILED)
        ready = false
        engine?.shutdown()
        engine = null
        if (notify && !noticeOnly) Toast.makeText(host, R.string.voice_readout_unavailable, Toast.LENGTH_SHORT).show()
    }

    fun stop(reason: VoiceMailReview.Decision = interruption()) {
        host.handler.removeCallbacks(timeout)
        host.handler.removeCallbacks(handoffTimeout)
        if (!ready && engine != null) {
            // Focus may have been lost during startup. A late callback must not own the next engine.
            engineEpoch++
            engine?.shutdown()
            engine = null
        }
        listening?.let {
            it.abort(reason)
            disarm(it)
        }
        pending.clear(reason)
        cancelSynthesis?.invoke()
        cancelSynthesis = null
        val playing = current
        current = null
        audio.set(null)
        runCatching { source?.close() }
        source = null
        if (playing != null) {
            engine?.stop()
            cancelPlayback(playing)
        }
    }

    fun close() {
        closed = true
        if (!noticeOnly && root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
        stop()
        engine?.shutdown()
        engine = null
    }

    companion object {
        internal fun languageMatches(requested: String, available: String): Boolean =
            requested == available || requested == "zh" && (available == "cmn" || available == "zho") ||
                requested == "en" && available == "eng"

        private val inboxCitation = Regex("""[ \t]?\[(?:[1-9]|10)]\(<https://mail\.google\.com/mail/#all/[A-Za-z0-9_-]{1,96}>\)""")
        private val namedLink = Regex("""\[([^\]\r\n]{1,240})]\(https?://[^\s()]*+(?:\([^\s()]*+\)[^\s()]*+){0,8}\)""",
            RegexOption.IGNORE_CASE)
        private val rawLink = Regex("""<?https?://[^\s<>"，。！？；、）】》]+>?""", RegexOption.IGNORE_CASE)

        // Keep the original Markdown for the transcript, selection and follow-ups. Only TTS gets this copy.
        internal fun spokenText(body: String, linkLabel: String): String {
            val named = namedLink.replace(inboxCitation.replace(body, "")) { it.groupValues[1] }
            return rawLink.replace(named) { match ->
                val punctuation = match.value.takeLastWhile { it in ".,;:!?" }
                linkLabel + punctuation
            }.trim()
        }

        private val symbols = Regex("""[\x60\\/*_#~|<>{}\[\]•·—–－-]+""")
        private val strayAngle = Regex("""<(?!/?[a-zA-Z][^<>\r\n]{0,200}>)""")
        private val tableRule = Regex("""(?m)^\s*\|?[\-: |]{3,}\|?\s*$""")

        internal fun codexText(body: String, linkLabel: String): String {
            val spoken = spokenText(body, linkLabel)
            val clean = tableRule.replace(strayAngle.replace(spoken, " "), " ").replace('|', ' ')
            val normalized = SpeechTextNormalizer.normalize(clean)
            return symbols.replace(normalized, " ").replace(Regex("""\s+"""), " ").trim()
                .takeIf { line -> line.any { it.isLetterOrDigit() } }.orEmpty()
        }

        internal fun segments(text: String): List<String> = buildList {
            var start = 0
            while (start < text.length) {
                var end = minOf(start + 160, text.length)
                if (end < text.length) {
                    val boundary = text.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '\n', ' '), end - 1)
                    if (boundary >= start + 60) end = boundary + 1
                    if (text[end - 1].isHighSurrogate()) end--
                }
                text.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                start = end
            }
        }
    }
}

/** The first segment remains owned by its result until playback acknowledges it. */
internal class VoiceReadoutQueue(private val playback: (String, Boolean) -> Unit = { _, _ -> }) {
    private class Job(val parts: ArrayDeque<String>, val review: VoiceTurnQuestion?, val automaticKey: String?,
                      val urgent: Boolean, val stillAllowed: () -> Boolean, val reply: String? = null)
    private val jobs = ArrayDeque<Job>()
    private val offeredReplies = mutableSetOf<String>()
    private var inFlight = false
    val empty get() = jobs.isEmpty()
    val currentReview get() = jobs.firstOrNull()?.review
    val currentReply get() = jobs.firstOrNull()?.reply

    fun skipAutomatic(token: String) { offeredReplies.add(token) }

    fun addReply(token: String, parts: List<String>, replay: Boolean): Boolean {
        if (parts.isEmpty() || jobs.any { it.reply == token }) return false
        if (!offeredReplies.add(token) && !replay) return false
        jobs.addLast(Job(ArrayDeque(parts), null, null, false, { true }, token))
        playback(token, true)
        return true
    }

    fun removeWaitingReply(token: String): Boolean {
        val index = jobs.indexOfFirst { it.reply == token }
        if (index < 0 || index == 0 && inFlight) return false
        jobs.removeAt(index)
        playback(token, false)
        return true
    }

    fun add(segments: List<String>, review: VoiceTurnQuestion? = null, urgent: Boolean = false, automaticKey: String? = null,
            stillAllowed: () -> Boolean = { true }) {
        if (segments.isEmpty()) return
        val job = Job(ArrayDeque(segments), review, automaticKey, urgent || review != null, stillAllowed)
        if (job.urgent) {
            var index = if (inFlight) 1 else 0
            while (jobs.getOrNull(index)?.urgent == true) index++
            jobs.add(index, job)
            return
        }
        jobs.addLast(job)
    }
    fun allowed() = jobs.firstOrNull()?.stillAllowed?.invoke() == true
    // An in-flight segment remains at the head until its owner cancels playback.
    fun removeAutomatic(key: String): Boolean {
        val index = jobs.indexOfFirst { it.automaticKey == key && it.review == null }
        if (index == 0 && inFlight) return true
        if (index >= 0) jobs.removeAt(index)
        return false
    }
    fun segment(): String {
        inFlight = true
        return jobs.first().parts.first()
    }
    fun finishSegment(completed: Boolean): VoiceTurnQuestion? {
        inFlight = false
        val job = jobs.firstOrNull() ?: return null
        if (completed) job.parts.removeFirst()
        if (completed && job.parts.isNotEmpty()) {
            // Preempt a long answer only at a segment boundary. Keep the entire private question together.
            if (!job.urgent && jobs.getOrNull(1)?.urgent == true) {
                jobs.removeFirst()
                val index = jobs.indexOfFirst { !it.urgent }
                jobs.add(if (index < 0) jobs.size else index, job)
            }
            return null
        }
        jobs.removeFirst()
        job.reply?.let { playback(it, false) }
        if (!completed) job.review?.abort()
        return if (completed) job.review else null
    }
    fun clear(reason: VoiceMailReview.Decision = VoiceMailReview.Decision.UNAVAILABLE) {
        inFlight = false
        jobs.forEach { job ->
            job.reply?.let { playback(it, false) }
            job.review?.abort(reason)
        }
        jobs.clear()
    }
}

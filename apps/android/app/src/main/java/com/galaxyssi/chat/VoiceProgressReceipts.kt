package com.galaxyssi.chat

import java.util.UUID

/** One live spoken question at a time. Scheduled work retains only the IDs, never the reply. */
internal class VoiceCallerReplies(
    private val schedule: (Long, () -> Unit) -> Unit,
    private val clock: () -> Long,
    private val transmit: (String, String) -> Unit
) {
    class Reply(val token: String, val request: String, val text: String?, val start: Long)
    private var pending: Reply? = null

    @Synchronized fun offer(token: String, request: String, text: String?) {
        if (pending?.request == request) return
        pending = Reply(token, request, text, clock())
        for (delay in longArrayOf(0, 900, 2500, 5500)) schedule(delay) {
            if (current(token, request) != null) transmit(token, request)
        }
        schedule(6500) { retire(token, request) }
    }

    @Synchronized fun current(token: String, request: String) = pending?.takeIf {
        it.token == token && it.request == request && clock() - it.start in 0L..6500L
    }

    @Synchronized fun retire(token: String, request: String? = null) {
        if (pending?.token == token && (request == null || pending?.request == request)) pending = null
    }

    @Synchronized fun clear() { pending = null }
}

/** Confined to the voice sender. Never stores a command, user content, approval or attachment. */
internal class VoiceProgressReceipts(
    private val schedule: (Long, () -> Unit) -> Unit,
    private val clock: () -> Long,
    private val transmit: (Notice, String?) -> Unit
) {
    data class Notice(val token: String, val status: String, val local: Boolean = false,
                      val mail: VoiceMailReview.Issue? = null, val directTurn: String? = null)

    private val pending = mutableMapOf<String, Notice>()
    private var closed = false

    fun offer(notice: Notice, resume: Boolean = false) {
        if (closed) return
        if (notice.status !in tracked && !(resume && notice.status in dispositions)) return transmit(notice, null)
        if (pending.values.any { it.token == notice.token && it.status == notice.status }) return
        if (pending.size >= 32) return transmit(notice, null)
        val id = UUID.randomUUID().toString().replace("-", "")
        pending[id] = notice
        send(id, 0, clock(), resume)
    }

    private fun send(id: String, attempt: Int, start: Long, resume: Boolean) {
        val notice = pending[id] ?: return
        val delays = if (resume) resumeDelays else standardDelays
        val maxAge = if (resume) 48_000L else 8_500L
        if (clock() - start !in 0L..maxAge) {
            pending.remove(id)
            return
        }
        transmit(notice, id)
        if (attempt == delays.size) {
            pending.remove(id)
            return
        }
        schedule(delays[attempt]) { send(id, attempt + 1, start, resume) }
    }

    fun acknowledge(id: String, token: String) {
        if (pending[id]?.token == token) pending.remove(id)
    }

    fun close() {
        closed = true
        pending.clear()
    }

    private companion object {
        val tracked = setOf("submitted", "answered", "stopped", "unconfirmed")
        val dispositions = setOf("declined", "scheduled", "routine_saved")
        val standardDelays = longArrayOf(900, 2_000, 4_000)
        val resumeDelays = standardDelays + longArrayOf(8_000, 15_000, 15_000)
    }
}

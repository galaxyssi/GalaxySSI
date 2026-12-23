package com.galaxyssi.chat

import org.json.JSONObject

/** Driven by the voice sender, not by WebView timers or the foreground Activity. */
internal class PhoneMeetingHeartbeat(
    private val receipts: Boolean,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val publish: (Long, Boolean) -> Boolean
) {
    companion object {
        fun isAlternate(payload: JSONObject): Boolean =
            payload.optString("type") == "codex_voice" && payload.optString("op") == "alive" &&
                payload.opt("alternate_v1") == true
    }

    private var running = false
    private var sequence = 0L
    private var confirmed = 0L
    private var misses = 0

    fun start() {
        if (running) return
        running = true
        pulse()
    }

    fun close() { running = false }

    fun acknowledge(seq: Long) {
        if (running && seq in (confirmed + 1)..sequence) confirmed = seq
    }

    private fun pulse() {
        if (!running) return
        val seq = ++sequence
        val sent = publish(seq, misses % 2 == 1)
        // Broker acceptance is not a receipt from the paired Desktop.
        schedule(3_000L) {
            if (running) {
                if (sent && (!receipts || confirmed == seq)) {
                    misses = 0
                    schedule(12_000L, ::pulse)
                } else {
                    misses++
                    pulse()
                }
            }
        }
    }
}

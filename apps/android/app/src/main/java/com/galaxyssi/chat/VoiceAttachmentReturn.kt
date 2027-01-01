package com.galaxyssi.chat

import java.util.UUID

/** One dialog-owned trip through the picker and optional editor. Main thread only. */
internal class VoiceAttachmentReturn(code: Int) {
    val id = UUID.randomUUID().toString()
    var request = code
        private set
    private var active = true
    private var foreground = true
    private var deferred: (() -> Unit)? = null
    private var sources = emptyMap<String, String>()

    // Android may deliver a result between onPause (plaintext cleared) and onResume.
    fun foreground(value: Boolean) {
        foreground = value
        if (!value) return
        val action = deferred
        deferred = null
        action?.invoke()
    }

    fun deliver(action: () -> Unit) {
        if (!active || deferred != null) return
        if (foreground) action() else deferred = action
    }

    fun receive(code: Int, action: () -> Unit) {
        if (code == 0 || code != request) return
        request = 0
        deliver(action)
    }

    fun edit(code: Int, items: List<ComposerAttachmentItem>) {
        request = code
        sources = items.associate { it.id to it.source }
    }

    fun accepts(items: List<ComposerAttachmentItem>) = active &&
        items.distinctBy { it.id }.size == items.size && items.all { sources[it.id] == it.source }

    fun cancel() {
        active = false
        deferred = null
    }
}

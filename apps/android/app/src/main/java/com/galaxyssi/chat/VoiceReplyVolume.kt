package com.galaxyssi.chat

/** Per-player gain. Volume keys inside live chat must never spill over into a system stream. */
internal class VoiceReplyVolume(saved: Int) {
    private val levels = listOf(0, 2, 5, 10, 15, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100)
    var speakerPercent = saved.takeIf { it in levels } ?: 100
        private set
    private var headsetPercent = 100
    var speaker = false
    private var buttonMuted = false
    var gain: Int
        get() = if (speaker) speakerPercent else headsetPercent
        private set(value) {
            if (speaker) speakerPercent = value else headsetPercent = value
        }
    val muted get() = buttonMuted || gain == 0

    fun toggle() {
        buttonMuted = !muted
        if (gain == 0) gain = levels[1]
    }

    fun resetMute() { buttonMuted = false }

    fun step(up: Boolean) {
        if (buttonMuted) {
            if (up) buttonMuted = false
            return
        }
        val next = levels.indexOf(gain) + if (up) 1 else -1
        gain = levels[next.coerceIn(levels.indices)]
    }
}

package com.galaxyssi.chat

/** Short-lived, one-use frames. Neither the image nor the control handle goes into task metadata. */
internal class VoiceWindowFrames {
    data class Scope(val chat: String, val turn: String, val desktop: String, val route: String,
                     val session: String, val query: String?)
    class Frame(val window: String, val revision: String, val image: DesktopControlScreenshot, val expires: Long,
                val captureDay: java.time.LocalDate? = null)

    private val frames = linkedMapOf<Scope, Frame>()

    @Synchronized fun keep(scope: Scope, frame: Frame, now: Long) {
        prune(now)
        if (frame.expires <= now) return
        frames[scope] = frame
        while (frames.size > 8) frames.remove(frames.keys.first())
    }

    @Synchronized fun take(scope: Scope, now: Long): Frame? =
        frames.remove(scope)?.takeIf { it.expires > now }

    // A file lookup and a scroll cannot both consume the same approved view.
    @Synchronized fun takeForLookup(chat: String, turn: String, desktop: String, route: String,
                                    session: String, now: Long): Frame? {
        prune(now)
        val scope = frames.keys.singleOrNull { it.turn == turn } ?: return null
        if (scope.chat != chat || scope.desktop != desktop || scope.route != route || scope.session != session)
            return null
        return frames.remove(scope)
    }

    @Synchronized fun prune(now: Long) {
        frames.entries.removeAll { it.value.expires <= now }
    }

    @Synchronized fun forget(turn: String) {
        frames.keys.removeAll { it.turn == turn }
    }

    @Synchronized fun clear(chat: String? = null) {
        if (chat == null) frames.clear() else frames.keys.removeAll { it.chat == chat }
    }

    companion object {
        const val LIFE_MS = 45_000L
        val shared = VoiceWindowFrames()
    }
}

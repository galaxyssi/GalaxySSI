package com.galaxyssi.chat

import android.content.Context

/** One immutable snapshot of the Desktop files advertised by a canonical voice reply. */
internal class VoiceFileDelivery private constructor(
    private val cards: Map<String, AgentRichBlock>,
    private val verified: Set<String>
) {
    val complete get() = verified.size == cards.size
    val suffix get() = when {
        complete -> "_files_all"
        verified.isEmpty() -> "_files_pending"
        else -> "_files_some"
    }

    fun label(context: Context): String = context.getString(R.string.voice_files_received, verified.size, cards.size)
    fun awaits(uri: String) = uri in cards && uri !in verified

    fun check(verify: (AgentRichBlock) -> Boolean): VoiceFileDelivery {
        val received = cards.filter { (uri, card) -> uri in verified || verify(card) }.keys
        return if (received == verified) this else VoiceFileDelivery(cards, received)
    }

    fun check(context: Context, task: AgentPendingDelivery) = check {
        runCatching { AgentDesktopArtifactStore.verifiedForTask(context, task, it) }.getOrDefault(false)
    }

    companion object {
        fun from(turn: String, files: List<AgentRichBlock>, previous: VoiceFileDelivery? = null): VoiceFileDelivery? {
            if (!VoiceTaskRoute.isDirect(turn)) return null
            val cards = files.filter { it.type in CONTEXT_ARTIFACT_TYPES }
                .associateBy(AgentDesktopArtifactStore::sourceUri).minus("")
            if (cards.isEmpty()) return null
            if (cards == previous?.cards) return previous
            val verified = previous?.verified.orEmpty().filterTo(mutableSetOf()) { cards[it] == previous?.cards?.get(it) }
            return VoiceFileDelivery(cards, verified)
        }
    }
}

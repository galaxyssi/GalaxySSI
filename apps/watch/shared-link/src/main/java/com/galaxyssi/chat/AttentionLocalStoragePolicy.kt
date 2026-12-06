package com.galaxyssi.chat

/** Wear has no public discovery database; every row must remain encrypted. */
internal object AttentionLocalStoragePolicy {
    const val PREFIX = "galaxyssi:attention-local:v1:"
    @Suppress("UNUSED_PARAMETER")
    fun allows(database: String, key: String, value: String): Boolean = false
}

package com.galaxyssi.chat

/** Single-owner queue. Only chunks may be overtaken, never an earlier manifest or command. */
internal class MqttSendQueue<T> {
    private data class Entry<T>(val value: T, val chunk: Boolean)
    private val incoming = ArrayDeque<Entry<T>>()
    private val waitingChunks = ArrayDeque<T>()
    private var bypasses = 0

    val size: Int get() = incoming.size + waitingChunks.size

    fun add(value: T, chunk: Boolean) {
        incoming.addLast(Entry(value, chunk))
    }

    fun removeFirst(): T {
        while (incoming.firstOrNull()?.chunk == true) {
            waitingChunks.addLast(incoming.removeFirst().value)
        }
        if (waitingChunks.isNotEmpty()) {
            // Give a waiting transfer one turn in a four-message retry batch.
            if (incoming.isEmpty() || bypasses >= 3) {
                bypasses = 0
                return waitingChunks.removeFirst()
            }
            bypasses++
        }
        return incoming.removeFirst().value
    }
}

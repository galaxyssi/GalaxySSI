package com.galaxyssi.chat

/** UI only. No file contents, endpoint addresses or clocks from the other device. */
internal object AgentUploadMeter {
    data class Snapshot(val route: String, val percent: Int, val bytesPerSecond: Long, val retries: Int,
                        val done: Boolean, val failed: Boolean, val waiting: Boolean = false,
                        val retrying: Boolean = false, val refreshInMs: Long = 0)
    private class Part(val index: Int, val length: Int) {
        var request = ""
        var acknowledged = 0
    }
    private class Upload(val key: AgentFileKey, val size: Long, val stride: Int) {
        val started = now()
        var progressed = started
        var finished: Long? = null
        var failed = false
        var route = ""
        val routes = linkedSetOf<String>()
        var retries = 0
        var retryStarted: Long? = null
        val parts = mutableMapOf<String, Part>()
        fun changed() = AgentFileReceipt.notifyRow(key.chat, key.turn)
    }
    private val uploads = linkedMapOf<String, Upload>()
    private fun now() = System.nanoTime() / 1_000_000L

    @Synchronized fun start(file: AgentPreparedOutboundAttachment) {
        val key = AgentFileKey(file.scope.conversationId, file.scope.turnId, file.attachmentId)
        uploads[file.transferId] = Upload(key, file.sizeBytes, file.chunkSizeBytes)
        if (uploads.size > 64) uploads.remove(uploads.keys.first())
        uploads[file.transferId]?.changed()
    }

    @Synchronized fun bind(id: String, index: Int, messageId: String, wire: String) {
        val upload = uploads[id] ?: return
        if (index < 0 || index * upload.stride.toLong() >= upload.size || upload.finished != null) return
        val bytes = wire.toByteArray()
        val key = if (bytes.size <= MqttWireSizingPolicy.DIRECT_BYTES) messageId else MqttChunkManifest.hash(bytes)
        upload.parts[key] = Part(index, bytes.size)
    }

    @Synchronized fun path(hash: String, request: String, broker: String) {
        val upload = uploads.values.firstOrNull { it.finished == null && hash in it.parts } ?: return
        val part = upload.parts.getValue(hash)
        val route = if (broker == "tail") "Tailscale" else "MQTT"
        if (part.request == request && upload.route == route) return
        if (part.request.isNotEmpty() && part.request != request) {
            upload.retries++
            upload.retryStarted = now()
        }
        part.request = request
        upload.route = route
        upload.routes.add(route)
        upload.failed = false
        upload.changed()
    }

    @Synchronized fun receipt(state: MqttChunkReceipts.State) {
        val hash = state.query.transfer
        val upload = uploads.values.firstOrNull { it.finished == null && hash in it.parts } ?: return
        val part = upload.parts.getValue(hash)
        val stride = MqttWireSizingPolicy.CHUNK_BYTES
        if ((part.length + stride - 1) / stride != state.query.count) return
        val acknowledged = (0 until state.query.count).sumOf { i ->
            if (state.bitmap[i / 8].toInt() and (1 shl (i % 8)) == 0) 0 else minOf(stride, part.length - i * stride)
        }
        if (acknowledged > part.acknowledged) {
            part.acknowledged = acknowledged
            upload.progressed = now()
            upload.retryStarted = null
        }
        upload.changed()
    }

    @Synchronized fun stored(id: String) {
        val upload = uploads[id] ?: return
        upload.failed = false
        if (upload.finished == null) upload.finished = now()
        upload.changed()
    }

    @Synchronized fun failed(id: String) {
        val upload = uploads[id] ?: return
        if (upload.finished == null) {
            upload.failed = true
            upload.changed()
        }
    }

    @Synchronized fun snapshot(key: AgentFileKey): Snapshot? {
        val u = uploads.values.lastOrNull { it.key == key } ?: return null
        return sample(u)
    }

    @Synchronized fun byTransfer(id: String, atMs: Long = now()): Snapshot? = uploads[id]?.let { sample(it, atMs) }

    private fun sample(u: Upload, atMs: Long = now()): Snapshot {
        val done = u.finished != null
        // Weight acknowledged ciphertext ranges by their source chunk, never count retries twice.
        val received = if (done) u.size else u.parts.values.groupBy { it.index }.values.sumOf { versions ->
            versions.maxOf { part ->
                val bytes = minOf(u.stride.toLong(), u.size - part.index * u.stride.toLong())
                bytes * part.acknowledged / part.length
            }
        }
        val at = u.finished ?: atMs
        val elapsed = (at - u.started).coerceAtLeast(1)
        val remaining = if (done || u.failed) 0L else (STALE_MS - (at - (u.retryStarted ?: u.progressed))).coerceAtLeast(0)
        val retrying = u.retryStarted != null && remaining > 0
        val waiting = !done && !u.failed && remaining == 0L
        val route = if (done) u.routes.joinToString(" + ") else u.route
        return Snapshot(route, if (done) 100 else (received * 100 / u.size).toInt().coerceIn(0, 99),
            if (waiting || retrying || u.failed) 0L else received * 1000 / elapsed,
            u.retries, done, u.failed, waiting, retrying, remaining)
    }

    const val STALE_MS = 5000L
}

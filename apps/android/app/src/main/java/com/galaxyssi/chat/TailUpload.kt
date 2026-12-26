package com.galaxyssi.chat

import java.nio.ByteBuffer
import java.util.zip.Deflater
import org.json.JSONObject

/** The byte offsets match the MQTT recovery ledger, not its wire encoding or credit window. */
internal object TailUpload {
    private const val STRIDE = MqttWireSizingPolicy.CHUNK_BYTES

    fun manifest(bytes: ByteArray): MqttChunkManifest {
        require(bytes.size in (STRIDE + 1)..MqttChunkManifest.MAX_BYTES)
        val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
        val source = MqttChunkManifest.text(envelope.get("from"))
        val target = MqttChunkManifest.text(envelope.get("to"))
        val count = (bytes.size + STRIDE - 1) / STRIDE
        val transfer = MqttChunkManifest.hash(bytes)
        val first = bytes.copyOf(STRIDE)
        return MqttChunkManifest(transfer, MqttChunkManifest.manifestHash(transfer, count, bytes.size, source, target),
            count, bytes.size, 0, MqttChunkManifest.hash(first), first, source, target)
    }

    fun blocks(bytes: ByteArray, manifest: MqttChunkManifest, selection: MqttOutgoingChunks.Selection,
               secret: String, blockLimit: Int = 5, compact: Boolean = false): List<ByteArray> {
        require(blockLimit == 1 || blockLimit == 5 || blockLimit == 11 || (compact && blockLimit == 3))
        val blocks = mutableListOf<ByteArray>()
        val missing = selection.missing
        var cursor = 0
        while (cursor < missing.size) {
            val first = missing[cursor++]
            var end = first + 1
            while (end - first < blockLimit && missing.getOrNull(cursor) == end) { end++; cursor++ }
            val offset = first * STRIDE
            val length = minOf(bytes.size, end * STRIDE) - offset
            // Only the already encrypted Signal envelope is packed. Keep the
            // original byte offsets and hashes for MQTT recovery.
            val packed = if (compact) pack(bytes, offset, length) else null
            val header = JSONObject().put("first", first).put("total", bytes.size)
                .also { if (packed != null) it.put("zlib_bytes", length) }
                .put("from", manifest.source).put("to", manifest.target)
                .put(MqttChunkReceipts.FIELD, selection.query.wire()).toString().toByteArray()
            require(header.size <= 4096)
            val buffer = ByteBuffer.allocate(2 + header.size + (packed?.size ?: length))
                .putShort(header.size.toShort()).put(header)
            val raw = if (packed == null) buffer.put(bytes, offset, length).array() else buffer.put(packed).array()
            blocks += if (compact) GalaxySSILinkProtocol.sealFileBlock(raw, secret)
                else GalaxySSILinkProtocol.sealWireBytes(raw, secret)
        }
        return blocks
    }

    private fun pack(bytes: ByteArray, offset: Int, length: Int): ByteArray? {
        if (length < 16 * 1024) return null
        val compressor = Deflater(Deflater.BEST_SPEED)
        return try {
            compressor.setInput(bytes, offset, length)
            compressor.finish()
            val output = ByteArray(length)
            val n = compressor.deflate(output)
            if (compressor.finished() && n + 64 < length) output.copyOf(n) else null
        } finally {
            compressor.end()
        }
    }
}

package com.galaxyssi.chat

import java.nio.ByteBuffer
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
               secret: String, blockLimit: Int = 5): List<ByteArray> {
        require(blockLimit == 5 || blockLimit == 11)
        val blocks = mutableListOf<ByteArray>()
        val missing = selection.missing
        var cursor = 0
        while (cursor < missing.size) {
            val first = missing[cursor++]
            var end = first + 1
            while (end - first < blockLimit && missing.getOrNull(cursor) == end) { end++; cursor++ }
            val header = JSONObject().put("first", first).put("total", bytes.size)
                .put("from", manifest.source).put("to", manifest.target)
                .put(MqttChunkReceipts.FIELD, selection.query.wire()).toString().toByteArray()
            require(header.size <= 4096)
            val offset = first * STRIDE
            val length = minOf(bytes.size, end * STRIDE) - offset
            val raw = ByteBuffer.allocate(2 + header.size + length).putShort(header.size.toShort())
                .put(header).put(bytes, offset, length).array()
            blocks += GalaxySSILinkProtocol.sealWireBytes(raw, secret)
        }
        return blocks
    }
}

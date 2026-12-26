"""Decode a contiguous range of encrypted Link bytes into local recovery checkpoints."""
from dataclasses import dataclass
import hashlib
import json
import struct
import zlib

from cryptography.exceptions import InvalidTag

from link_protocol import open_wire_bytes
from mqtt_chunk_receipts import FIELD, Query
from mqtt_durable_chunks import Chunk
from mqtt_wire_chunking import MAX_REASSEMBLED_BYTES

# The authenticated challenge advertises support without changing the v1 handshake.
STREAM_PREFIX = b"GSSIBIN1WIDE+"
STRIDE = 44 * 1024
MAX_BLOCK = 512 * 1024 + 28


class StreamPacket(bytes):
    """Set only by the authenticated binary transport, never by an MQTT header."""
    lane_slot: int = -1


@dataclass(frozen=True)
class StreamBlock:
    query: Query
    chunks: tuple[Chunk, ...]


def decode_block(packet, secret):
    if not 33 <= len(packet) <= MAX_BLOCK:
        raise ValueError("Invalid stream block size")
    try:
        raw = open_wire_bytes(packet, secret)
    except InvalidTag as exc:
        raise ValueError("Invalid stream envelope") from exc
    if len(raw) < 3:
        raise ValueError("Truncated stream block")
    length, = struct.unpack_from(">H", raw)
    if not 1 <= length <= 4096 or len(raw) <= 2 + length:
        raise ValueError("Invalid stream header")
    try:
        header = json.loads(raw[2:2 + length])
    except RecursionError as exc:
        raise ValueError("Invalid stream header") from exc
    if not isinstance(header, dict):
        raise ValueError("Invalid stream header")
    query = Query.parse(header.get(FIELD))
    first, total = header.get("first"), header.get("total")
    source, target = header.get("from"), header.get("to")
    data = raw[2 + length:]
    if type(first) is not int or not 0 <= first < query.count:
        raise ValueError("Invalid stream offset")
    if "zlib_bytes" in header:
        expected = header["zlib_bytes"]
        if type(expected) is not int or not 1 <= expected <= 3 * STRIDE:
            raise ValueError("Invalid packed block size")
        decoder = zlib.decompressobj()
        try:
            data = decoder.decompress(data, expected + 1)
        except zlib.error as exc:
            raise ValueError("Invalid packed block") from exc
        if (len(data) != expected or not decoder.eof or decoder.unused_data or decoder.unconsumed_tail):
            raise ValueError("Invalid packed block boundary")
    end = first * STRIDE + len(data)
    if (type(total) is not int or not STRIDE < total <= MAX_REASSEMBLED_BYTES
            or query.count != (total + STRIDE - 1) // STRIDE
            or len(data) > 11 * STRIDE or end > total or (end != total and end % STRIDE)):
        raise ValueError("Invalid stream range")
    manifest = Chunk.compute_manifest(query.transfer, query.count, total, source, target)
    if manifest != query.manifest:
        raise ValueError("Invalid stream manifest")
    chunks = []
    for offset in range(0, len(data), STRIDE):
        part = data[offset:offset + STRIDE]
        chunks.append(Chunk(query.transfer, manifest, query.count, total, first + offset // STRIDE,
                            hashlib.sha256(part).hexdigest(), part, source, target))
    return StreamBlock(query, tuple(chunks))

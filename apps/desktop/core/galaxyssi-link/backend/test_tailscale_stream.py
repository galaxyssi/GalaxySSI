import base64
import json
import struct
import zlib
import unittest
import sqlite3
import tempfile
from pathlib import Path
from dataclasses import replace

from link_protocol import seal_wire_packet
from mqtt_chunk_receipts import Query
from mqtt_durable_chunks import Chunk, DurableChunkAssembler
from mqtt_wire_chunking import encode_wire_payload
from tailscale_stream import STRIDE, decode_block


class StreamTest(unittest.TestCase):
    secret = "k" * 43

    def setUp(self):
        self.body = json.dumps({"scheme": "signal", "from": "phone", "to": "desktop", "body": "x" * 481000})
        self.parts = [json.loads(p) for p in encode_wire_payload(
            self.body, direct_limit_bytes=60 * 1024, chunk_data_bytes=STRIDE)]
        meta = Chunk.parse(self.parts[0])
        self.query = Query(meta.transfer, meta.manifest_hash, meta.count, "b" * 32)

    def block(self, first, end, *, encoded=None, **extra):
        fields = {"from": "phone", "to": "desktop", "first": first, "total": len(self.body),
                  "_mqtt_chunks": self.query.wire(), **extra}
        header = json.dumps(fields).encode()
        data = self.body[first * STRIDE:end * STRIDE].encode() if encoded is None else encoded
        raw = struct.pack(">H", len(header)) + header + data
        return base64.urlsafe_b64decode(seal_wire_packet(raw, self.secret) + "==")

    def test_packed_blocks_preserve_offsets_and_reject_invalid_or_oversized_data(self):
        packed = zlib.compress(self.body[:3 * STRIDE].encode(), 1)
        def decode(data, size):
            return decode_block(self.block(0, 3, encoded=data, zlib_bytes=size), self.secret)
        self.assertEqual(decode_block(self.block(0, 3), self.secret), decode(packed, 3 * STRIDE))
        for data, size in [(packed, True), (packed, 4 * STRIDE), (packed, STRIDE),
                           (packed[:-1], 3 * STRIDE), (packed + b"x", 3 * STRIDE),
                           (b"bad", 3 * STRIDE), (zlib.compress(b"x" * 1_000_000), 3 * STRIDE)]:
            with self.assertRaises(ValueError):
                decode(data, size)

    def test_binary_and_backup_share_exact_recovery_offsets(self):
        assembled = {}
        for first, end in [(0, 5), (9, 11)]:
            block = decode_block(self.block(first, end), self.secret)
            self.assertEqual(self.query, block.query)
            for part in block.chunks:
                self.assertEqual(Chunk.parse(self.parts[part.index]), part)
                assembled[part.index] = part.data
        self.assertEqual([5, 6, 7, 8], [i for i in range(11) if i not in assembled])
        for i in range(5, 9):
            assembled[i] = Chunk.parse(self.parts[i]).data
        self.assertEqual(self.body.encode(), b"".join(assembled[i] for i in range(11)))

    def test_invalid_ranges_and_wrong_binding_fail_closed(self):
        for block in [self.block(0, 6, total=0), self.block(0, 1, total=len(self.body) - 1),
                      self.block(11, 11), self.block(0, 11, to="other")]:
            with self.assertRaises(ValueError):
                decode_block(block, self.secret)
        with self.assertRaises(ValueError):
            decode_block(self.block(0, 1), "j" * 43)

    def test_batch_transaction_mixed_transport_retry_and_rollback(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = DurableChunkAssembler(lambda: sqlite3.connect(Path(tmp) / "parts.db"))
            chunks = decode_block(self.block(0, 11), self.secret).chunks
            self.assertIsNone(store.accept("peer", self.parts[7]))
            with self.assertRaises(ValueError):
                store.accept_batch("peer", chunks[:7] + (replace(chunks[7], digest="a" * 64),))
            self.assertEqual((7,), store.stored_indices("peer", self.query.transfer))
            with self.assertRaises(ValueError):
                store.accept_batch("peer", chunks[:-1] + (replace(chunks[-1], data=b"bad"),))
            self.assertEqual((7,), store.stored_indices("peer", self.query.transfer))
            self.assertIsNone(store.accept_batch("peer", chunks[:6]))
            self.assertIsNone(store.accept_batch("peer", chunks[:6]))
            self.assertEqual(self.body, store.accept_batch("peer", chunks[6:]))
            self.assertEqual(self.body, store.accept_batch("other", chunks))

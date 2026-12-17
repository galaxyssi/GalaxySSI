"""Protocol-only fixtures. No broker, tailnet, private data or Android device."""
import hashlib
import hmac
import json
import unittest

import voice_link_lab as lab
import voice_link_matrix as comparison


class VoiceLinkLabTest(unittest.TestCase):
    def setUp(self):
        self.key = bytes(range(32))
        self.transfer = lab.Transfer(self.key, range(6), 2)

    def frame(self, case, index=0, trial=1, data=b""):
        body = lab.HEADER.pack(1, case, trial, index) + data
        return body + hmac.digest(self.key, body, "sha256")

    def test_no_amplification_from_wrong_keys_or_replays(self):
        request = self.frame(5)
        self.assertIsNone(self.transfer.reply(request[:-1]))
        self.assertIsNone(self.transfer.reply(request[:-1] + bytes([request[-1] ^ 1])))
        answer = self.transfer.reply(request)
        self.assertEqual(len(answer), lab.HEADER.size + lab.TAG + lab.CHUNK)
        self.assertTrue(hmac.compare_digest(answer[-32:], hmac.digest(self.key, answer[:-32], "sha256")))
        self.assertIsNone(self.transfer.reply(request))
        self.assertIsNone(self.transfer.reply(answer))
        self.assertIsNone(self.transfer.reply(self.frame(5, 306)))
        self.assertIsNone(self.transfer.reply(self.frame(5, 0, 3)))
        self.assertIsNone(lab.Transfer(self.key, range(2), 1).reply(request))

    def test_tail_size_and_upload_digest(self):
        end = lab.TOTAL[4] % lab.CHUNK
        self.assertEqual(len(self.transfer.reply(self.frame(5, 305))), end + 38)
        self.assertIsNone(self.transfer.reply(self.frame(4, 305, data=bytes(end - 1))))
        receipt = self.transfer.reply(self.frame(4, 305, data=bytes(end)))
        self.assertEqual(receipt[6:-32], hashlib.sha256(bytes(end)).digest())

    def test_explicit_path_only(self):
        peer = "100.64.0.2"
        status = peer + "  device user android active; "
        self.assertEqual("derp", lab.route_type(status + 'relay "example", tx 4 rx 3', peer))
        self.assertEqual("peer_relay", lab.route_type(status + 'peer-relay 100.64.0.3', peer))
        self.assertEqual("direct", lab.route_type(status + "offers exit node; direct 192.0.2.10:1", peer))
        self.assertEqual("unknown", lab.route_type(status + "direct 192.0.2.10:1", "100.64.0.21"))
        self.assertEqual("unknown", lab.route_type(peer + " device user android idle", peer))
        self.assertEqual("mixed", lab.observed(["direct", "derp"]))
        self.assertEqual("unknown", lab.observed(["direct", "unknown"]))

    def test_missing_route_coverage_and_partial_delivery_are_not_a_direct_transfer(self):
        row = dict(case="image_up", trial=1, ok=True, bytes=500000, networkEvents=0, verifiedChunks=16)
        text = "INSTRUMENTATION_STATUS: voice_lab=" + json.dumps(row)
        self.transfer.spans[(1, 2)] = [2, 5, 1, 0.1]
        data = lab.report(text, self.transfer, [(1, "direct"), (6, "direct")], False)[0]
        self.assertEqual("unknown", data["path"])
        self.assertFalse(data["ok"])
        self.transfer.spans[(1, 2)] = [2, 5, 16, 0.1]
        data = lab.report(text, self.transfer, [(1, "derp"), (3, "derp"), (5.5, "direct")], False)[0]
        self.assertEqual("unknown", data["path"])
        data = lab.report(text, self.transfer, [(1, "derp"), (3, "derp"), (4, "direct"), (6, "direct")], False)[0]
        self.assertEqual("mixed", data["path"])
        with self.assertRaises(ValueError):
            lab.report(text + "\n" + text, self.transfer, [], True)

    def test_compare_only_matched_complete_batches_preserving_failed_attempts(self):
        rows = [dict(batch="a" * 24, model="fixture", version="fixture", trial=i, case=lab.CASES[j],
                     cases=2, rounds=2, complete=True, bytes=lab.TOTAL[j], warm=j == 1 or i == 2,
                     transport="tailscale", network="wifi", networkEvents=0, path="direct",
                     exchangeMs=12, serverChunks=1, verifiedChunks=1, ok=True)
                for i in (1, 2) for j in range(2)]
        rows[2].update(path="mixed", idle=dict(requestedSeconds=60, elapsedMs=60100,
                                             stableNetwork=True, screenOffAtSamples=False, deviceChargeDeltaUah=50))
        rows[-1].update(networkEvents=1)
        result = comparison.matrix(rows)
        status = next(g for g in result["groups"] if g["case"] == "status")
        self.assertEqual((2, 1, 1), (status["attempts"], status["verified"], status["failed"]))
        self.assertIsNone(status["exchangeMs"]["p95"])
        self.assertIsNone(result["idleHolds"][0]["deviceChargeDeltaUah"])
        self.assertEqual(34, len(result["missingTransfers"]))
        self.assertEqual(1, comparison.matrix(rows[:-1])["incompleteBatches"])
        self.assertEqual(19, comparison.distribution(range(1, 21))["p95"])
        with self.assertRaises(ValueError):
            comparison.matrix(rows + rows)
        with self.assertRaises(ValueError):
            comparison.matrix([*rows, dict(rows[0], batch="b" * 24, version="other")])


if __name__ == "__main__":
    unittest.main()

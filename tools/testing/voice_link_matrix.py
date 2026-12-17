"""Aggregate voice_link_lab JSONL. Never select a production transport or estimate missing observations."""
import argparse
from collections import defaultdict
import json
import math
from pathlib import Path
import re
import statistics

from voice_link_lab import CASES, CHUNK, TOTAL


def distribution(values):
    ordered = sorted(values)
    return {"count": len(ordered),
            "median": statistics.median(ordered) if ordered else None,
            "p95": ordered[math.ceil(.95 * len(ordered)) - 1] if len(ordered) >= 20 else None}


def samples(rows, key):
    return distribution(row[key] for row in rows if type(row.get(key)) in (int, float)
                        and math.isfinite(row[key]) and row[key] >= 0)


def matrix(rows):
    identity = set()
    batches = defaultdict(dict)
    for row in rows:
        batch = row["batch"]
        if (not re.fullmatch(r"[0-9a-f]{24}", batch) or row["network"] not in ("wifi", "cellular")
                or row["transport"] not in ("mqtt", "tailscale")
                or row["cases"] not in (2, 6) or type(row["rounds"]) is not int
                or not 1 <= row["rounds"] <= (3 if row["cases"] == 6 else 20)
                or not row.get("version") or not row.get("model")):
            raise ValueError("Expected versioned lab rows with round and network metadata")
        identity.add((row["model"], row["version"]))
        case = CASES.index(row["case"])
        key = (row["trial"], case)
        if (case >= row["cases"] or type(key[0]) is not int or not 1 <= key[0] <= row["rounds"]
                or key in batches[batch] or row["bytes"] != TOTAL[case] or type(row.get("warm")) is not bool):
            raise ValueError("Invalid or duplicate trial")
        batches[batch][key] = row
    if len(identity) != 1:
        raise ValueError("Compare one handset model and build at a time")
    groups = defaultdict(list)
    coverage = set()
    holds = []
    incomplete = 0
    for batch in batches.values():
        first = next(iter(batch.values()))
        if any(row[k] != first[k] for row in batch.values()
               for k in ("network", "transport", "rounds", "cases", "complete")):
            raise ValueError("Inconsistent batch metadata")
        if first["complete"] is not True or len(batch) != first["rounds"] * first["cases"]:
            incomplete += 1
            continue
        for (trial, case), row in batch.items():
            path, transport = row["path"], row["transport"]
            if path not in (("broker",) if transport == "mqtt" else
                            ("direct", "derp", "peer_relay", "unknown", "mixed")):
                raise ValueError("Transport and path do not agree")
            state = "warm" if row["warm"] else "cold"
            if "idle" in row:
                idle = row["idle"]
                if (trial != 2 or case != 0 or not row["warm"] or
                        not 60 <= idle["requestedSeconds"] <= 300 or idle["elapsedMs"] < 1000 * idle["requestedSeconds"]):
                    raise ValueError("Invalid idle window")
                state = "after_idle"
                comparable = (idle["screenOffAtSamples"] is True and idle["stableNetwork"] is True
                              and type(idle.get("deviceChargeDeltaUah")) is int and idle["deviceChargeDeltaUah"] >= 0)
                # The route on resumption is not proof of the route during the idle interval.
                holds.append(dict(network=row["network"], transport=transport, elapsedMs=idle["elapsedMs"],
                                  screenOffAtSamples=idle["screenOffAtSamples"], stableNetwork=idle["stableNetwork"],
                                  deviceChargeDeltaUah=idle["deviceChargeDeltaUah"] if comparable else None))
            chunks = (TOTAL[case] + CHUNK - 1) // CHUNK
            verified = (row.get("ok") is True and row.get("networkEvents") == 0 and
                        row.get("serverChunks") == row.get("verifiedChunks") == chunks
                        and type(row.get("exchangeMs")) is int and row["exchangeMs"] >= 0)
            if verified and path in ("broker", "direct", "derp") and state != "after_idle":
                coverage.add((row["network"], path, row["case"]))
            groups[row["network"], path, row["case"], state].append((row, verified))
    results = []
    for (network, path, case, state), observations in sorted(groups.items()):
        attempts = [r for r, _ in observations]
        passed = [r for r, ok in observations if ok]
        results.append(dict(network=network, path=path, case=case, state=state,
                            attempts=len(attempts), verified=len(passed), failed=len(attempts) - len(passed),
                            networkChanges=sum(r.get("networkEvents", 0) for r in attempts),
                            duplicateOrLate=sum(r.get("duplicatesOrLate", 0) for r in attempts),
                            **{field: samples(passed, field) for field in (
                                "connectMs", "firstBrokerAckMs", "firstVerifiedMs", "serverHandlingMs",
                                "exchangeMs", "totalMs", "observedRecoveryMs")},
                            payloadMbps=distribution(round(r["bytes"] * .008 / r["exchangeMs"], 3)
                                                     for r in passed if r["exchangeMs"] and r["bytes"] >= 500_000)))
    missing = [(net, path, case) for net in ("wifi", "cellular") for path in ("broker", "direct", "derp")
               for case in CASES if (net, path, case) not in coverage]
    return dict(groups=results, incompleteBatches=incomplete, missingTransfers=missing, idleHolds=holds)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    args = parser.parse_args()
    observations = (json.loads(line) for path in args.logs
                    for line in path.read_text(encoding="utf-8-sig").splitlines() if line.strip())
    print(json.dumps(matrix(observations), indent=2, allow_nan=False))

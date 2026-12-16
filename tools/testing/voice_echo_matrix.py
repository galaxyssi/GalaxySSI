"""Offline, count-only report for manually observed VoiceEchoTrialDeviceTest runs."""
from collections import Counter, defaultdict
from dataclasses import dataclass
from itertools import product
from pathlib import Path
import argparse
import json


ROUTES = ("speaker", "headset")
SCENARIOS = ("quiet", "overlap", "tail")
BUILDS = ("baseline", "candidate")
EVENTS = {
    "start", "ready", "end", "setup_changed", "local_vad_on", "local_vad_off", "remote_on", "remote_off",
    "mic_on", "mic_off", "aec_on", "aec_off", "playback_on", "playback_off", "server_vad_on", "server_vad_off",
    "server_audio_commit", "input_caption", "input_final", "input_failed", "input_pair", "output_caption", "output_final",
    "reply_created", "reply_ended",
}


@dataclass(frozen=True)
class Observation:
    verdict: str
    setup: tuple | None = None
    reproduced: bool = False


def observe(tag, trace, notes):
    """Never infer words, actual model input, interruption or acoustic route from energy levels."""
    _, scenario, _ = tag.split("-")
    events = defaultdict(list)
    gains = []
    ends = 0
    for line in trace.splitlines():
        fields = line.strip().split()
        if not fields or fields[0] != tag:
            continue
        if fields[1:] == ["collected"]:
            ends += 1
        elif len(fields) == 3 and fields[1] == "gain" and fields[2].isdecimal():
            gains.append(int(fields[2]))
        elif len(fields) == 3 and fields[1].isdecimal() and fields[2] in EVENTS:
            events[fields[2]].append(int(fields[1]))
        else:
            return Observation("invalid")
    if (len(gains) != 1 or not 0 < gains[0] <= 10000 or ends != 1 or events["setup_changed"]
            or any(len(events[name]) != 1 for name in ("start", "ready", "end"))
            or not (events["start"][0] <= events["ready"][0] < events["end"][0])
            or any(not events[name] for name in ("mic_on", "aec_on", "playback_on", "playback_off"))
            or not isinstance(notes, dict) or notes.get("scenario_observed") is not True
            or type(notes.get("setup")) is not int or notes["setup"] < 1):
        return Observation("invalid")
    start, end = events["ready"][0], events["end"][0]
    if (any(t > end for values in events.values() for t in values)
            or not any(start <= t < end for t in events["playback_on"])
            or max(events["playback_off"]) < max(events["playback_on"])):
        return Observation("invalid")
    if scenario == "quiet":
        # Count from the original count's end, not from a possible later self-reply.
        finish = notes.get("count_end_ms", max(events["playback_off"]))
        if type(finish) is not int or finish not in events["playback_off"] or not start < finish <= end - 10000:
            return Observation("invalid")
    setup = notes["setup"], gains[0]
    checks = ["caption_clean", "model_input_clean", "no_self_reply"]
    if scenario != "quiet":
        checks.append("words_intact")
    if scenario == "overlap":
        checks.append("interrupted_promptly")
    if any(notes.get(k) is False for k in checks):
        return Observation("failed", setup, any(notes.get(k) is False for k in checks[:3]))
    if (not all(notes.get(k) is True for k in checks) or events["input_failed"]
            or not events["server_audio_commit"] or not events["input_final"]
            or not events["reply_created"]):
        return Observation("unknown", setup)
    # The spoken instruction to count is itself an input. Count neither that
    # instruction nor a late transcription of it as the subsequent greeting.
    playback = min(t for t in events["playback_on"] if t >= start)
    pairs = events["input_pair"]
    if (not any(start <= t < playback for t in pairs)
            or len(pairs) > min(len(events["server_audio_commit"]), len(events["input_final"]))
            or (scenario == "quiet") == any(t >= playback for t in pairs)):
        return Observation("unknown", setup)
    return Observation("passed", setup)


def read_trial(root, build, tag):
    path = root / build / tag
    try:
        trace = path.with_suffix(".txt").read_text(encoding="utf-8-sig")
        notes = json.loads(path.with_suffix(".json").read_text(encoding="utf-8-sig"))
        return observe(tag, trace, notes)
    except FileNotFoundError:
        return Observation("missing")
    except (ValueError, OSError):
        return Observation("invalid")


def matrix(root):
    rows = []
    for route, scenario in product(ROUTES, SCENARIOS):
        totals = {build: Counter() for build in BUILDS}
        compared = Counter()
        for run in range(1, 11):
            pair = []
            for build in BUILDS:
                trial = read_trial(root, build, f"{route}-{scenario}-{run}")
                totals[build][trial.verdict] += 1
                totals[build]["echo_reproduced"] += int(trial.reproduced)
                pair.append(trial)
            if (pair[0].setup and pair[0].setup == pair[1].setup and
                    all(t.reproduced or t.verdict == "passed" for t in pair)):
                compared["paired"] += 1
                for build, trial in zip(BUILDS, pair):
                    compared[build + "_echoes"] += int(trial.reproduced)
        rows.append(dict(route=route, scenario=scenario, totals=totals, comparable=dict(compared)))
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    args = parser.parse_args()
    print(json.dumps(matrix(args.evidence), indent=2))

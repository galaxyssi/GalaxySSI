"""Windows render-endpoint capture. Only the parent window receives the PCM."""
from array import array
import base64
import hashlib
import json
import os
import queue
import sys
import threading


def endpoints(audio):
    try:
        default = audio.get_default_wasapi_loopback()["index"]
    except (OSError, LookupError):
        default = None
    for info in audio.get_loopback_device_info_generator():
        if not info.get("isLoopbackDevice") or info["maxInputChannels"] < 1:
            continue
        # Never silently retarget a recycled PortAudio index after a USB change.
        identity = f"{info['index']}:{info['name']}:{info['defaultSampleRate']}:{info['maxInputChannels']}"
        yield {"id": hashlib.sha256(identity.encode()).hexdigest(),
               "name": info["name"].removesuffix(" [Loopback]"),
               "default": info["index"] == default}, info


def mono(data, channels):
    if channels == 1:
        return data
    samples = array("h", data)
    return array("h", (sum(samples[i:i + channels]) // channels
                       for i in range(0, len(samples), channels))).tobytes()


def serve(device):
    import pyaudiowpatch as pa

    with pa.PyAudio() as audio:
        outputs = list(endpoints(audio))
        if device == "list":
            print(json.dumps([row for row, _ in outputs]), flush=True)
            return
        info = next(info for row, info in outputs if row["id"] == device)
        rate, channels = int(info["defaultSampleRate"]), int(info["maxInputChannels"])
        # Deliver an Opus-sized frame at a time. Keep the same 240 ms
        # tolerance for short stdout stalls without delaying normal delivery.
        pending = queue.Queue(maxsize=12)

        def receive(data, frames, clock, status):
            try:
                pending.put_nowait(data)
            except queue.Full:
                return None, pa.paAbort
            return None, pa.paContinue

        with audio.open(format=pa.paInt16, channels=channels, rate=rate, input=True,
                        input_device_index=info["index"], frames_per_buffer=rate // 50,
                        stream_callback=receive) as stream:
            print(rate, flush=True)
            while stream.is_active():
                try:
                    data = pending.get(timeout=0.25)
                except queue.Empty:  # Silent render endpoints need not supply packets.
                    continue
                print(base64.b64encode(mono(data, channels)).decode("ascii"), flush=True)


if __name__ == "__main__":
    # A broken pipe must release capture even if the endpoint is completely silent.
    def watch_parent():
        sys.stdin.buffer.read(1)
        os._exit(0)

    if sys.argv[1] != "list":
        threading.Thread(target=watch_parent, daemon=True).start()
    serve(sys.argv[1])

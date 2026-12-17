"""Short-lived synthetic transport comparison. Never opens a production route or a user file."""
import argparse
import contextlib
import hashlib
import hmac
import ipaddress
import json
import re
import secrets
import socket
import struct
import subprocess
import threading
import time


HEADER = struct.Struct("!BBHH")
TAG = 32
CHUNK = 32768
CASES = ("command", "status", "image_up", "image_down", "file_up", "file_down")
TOTAL = (256, 160, 500_000, 500_000, 10_000_000, 10_000_000)
TAILNET = ipaddress.IPv4Network("100.64.0.0/10")


def route_type(status, peer):
    """Only an explicit active path counts. Relay/DERP preference in JSON is not the route."""
    matches = [line for line in status.splitlines() if line.split()[:1] == [peer]]
    if len(matches) != 1:
        return "unknown"
    match = re.search(r"\bactive;\s*(.*)", matches[0])
    if not match:
        return "unknown"
    path = match[1]
    if re.search(r"(?:^|;\s*)peer[- ]relay\b", path):
        return "peer_relay"
    if re.search(r"(?:^|;\s*)direct\s+\S+", path):
        return "direct"
    if re.search(r'(?:^|;\s*)relay\s+"[^"]+"', path):
        return "derp"
    return "unknown"


def observed(samples):
    kinds = set(samples)
    if not kinds or "unknown" in kinds:
        return "unknown"
    return next(iter(kinds)) if len(kinds) == 1 else "mixed"


class Transfer:
    """One authenticated response per chunk. The run key is random, single-use and not a pairing key."""
    def __init__(self, key, cases, rounds):
        self.key = key
        self.cases = cases
        self.rounds = rounds
        self.seen = set()
        self.data = secrets.token_bytes(CHUNK)
        self.spans = {}

    def reply(self, message):
        start = time.monotonic()
        if not HEADER.size + TAG <= len(message) <= HEADER.size + CHUNK + TAG:
            return None
        frame, mac = message[:-TAG], message[-TAG:]
        if not hmac.compare_digest(mac, hmac.digest(self.key, frame, "sha256")):
            return None
        direction, case, trial, index = HEADER.unpack_from(frame)
        if direction != 1 or case not in self.cases or not 1 <= trial <= self.rounds:
            return None
        size = min(TOTAL[case] - index * CHUNK, CHUNK)
        key = (trial, case, index)
        if size <= 0 or key in self.seen:
            return None
        body = frame[HEADER.size:]
        if len(body) != (0 if case % 2 else size):
            return None
        self.seen.add(key)
        if case % 2:
            payload = self.data[:size]
        else:
            payload = hashlib.sha256(body).digest()
        answer = HEADER.pack(2, case, trial, index) + payload
        answer += hmac.digest(self.key, answer, "sha256")
        end = time.monotonic()
        span = self.spans.setdefault((trial, case), [start, end, 0, 0.0])
        span[1] = end
        span[2] += 1
        span[3] += end - start
        return answer


def read_frame(connection, length):
    data = bytearray()
    while len(data) < length:
        block = connection.recv(length - len(data))
        if not block:
            raise EOFError()
        data.extend(block)
    return bytes(data)


def accept_peer(server, peer, transfer, stop):
    server.settimeout(.5)
    while not stop.is_set():
        try:
            connection, address = server.accept()
        except TimeoutError:
            continue
        except OSError:
            return
        with connection:
            if address[0] != peer:
                continue
            connection.settimeout(2)
            connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:
                while not stop.is_set():
                    # Keep the socket warm across trials; a partial frame has a bounded lifetime.
                    try:
                        peek = connection.recv(1, socket.MSG_PEEK)
                    except TimeoutError:
                        continue
                    if not peek:
                        break
                    size, = struct.unpack("!H", read_frame(connection, 2))
                    if not HEADER.size + TAG <= size <= HEADER.size + CHUNK + TAG:
                        break
                    answer = transfer.reply(read_frame(connection, size))
                    if answer is None:
                        break
                    connection.sendall(struct.pack("!H", len(answer)) + answer)
            except (OSError, EOFError):
                continue


def cli(*command):
    return subprocess.check_output(command, text=True, stderr=subprocess.DEVNULL,
                                   encoding="utf-8", errors="replace", timeout=5).strip()


@contextlib.contextmanager
def tailnet(peer, transfer, samples):
    host = cli("tailscale", "ip", "-4")
    if host == peer or any(ipaddress.IPv4Address(ip) not in TAILNET for ip in (host, peer)):
        raise ValueError("Two distinct Tailscale IPv4 addresses are required")
    status = cli("tailscale", "status")
    if not any(line.split()[:1] == [peer] for line in status.splitlines()):
        raise ValueError("Phone not present in the active tailnet")
    stop = threading.Event()

    def sample():
        while not stop.is_set():
            try:
                route = route_type(cli("tailscale", "status"), peer)
            except (OSError, subprocess.SubprocessError):
                route = "unknown"
            samples.append((time.monotonic(), route))
            stop.wait(.75)

    with socket.socket() as server:
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            server.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        server.bind((host, 0))
        server.listen(1)
        monitor = threading.Thread(target=sample, daemon=True)
        responder = threading.Thread(target=accept_peer, args=(server, peer, transfer, stop), daemon=True)
        monitor.start()
        responder.start()
        try:
            yield host, server.getsockname()[1]
        finally:
            stop.set()
            responder.join(3)
            monitor.join(6)


@contextlib.contextmanager
def broker(host, port, transfer):
    import paho.mqtt.client as mqtt
    prefix = "galaxyssi-diagnostics/" + hashlib.sha256(transfer.key).hexdigest()
    subscribed = threading.Event()
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="lab-" + secrets.token_hex(8),
                         clean_session=True)
    client.tls_set()
    client.on_connect = lambda c, *_: c.subscribe(prefix + "/up", qos=1)
    client.on_subscribe = lambda c, u, mid, codes, p: subscribed.set() if (
        len(codes) == 1 and codes[0].value == 1) else None

    def message(c, _, packet):
        if packet.retain or packet.topic != prefix + "/up":
            return
        reply = transfer.reply(packet.payload)
        if reply is not None:
            c.publish(prefix + "/down", reply, qos=1, retain=False)

    client.on_message = message
    client.connect(host, port, keepalive=30)
    client.loop_start()
    try:
        if not subscribed.wait(15):
            raise TimeoutError("Lab MQTT subscription was not acknowledged at QoS 1")
        yield host, port
    finally:
        client.disconnect()
        client.loop_stop()


def report(text, transfer, samples, mqtt):
    rows = []
    used = set()
    for line in text.splitlines():
        if not line.startswith("INSTRUMENTATION_STATUS: voice_lab="):
            continue
        row = json.loads(line.partition("=")[2])
        if row.get("case") not in CASES:
            continue
        case = CASES.index(row["case"])
        if (case not in transfer.cases or row.get("bytes") != TOTAL[case] or
                not 1 <= row["trial"] <= transfer.rounds or (row["trial"], case) in used):
            raise ValueError("Unexpected or duplicate sample")
        used.add((row["trial"], case))
        span = transfer.spans.get((row["trial"], case))
        row["transport"] = "mqtt" if mqtt else "tailscale"
        row["path"] = "broker" if mqtt else "unknown"
        if span:
            first, last, count, handling = span
            row.update(serverChunks=count, serverSpanMs=round((last - first) * 1000, 3),
                       serverHandlingMs=round(handling * 1000, 3))
            if not mqtt:
                before = [s for s in samples if first - 2 <= s[0] <= first]
                after = [s for s in samples if last <= s[0] <= last + 2]
                if before and after:
                    segment = [s for s in samples if before[-1][0] <= s[0] <= after[0][0]]
                    if all(b[0] - a[0] <= 2 for a, b in zip(segment, segment[1:])):
                        row["path"] = observed(kind for _, kind in segment)
        if (not span or span[2] != (TOTAL[case] + CHUNK - 1) // CHUNK
                or row.get("verifiedChunks") != span[2] or row.get("networkEvents") != 0):
            row["ok"] = False
        rows.append(row)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--model", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--network", choices=["wifi", "cellular"], required=True)
    parser.add_argument("--rounds", type=int, choices=range(1, 21), default=3)
    parser.add_argument("--port", type=int, default=8883)
    parser.add_argument("--bulk", action="store_true", help="Include 500 KB and 10 MB in BOTH directions")
    parser.add_argument("--idle-seconds", type=int, default=0,
                        help="Hold the connection after round one, 60..300 seconds; command/status only")
    parser.add_argument("--restart-test-app", action="store_true", required=True)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--tailscale-phone", help="Tailscale IPv4 of the consenting paired test handset")
    group.add_argument("--owned-broker", help="Approved isolated MQTT TLS test endpoint, DNS name only")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9_.:-]{1,100}", args.serial) or not re.fullmatch(r"[\w.-]{1,64}", args.model):
        parser.error("Expected explicit ADB serial and exact model identifier")
    if args.owned_broker and (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]{0,251}", args.owned_broker)
                              or not 1 <= args.port <= 65535):
        parser.error("Invalid lab broker")
    if args.bulk and args.rounds > 3:
        parser.error("At most three bulk trials per invocation")
    if args.idle_seconds and (args.bulk or args.rounds < 2 or not 60 <= args.idle_seconds <= 300):
        parser.error("Idle sampling needs at least two command/status rounds and 60..300 seconds")
    adb = [args.adb, "-s", args.serial, "shell"]
    if cli(*adb, "getprop", "ro.product.model") != args.model:
        raise SystemExit("Wrong test phone")
    samples = []
    transfer = Transfer(secrets.token_bytes(32), range(6 if args.bulk else 2), args.rounds)
    mqtt = bool(args.owned_broker)
    with (broker(args.owned_broker, args.port, transfer) if mqtt else
          tailnet(args.tailscale_phone, transfer, samples)) as (host, port):
        options = {
            "class": "com.galaxyssi.chat.VoiceTransportTrialDeviceTest",
            "voice_lab": "mqtt" if mqtt else "tailscale", "lab_expected": args.model,
            "lab_host": host, "lab_port": str(port), "lab_key": transfer.key.hex(),
            "lab_rounds": str(args.rounds), "lab_network": args.network,
            "lab_cases": str(len(transfer.cases)),
            "lab_idle": str(args.idle_seconds),
        }
        command = adb + ["am", "instrument", "-w", "-r"]
        for name, value in options.items():
            command.extend(["-e", name, value])
        command.append("com.galaxyssi.chat.test/androidx.test.runner.AndroidJUnitRunner")
        try:
            result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                    timeout=900 + args.idle_seconds, check=False, text=True, encoding="utf-8", errors="replace")
        except subprocess.TimeoutExpired:
            raise SystemExit("Lab timeout; no further trials started by the host") from None
        if not mqtt:
            time.sleep(1.5)
    rows = report(result.stdout, transfer, samples, mqtt)
    batch = secrets.token_hex(12)
    complete = (not result.returncode and "OK (1 test)" in result.stdout
                and len(rows) == args.rounds * len(transfer.cases)
                and (not args.idle_seconds or any(
                    r.get("idle", {}).get("requestedSeconds") == args.idle_seconds for r in rows)))
    for row in rows:
        row.update(batch=batch, model=args.model, rounds=args.rounds, cases=len(transfer.cases),
                   complete=complete)
        print(json.dumps(row, separators=(",", ":")))
    if not complete:
        raise SystemExit("Incomplete trials. Check installed test build, handset and network.")
    if not all(row["ok"] and row["path"] not in ("unknown", "mixed") for row in rows):
        raise SystemExit("Some transfers or paths were not verified; retain those observations separately")


if __name__ == "__main__":
    main()

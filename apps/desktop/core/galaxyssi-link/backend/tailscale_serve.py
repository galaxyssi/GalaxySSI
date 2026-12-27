"""Opt-in, process-scoped Tailscale Serve TCP forwarding for the Windows Link listener."""
import ipaddress
import json
import subprocess
import time


def _configs(root):
    if not isinstance(root, dict) or not isinstance(root.get("Foreground", {}), dict):
        raise ValueError("Invalid Serve status")
    for item in (root, *root.get("Foreground", {}).values()):
        if not isinstance(item, dict) or not isinstance(item.get("TCP", {}), dict) or item.get("AllowFunnel"):
            raise ValueError("Cannot verify a private Serve port")
        yield item.get("TCP", {})


def _status(exe):
    result = subprocess.run([exe, "serve", "status", "--json"], stdin=subprocess.DEVNULL,
                            capture_output=True, timeout=3, check=True,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return list(_configs(json.loads(result.stdout)))


class TailnetForwarder:
    """Never replace existing services or persist a rule pointing at a recycled port."""

    def __init__(self, exe, public_port, local_port):
        from windows_process_job import WindowsProcessJob
        port = str(public_port)
        target = f"127.0.0.1:{local_port}"
        if any(port in handlers for handlers in _status(exe)):
            raise OSError("Tailscale Serve port already in use")
        self.job = WindowsProcessJob()
        self.process = None
        try:
            self.process = subprocess.Popen(
                [exe, "serve", f"--tcp={port}", "--proxy-protocol=1", f"tcp://{target}"],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            self.job.assign(self.process)
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline and self.running():
                time.sleep(0.25)
                for handlers in _status(exe):
                    handler = handlers.get(port)
                    if handler is None:
                        continue
                    if handler != {"TCPForward": target, "ProxyProtocol": 1}:
                        raise OSError("Unexpected Tailscale Serve handler")
                    return
            raise OSError("Tailscale Serve did not start")
        except Exception:
            self.close()
            raise

    def running(self):
        return self.process is not None and self.process.poll() is None

    def close(self):
        self.job.close()
        if self.running():
            try:
                self.process.wait(timeout=1)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=2)


def check_source(sock, address, network, port):
    """Consume only a bounded PROXY v1 header. Pair authentication is still mandatory."""
    if sock.getpeername()[0] != "127.0.0.1":
        return False
    line = bytearray()
    deadline = time.monotonic() + 3
    while len(line) < 108:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False
        sock.settimeout(remaining)
        byte = sock.recv(1)
        if not byte:
            return False
        line.extend(byte)
        if line.endswith(b"\r\n"):
            break
    if not line.endswith(b"\r\n"):
        return False
    fields = line[:-2].decode("ascii").split(" ")
    # Windows Serve reports the loopback target port, not the tailnet port.
    valid = (len(fields) == 6 and fields[:2] == ["PROXY", "TCP4"]
            and ipaddress.IPv4Address(fields[2]) in network and fields[3] == address
            and fields[4].isdecimal() and 0 < int(fields[4]) <= 65535
            and fields[5] in {str(port), str(sock.getsockname()[1])})
    return fields[2] if valid else False

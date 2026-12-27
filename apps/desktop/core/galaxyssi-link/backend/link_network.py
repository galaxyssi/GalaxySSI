"""Read-only observations for Link settings. No route changes, probes or message content."""
from collections import deque
import ipaddress
import json
import os
import subprocess
import threading
import time
import urllib.request


def system_proxy():
    try:
        if os.name == "nt":
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                                r"Software\Microsoft\Windows\CurrentVersion\Internet Settings") as key:
                for field in ("ProxyEnable", "AutoConfigURL"):
                    try:
                        if winreg.QueryValueEx(key, field)[0]:
                            return True
                    except FileNotFoundError:
                        continue
        proxies = urllib.request.getproxies()
        return any(proxies.get(scheme) for scheme in ("http", "https", "socks", "mqtt", "all"))
    except (OSError, ValueError):
        return None


def windows_route_alias(endpoint):
    """OS route hint for the current direct endpoint, not a claim about tunnel egress."""
    if os.name != "nt" or not isinstance(endpoint, str):
        return None
    import ctypes
    import socket
    import struct
    host, _, port = endpoint.rpartition(":")
    if not port.isdecimal() or "%" in host:
        return None
    try:
        ip = ipaddress.ip_address(host.strip("[]"))
        # sockaddr_in / sockaddr_in6 with zeroed port, flow and scope.
        raw = (struct.pack("=H2x4s8x", socket.AF_INET, ip.packed) if ip.version == 4
               else struct.pack("=H6x16s4x", socket.AF_INET6, ip.packed))
        addr = ctypes.create_string_buffer(raw)
        api = ctypes.WinDLL("iphlpapi.dll", winmode=0x800)  # system32 only
        index, luid = ctypes.c_uint32(), ctypes.c_uint64()
        alias = ctypes.create_unicode_buffer(257)
        if (api.GetBestInterfaceEx(ctypes.byref(addr), ctypes.byref(index)) == 0 and
                api.ConvertInterfaceIndexToLuid(index, ctypes.byref(luid)) == 0 and
                api.ConvertInterfaceLuidToAlias(ctypes.byref(luid), alias, ctypes.c_size_t(len(alias))) == 0):
            return alias.value or None
    except (AttributeError, OSError, ValueError):
        pass
    return None


def peer_path(status, addresses):
    # Relay alone is the home region, not evidence that an idle device is relayed.
    if not addresses or not isinstance(status, dict) or not isinstance(status.get("Peer"), dict):
        return "unknown", None
    paths = {}
    for item in status["Peer"].values():
        if not isinstance(item, dict) or item.get("Active") is not True or item.get("Online") is not True:
            continue
        ips = item.get("TailscaleIPs")
        if not isinstance(ips, list):
            continue
        kind = ("peer_relay" if item.get("PeerRelay") else "direct" if item.get("CurAddr")
                else "derp" if item.get("Relay") else "unknown")
        for ip in ips:
            if isinstance(ip, str) and ip in addresses:
                paths[ip] = (kind, item.get("CurAddr"))
    kinds = {paths.get(ip, ("unknown", None))[0] for ip in addresses}
    kind = kinds.pop() if len(kinds) == 1 else "mixed"
    if kind != "direct":
        return kind, None
    routes = {windows_route_alias(paths[ip][1]) for ip in addresses}
    return kind, routes.pop() if len(routes) == 1 else None


class LinkNetwork:
    def __init__(self):
        self.lock = threading.Lock()
        self.traffic = {}
        self.last = None
        self.reading = False

    def record(self, path, size, now):
        # At most six integer-second buckets per transport; keep the hot path constant-time.
        with self.lock:
            window = self.traffic.setdefault(path, deque(maxlen=6))
            if not window or window[-1][0] < int(now):
                window.append([int(now), 0])
            window[-1][1] += size

    def receive_rates(self, now):
        with self.lock:
            totals = {path: sum(size for at, size in window if int(now) - 5 <= at < int(now))
                      for path, window in self.traffic.items()}
        return {path: round(size / 5) for path, size in totals.items() if size}

    def route(self, addresses, executable):
        if not addresses:
            return "unknown", None
        with self.lock:
            if self.last and self.last[0] == addresses and time.monotonic() - self.last[1] < 10:
                return self.last[2]
            if self.reading:
                return "unknown", None
            self.reading = True
        # Never block a socket worker or hold a transport lock while reading CLI status.
        result_path = ("unknown", None)
        try:
            result = subprocess.run([executable, "status", "--json"], stdin=subprocess.DEVNULL,
                                    capture_output=True, timeout=2, check=True,
                                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            result_path = peer_path(json.loads(result.stdout), addresses)
        except (OSError, ValueError, subprocess.SubprocessError):
            pass
        finally:
            with self.lock:
                self.last = (addresses, time.monotonic(), result_path)
                self.reading = False
        return result_path

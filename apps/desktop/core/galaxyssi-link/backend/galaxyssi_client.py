"""Local client for the GalaxySSI Link Protocol sidecar."""
from __future__ import annotations

import atexit
import json
import secrets
import os
import subprocess
import time
import base64
import urllib.error
import urllib.request
import socket
import threading
import hashlib
import logging
from pathlib import Path
from typing import Any

import runtime_test_isolation  # Select the profile even when this is the first backend import.
from secure_state import derived_storage_key

SIDECAR_PORT = int(os.environ.get("GALAXYSSI_LINK_PORT", "18766"))
SIDECAR_BASE = f"http://127.0.0.1:{SIDECAR_PORT}"
ROOT = Path(__file__).resolve().parent
SIDECAR_DIR = ROOT / "signal_sidecar"
SIDECAR_BIN_DIR = SIDECAR_DIR / "build" / "install" / "galaxyssi-link-sidecar" / "bin"
SIDECAR_SCRIPT = SIDECAR_BIN_DIR / ("galaxyssi-link-sidecar.bat" if os.name == "nt" else "galaxyssi-link-sidecar")
DEFAULT_DATA_DIR = (
    Path(os.environ["APPDATA"]) / "galaxyssi-desktop" / "runtime"
    if os.name == "nt" and os.environ.get("APPDATA")
    else Path.home() / ".galaxyssi"
)
SIGNAL_STORE_PATH = Path(
    os.environ.get(
        "GALAXYSSI_SIGNAL_STORE_PATH",
        str(Path(os.environ.get("GALAXYSSI_DATA_DIR", DEFAULT_DATA_DIR)) / "signal_state_v3.db"),
    )
)

_process: subprocess.Popen | None = None
_owner_token = ""
_owner_pid = 0
_owned_store: Path | None = None
_startup_lock = threading.RLock()
_peer_locks: dict[tuple[str, int], threading.RLock] = {}
_peer_locks_guard = threading.Lock()
_loopback_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class SignalSidecarError(RuntimeError):
    """Keep private error text separate from the allowlisted diagnostic code."""
    def __init__(self, status: int, body: str):
        super().__init__(f"Signal sidecar HTTP {status}: {body}")
        value = None
        try:
            value = json.loads(body)
            kind = value.get("error") if isinstance(value, dict) else None
        except (ValueError, TypeError):
            kind = None
        allowed = {"DuplicateMessageException", "InvalidMessageException", "NoSessionException",
            "InvalidKeyIdException", "InvalidKeyException", "UntrustedIdentityException",
            "IllegalStateException", "IllegalArgumentException", "JSONException"}
        self.diagnostic_code = kind if kind in allowed else "SignalSidecarError"
        message = str(value.get("message", "")).lower() if isinstance(value, dict) else ""
        self.diagnostic_reason = next((code for text, code in (
            ("old counter", "old_counter"), ("bad mac", "bad_mac"),
            ("no valid sessions", "no_valid_sessions"), ("too far into the future", "future_counter"),
            ("uninitialized session", "uninitialized_session"),
        ) if text in message), "unspecified")


def _peer_lock(remote_name: str, remote_device_id: int) -> threading.RLock:
    key = (remote_name, int(remote_device_id))
    with _peer_locks_guard:
        return _peer_locks.setdefault(key, threading.RLock())


def sidecar_script_candidates() -> list[Path]:
    """Return trusted sidecar runtimes in deterministic preference order."""
    script_name = "galaxyssi-link-sidecar.bat" if os.name == "nt" else "galaxyssi-link-sidecar"
    relative = Path("signal_sidecar") / "build" / "install" / "galaxyssi-link-sidecar" / "bin" / script_name
    configured = os.environ.get("GALAXYSSI_LINK_SIDECAR_SCRIPT", "").strip()
    workspace = Path(
        os.environ.get(
            "GALAXYSSI_WORKSPACE_ROOT",
            str(Path.home() / "GalaxySSI_Workspace" / "GalaxySSI"),
        )
    ).expanduser()
    candidates = []
    if configured:
        candidates.append(Path(configured).expanduser())
    candidates.append(SIDECAR_SCRIPT)
    candidates.extend(
        [
            workspace / "apps" / "desktop" / "core" / "galaxyssi-link" / "backend" / relative,
            workspace / "apps" / "desktop" / "dist" / "GalaxySSI Desktop-win-x64" / "resources" /
            "galaxyssi-link" / "backend" / relative,
        ]
    )
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        candidates.append(
            Path(os.environ["LOCALAPPDATA"]) / "Programs" / "GalaxySSI Desktop" / "resources" /
            "galaxyssi-link" / "backend" / relative
        )
    unique: list[Path] = []
    seen: set[str] = set()
    for candidate in candidates:
        normalized = str(candidate.resolve(strict=False)).lower() if os.name == "nt" else str(candidate.resolve(strict=False))
        if normalized in seen:
            continue
        seen.add(normalized)
        unique.append(candidate)
    return unique


def resolve_sidecar_script() -> Path | None:
    return next((candidate for candidate in sidecar_script_candidates() if candidate.exists()), None)


def start_signal_sidecar() -> None:
    """Never adopt a listener, even if it implements the same protocol."""
    global _process, _owner_token, _owner_pid, _owned_store, SIDECAR_PORT, SIDECAR_BASE
    with _startup_lock:
        if _owns_process() and _is_healthy():
            return

        stale_process = _process
        if stale_process is not None and _owner_pid in (0, os.getpid()) and stale_process.poll() is None:
            _terminate_process(stale_process)
        _process = None

        sidecar_script = resolve_sidecar_script()
        if sidecar_script is None:
            checked = "; ".join(str(candidate) for candidate in sidecar_script_candidates())
            raise FileNotFoundError(f"Signal sidecar runtime was not found. Checked: {checked}")

        if not SIDECAR_PORT or _port_is_in_use(SIDECAR_PORT):
            SIDECAR_PORT = _available_local_port()
            SIDECAR_BASE = f"http://127.0.0.1:{SIDECAR_PORT}"

        _owner_token = secrets.token_hex(32)
        _owner_pid = os.getpid()
        _owned_store = SIGNAL_STORE_PATH.resolve()
        _owned_store.parent.mkdir(parents=True, exist_ok=True)
        with open(_owned_store.parent / "sidecar.out.log", "ab", buffering=0) as out, \
                open(_owned_store.parent / "sidecar.err.log", "ab", buffering=0) as err:
            storage_key = base64.urlsafe_b64encode(
                derived_storage_key(
                    SIGNAL_STORE_PATH,
                    "signal-protocol-store",
                )
            ).decode("ascii").rstrip("=")
            popen_kwargs = {
                "cwd": str(SIDECAR_DIR),
                "stdout": out,
                "stderr": err,
                "env": {
                    **os.environ,
                    "GALAXYSSI_LINK_PORT": str(SIDECAR_PORT),
                    "GALAXYSSI_LINK_STORE_PATH": str(_owned_store),
                    "GALAXYSSI_LINK_TOKEN": _owner_token,
                    "GALAXYSSI_LINK_OWNER_PID": str(_owner_pid),
                    "GALAXYSSI_LINK_STORAGE_KEY": storage_key,
                },
            }
            if os.name == "nt":
                popen_kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            process = subprocess.Popen([str(sidecar_script)], **popen_kwargs)
            _process = process

        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            if process.poll() is not None:
                break
            if _is_healthy():
                try:
                    _verify_paired_identity()
                except Exception:
                    stop_signal_sidecar()
                    raise
                return
            time.sleep(0.25)

        _terminate_process(process)
        if _process is process:
            _process = None
        raise RuntimeError("Signal sidecar did not become healthy")


def stop_signal_sidecar() -> None:
    """Stop only the sidecar process started by this backend instance."""
    global _process
    with _startup_lock:
        process = _process
        if process is None or _owner_pid not in (0, os.getpid()) or process.poll() is not None:
            _process = None
            return
        _terminate_process(process)
        _process = None


atexit.register(stop_signal_sidecar)


def _owns_process() -> bool:
    return (_process is not None and _owner_pid == os.getpid() and bool(_owner_token)
            and _owned_store == SIGNAL_STORE_PATH.resolve() and _process.poll() is None)


def _verify_paired_identity() -> None:
    from pairing_state import list_clients
    expected = {c["local_identity_fingerprint"] for c in list_clients() if c.get("local_identity_fingerprint")}
    if expected and expected != {_request("GET", "/bundle").get("identityKeySha256")}:
        raise RuntimeError("Signal identity mismatch with the active pairing registry; refusing to use this store")
    logging.getLogger(__name__).info("Signal runtime verified: owned process, paired identities=%d", len(expected))


def _terminate_process(process: subprocess.Popen) -> None:
    """Terminate a sidecar process and its launcher without leaving an orphan JVM."""
    if process.poll() is not None:
        return
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        # Reap the launcher too; taskkill returning does not update Popen.returncode.
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            raise RuntimeError("Signal sidecar process did not stop") from None
        return
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def get_signal_bundle() -> dict[str, Any]:
    start_signal_sidecar()
    return _request("GET", "/bundle")


def sign_signal_identity(payload: bytes) -> dict[str, str]:
    """Sign bounded application data without exporting the Signal identity key."""
    if not payload or len(payload) > 1024 * 1024:
        raise ValueError("Signing payload must contain 1 to 1048576 bytes")
    start_signal_sidecar()
    response = _request("POST", "/sign", {
        "payload": base64.b64encode(payload).decode("ascii"),
    })
    return {
        "signer_id": str(response["signerId"]),
        "signature_key_id": str(response["signatureKeyId"]).lower(),
        "signature": str(response["signature"]),
    }


def verify_signal_identity(payload: bytes, signature: str) -> bool:
    """Verify data against this Desktop installation's public identity."""
    if not payload or len(payload) > 1024 * 1024 or not signature:
        return False
    start_signal_sidecar()
    response = _request("POST", "/verify", {
        "payload": base64.b64encode(payload).decode("ascii"),
        "signature": signature,
    })
    return bool(response.get("valid"))


def desktop_name() -> str:
    from device_identity import desktop_device_profile

    bundle = get_signal_bundle()
    return str(desktop_device_profile(str(bundle.get("identityKeySha256") or ""))["display_name"])


def desktop_id() -> str:
    bundle = get_signal_bundle()
    return f"desktop_{str(bundle.get('identityKeySha256', 'unknown'))[:16]}"


def get_signal_verification_payload() -> dict[str, Any]:
    from device_identity import desktop_device_profile

    bundle = get_signal_bundle()
    device_profile = desktop_device_profile(str(bundle.get("identityKeySha256") or ""))
    return {
        "type": "galaxyssi_verify",
        "version": 1,
        "device": "pc",
        "desktop_id": f"desktop_{str(bundle.get('identityKeySha256', 'unknown'))[:16]}",
        "desktop_name": desktop_name(),
        "desktop_display_name": device_profile["display_name"],
        "desktop_device": device_profile,
        "device_id": bundle.get("deviceId", 1),
        "identity_key": bundle["identityKey"],
        "identity_key_sha256": bundle["identityKeySha256"],
        "created_at": int(time.time()),
    }


def decrypt_signal_envelope(envelope: dict[str, Any], remote_name: str = "android", remote_device_id: int = 1) -> dict[str, Any]:
    from signal_receive_handoff import cached_receive, persist_receive, mark_released

    start_signal_sidecar()
    scope = envelope["_client_route_id"]
    signal_type = envelope.get("signal_type") or envelope.get("type") or "prekey"
    message_type = envelope.get("message_type", envelope.get("messageType", -1))
    prekey = signal_type == "prekey" or message_type == 3
    digest = hashlib.sha256(bytes([1 if prekey else 2]) + base64.b64decode(envelope["body"], validate=True)).hexdigest()
    with _peer_lock(remote_name, remote_device_id):
        response = cached_receive(scope, remote_name, remote_device_id, digest)
        if response is None:
            response = _request("POST", "/decrypt", {
                "remoteName": remote_name,
                "remoteDeviceId": remote_device_id,
                "type": signal_type,
                "messageType": message_type,
                "body": envelope["body"],
                "linkScope": scope,
            })
            if response["receiveDigest"] != digest:
                raise RuntimeError("Sidecar receive digest mismatch")
            persist_receive(scope, remote_name, remote_device_id, response)
        if not response.get("released"):
            try:
                released = _request("POST", "/receive-stored", {
                    "remoteName": remote_name, "remoteDeviceId": remote_device_id,
                    "linkScope": scope, "receiveDigest": digest, "contentHash": response["contentHash"],
                })
                if released.get("ok") is not True:
                    raise RuntimeError("Signal receive cleanup was not acknowledged")
                mark_released(scope, remote_name, remote_device_id, digest)
            except Exception:
                # The full body is already durable; retry release on the next replay.
                logging.getLogger(__name__).warning("Signal receive handoff cleanup deferred")
    plaintext = response["plaintext"]
    if response.get("completed"):
        from signal_receive_compaction import CompletedReceiveReplay
        raise CompletedReceiveReplay(json.loads(plaintext))
    return json.loads(plaintext)


def drain_signal_receive_handoffs() -> None:
    """Bounded cleanup on the supervisor, never on an Activity or broker callback."""
    from signal_receive_handoff import pending_releases, mark_released

    for item in pending_releases(limit=4):
        response = _request("POST", "/receive-stored", item, timeout=0.5)
        if response.get("ok") is not True:
            raise RuntimeError("Signal receive cleanup was not acknowledged")
        mark_released(item["linkScope"], item["remoteName"], item["remoteDeviceId"], item["receiveDigest"])


def encrypt_signal_payload(payload: dict[str, Any], remote_name: str = "android", remote_device_id: int = 1) -> dict[str, Any]:
    start_signal_sidecar()
    with _peer_lock(remote_name, remote_device_id):
        response = _request("POST", "/encrypt", {
            "remoteName": remote_name,
            "remoteDeviceId": remote_device_id,
            "plaintext": json.dumps(payload, ensure_ascii=False),
        })
    return {
        "version": 1,
        "scheme": "signal",
        "from": desktop_id(),
        "to": remote_name,
        "signal_type": response["type"],
        "message_type": response["messageType"],
        "body": response["body"],
        "time": time.time(),
    }


def replace_peer_signal_bundle(bundle: dict[str, Any], remote_name: str = "android", remote_device_id: int = 1) -> dict[str, Any]:
    start_signal_sidecar()
    with _peer_lock(remote_name, remote_device_id):
        return _request("POST", "/replace-peer", {
            "remoteName": remote_name,
            "remoteDeviceId": remote_device_id,
            "bundle": bundle,
        })


def remove_peer_signal_session(remote_name: str, remote_device_id: int = 1) -> dict[str, Any]:
    start_signal_sidecar()
    with _peer_lock(remote_name, remote_device_id):
        return _request("POST", "/remove-peer", {
            "remoteName": remote_name,
            "remoteDeviceId": remote_device_id,
        })


def _is_healthy() -> bool:
    try:
        status = _request("GET", "/health", timeout=2.0)
        return bool(
            status.get("ok")
            and _owns_process()
            and status.get("instance") == hashlib.sha256(_owner_token.encode("ascii")).hexdigest()
            and status.get("protocol") == "galaxyssi-link"
            and int(status.get("apiVersion") or 0) == 1
            and status.get("removePeer") is True
            and status.get("identitySigning") is True
            and status.get("encryptedStorage") is True
            and status.get("atomicReceive") is True
        )
    except Exception:
        return False


def _port_is_in_use(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.25)
        return probe.connect_ex(("127.0.0.1", int(port))) == 0


def _available_local_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return int(probe.getsockname()[1])


def _request(method: str, path: str, payload: dict[str, Any] | None = None, *, timeout: float = 20) -> dict[str, Any]:
    if not _owns_process():
        raise RuntimeError("Signal runtime is not owned by this backend")
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        SIDECAR_BASE + path,
        data=data,
        method=method,
        headers={"Content-Type": "application/json; charset=utf-8", "X-GalaxySSI-Instance": _owner_token},
    )
    try:
        with _loopback_opener.open(req, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        raise SignalSidecarError(exc.code, body) from exc

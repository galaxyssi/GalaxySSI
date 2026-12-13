"""Select the installed Codex runtime, not a stale copy from an earlier update."""
from functools import lru_cache
import os
from pathlib import Path
import re
import subprocess


def _run(args, timeout):
    try:
        result = subprocess.run(
            args, capture_output=True, timeout=timeout, check=True,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return result.stdout.decode("utf-8", errors="replace").strip()
    except (OSError, subprocess.SubprocessError):
        return ""


def _installed_package_cli():
    if os.name != "nt":
        return None
    powershell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    location = _run([
        str(powershell), "-NoProfile", "-NonInteractive", "-Command",
        "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
        "Get-AppxPackage -Name OpenAI.Codex | Where-Object PublisherId -eq '2p2nqsd0c76g0' | "
        "Select-Object -First 1 -ExpandProperty InstallLocation",
    ], timeout=5)
    if location and Path(location).is_absolute():
        cli = Path(location) / "app/resources/codex.exe"
        if cli.is_file():
            return cli
    return None


def _version(cli):
    output = _run([str(cli), "--version"], timeout=3)
    match = re.search(r"codex-cli (\d+)\.(\d+)\.(\d+)(-?)", output)
    if not match:
        return ()
    return (*map(int, match.groups()[:3]), not match[4])


@lru_cache(maxsize=1)
def discover_cli(local_app_data):
    # Discovery runs on the availability path. Probe once per backend startup.
    packaged = _installed_package_cli()
    legacy = None
    if local_app_data:
        root = Path(local_app_data) / "OpenAI/Codex/bin"
        legacy = max(root.glob("*/codex.exe"), key=lambda path: path.stat().st_mtime, default=None)
    if packaged and legacy and _version(legacy) > _version(packaged):
        return str(legacy)
    return str(packaged or legacy or "")


def model_rejected(message):
    return bool(re.search(
        r"\bmodel is not supported when using Codex with a ChatGPT account\b"
        r"|\b(?:unsupported_model|model_not_found)\b",
        str(message or ""), re.IGNORECASE,
    ))

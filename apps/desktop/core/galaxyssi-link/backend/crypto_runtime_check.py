"""Verify the deployed backend uses the crypto release tested with this build."""
from importlib.metadata import version
from pathlib import Path


def check():
    requirements = Path(__file__).with_name("requirements.txt").read_text(encoding="utf-8").splitlines()
    installed = version("cryptography")
    if f"cryptography=={installed}" not in requirements:
        raise RuntimeError(f"cryptography {installed} does not match backend/requirements.txt")

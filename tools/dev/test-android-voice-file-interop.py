"""Round-trip a synthetic voice task file via Android instrumentation and Desktop codecs.

ADB carries the test envelopes instead of a production broker. No paired session is used.
"""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def instrument(adb, reply=None):
    focus = subprocess.run([*adb, "shell", "dumpsys window | grep mCurrentFocus="],
                           stdout=subprocess.PIPE, check=True, timeout=30).stdout
    if not re.search(rb"mCurrentFocus=[^\n]*(?:com\.galaxyssi\.chat|com\.sec\.android\.app\.launcher)/", focus):
        raise RuntimeError("Return to GalaxySSI or the launcher before testing")
    command = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "class",
               "com.galaxyssi.chat.VoiceFileInteropDeviceTest#exchange"]
    if reply:
        command.extend(["-e", "voiceFixture", base64.urlsafe_b64encode(json.dumps(reply).encode()).decode()])
    run = subprocess.run([*command, "com.galaxyssi.chat.test/androidx.test.runner.AndroidJUnitRunner"],
                         capture_output=True, encoding="utf-8", errors="replace", check=True, timeout=90)
    if "OK (1 test)" not in run.stdout:
        raise RuntimeError("Device codec test failed: " + run.stdout[-1200:])
    if reply is None:
        match = re.search(r"INSTRUMENTATION_STATUS: voiceFixture=([a-zA-Z0-9+/=]+)", run.stdout)
        if not match:
            raise RuntimeError("No Android fixture in instrumentation output")
        return json.loads(base64.b64decode(match[1], validate=True))


def exchange(adb):
    from input_attachment_transfer import ingest_manifest, ingest_chunk, resolved_attachment_path
    from task_workspace import task_workspace
    from artifact_delivery import prepare_artifacts, artifact_chunk_payloads

    fixture = instrument(adb)
    scope = dict(client_route_id="a" * 22, conversation_id="synthetic-voice-chat",
                 task_id="synthetic-voice-task", turn_id="rtvoice-interop")
    ingest_manifest(fixture["manifest"], client_route_id=scope["client_route_id"])
    stored = ingest_chunk(fixture["chunk"], client_route_id=scope["client_route_id"])
    if not stored or stored.status != "stored":
        raise RuntimeError("Desktop did not accept all chunks")
    source = resolved_attachment_path(fixture["descriptor"], **scope)
    if not source or source.read_bytes() != b"abc":
        raise RuntimeError("Wrong input bytes or task scope")
    for key in scope:
        changed = {**scope, key: "b" * 22 if key == "client_route_id" else "wrong-id"}
        if resolved_attachment_path(fixture["descriptor"], **changed) is not None:
            raise RuntimeError(f"Attachment crossed the {key} boundary")
    changed_digest = {**fixture["descriptor"], "sha256": "0" * 64}
    if resolved_attachment_path(changed_digest, **scope) is not None:
        raise RuntimeError("Attachment resolved with another digest")
    output = task_workspace(scope["task_id"], "codex") / "outputs/reply.txt"
    output.write_bytes(source.read_bytes().upper())
    artifact, = prepare_artifacts(scope["task_id"], [{"relative_path": "outputs/reply.txt"}], strict=True)
    packet, = artifact_chunk_payloads(artifact, common=scope)
    instrument(adb, packet)
    print("Verified Android -> Desktop -> Android file content, task scope and receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--port", type=int, default=5037)
    args = parser.parse_args()
    sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "apps/desktop/core/galaxyssi-link/backend"))
    with tempfile.TemporaryDirectory() as root:
        os.environ["GALAXYSSI_WORKSPACE_ROOT"] = root
        os.environ["GALAXYSSI_STATE_DIR"] = str(Path(root) / "state")
        exchange([args.adb, "-P", str(args.port), "-s", args.serial])

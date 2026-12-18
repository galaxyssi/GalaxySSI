"""Offline checks of Android/Desktop source and their first-party release contracts."""
import re
import subprocess
import sys
from html.parser import HTMLParser
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
ANDROID = ROOT / "apps/android"
DESKTOP = ROOT / "apps/desktop"
ATTR = "{http://schemas.android.com/apk/res/android}"
PRIVATE_KEY = re.compile(rb"-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----[\r\n]+[A-Za-z0-9+/=]{32,}")
EXPORTED = {
    ("activity", ".StartupActivity"): None,
    ("activity", ".PhoneAssistantActivity"): None,
    ("activity", ".HealthConnectRationaleActivity"): None,
    ("activity-alias", ".HealthConnectPermissionUsageActivity"): "android.permission.START_VIEW_PERMISSION_USAGE",
    ("service", ".GalaxySSIInCallService"): "android.permission.BIND_INCALL_SERVICE",
    ("service", ".GalaxySSIAccessibilityService"): "android.permission.BIND_ACCESSIBILITY_SERVICE",
    ("service", ".GalaxySSINotificationListenerService"): "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
    ("receiver", ".GalaxySSIDeviceAdminReceiver"): "android.permission.BIND_DEVICE_ADMIN",
    # Dependencies in the merged release manifest also need explicit review on change.
    ("service", "androidx.health.platform.client.impl.sdkservice.HealthDataSdkService"): None,
    ("service", "androidx.work.impl.background.systemjob.SystemJobService"): "android.permission.BIND_JOB_SERVICE",
    ("receiver", "androidx.work.impl.diagnostics.DiagnosticsReceiver"): "android.permission.DUMP",
    ("receiver", "androidx.profileinstaller.ProfileInstallReceiver"): "android.permission.DUMP",
}


def check_files(folder):
    # Include new, untracked code in local runs; never read user profiles/build caches.
    names = subprocess.check_output(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", "."],
        cwd=folder,
    )
    seen = set()
    for name in names.decode("utf-8").split("\0"):
        path = folder / name
        if not name or path in seen or not path.is_file() or path.is_symlink():
            continue
        seen.add(path)
        if path.suffix.lower() in {".jks", ".keystore", ".p12", ".pfx"}:
            yield f"Review signing material: {path.relative_to(ROOT)}"
            continue
        with path.open("rb") as stream:
            tail = b""
            while block := stream.read(1024 * 1024):
                if PRIVATE_KEY.search(tail + block):
                    yield f"Review private-key material: {path.relative_to(ROOT)}"
                    break
                tail = block[-256:]
    print(f"{folder.relative_to(ROOT)}: {len(seen)} files")


def check_manifest(path):
    app = ElementTree.parse(path).getroot().find("application")
    if app.get(ATTR + "allowBackup") != "false" or any(
            app.get(ATTR + flag, "false") != "false" for flag in ("debuggable", "testOnly")):
        yield "Release backup/debug policy changed"
    for component in app:
        if component.tag not in {"service", "receiver", "provider", "activity", "activity-alias"}:
            continue
        name = component.get(ATTR + "name", "")
        if name.startswith("com.galaxyssi.chat."):
            name = name[len("com.galaxyssi.chat"):]
        if name == ".MainActivity" and component.get(ATTR + "exported") != "false":
            yield "MainActivity must remain internal in release"
        exported = component.get(ATTR + "exported")
        if exported == "false":
            continue
        if exported is None and component.find("intent-filter") is None:
            continue
        key = (component.tag, name)
        if exported != "true" or key not in EXPORTED or component.get(ATTR + "permission") != EXPORTED[key]:
            yield f"Review exported component and binding permission: {name}"


class DesktopPolicy(HTMLParser):
    def __init__(self):
        super().__init__()
        self.directives = {}

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if tag == "meta" and attributes.get("http-equiv", "").lower() == "content-security-policy":
            for rule in attributes["content"].split(";"):
                if rule.strip():
                    name, *values = rule.split()
                    self.directives.setdefault(name, values)


def check_desktop():
    policy = DesktopPolicy()
    policy.feed((DESKTOP / "src/renderer/index.html").read_text(encoding="utf-8"))
    for key in ("default-src", "script-src", "base-uri", "object-src", "frame-src", "form-action"):
        expected = "'self'" if key in {"default-src", "script-src"} else "'none'"
        if policy.directives.get(key) != [expected]:
            yield f"Review Desktop content security policy: {key}"


def check_signal():
    backend = DESKTOP / "core/galaxyssi-link/backend"
    versions = []
    for file, artifact in [(ANDROID / "app/build.gradle.kts", "android"),
                           (backend / "signal_sidecar/build.gradle.kts", "client")]:
        versions.append(re.findall(r'org\.signal:libsignal-' + artifact + r':(\d+\.\d+\.\d+)"',
                                   file.read_text(encoding="utf-8")))
    if len(versions[0]) != 1 or versions[0] != versions[1]:
        yield "Android and Desktop must pin the same libsignal version"


def main():
    errors = []
    for folder in [ANDROID, DESKTOP, *(ROOT / "apps" / name for name in ("shared", "ios", "watch", "ar-glasses"))]:
        if not folder.is_dir():
            continue
        errors.extend(check_files(folder))
    vendor = ANDROID / "third_party/llama.cpp"
    if (vendor / ".git").exists():
        errors.extend(check_files(vendor))
    errors.extend(check_signal())
    errors.extend(check_desktop())
    errors.extend(check_manifest(ANDROID / "app/src/main/AndroidManifest.xml"))
    if len(sys.argv) > 1:
        errors.extend(check_manifest(Path(sys.argv[1])))
    for error in errors:
        print(error)
    return int(bool(errors))


if __name__ == "__main__":
    sys.exit(main())

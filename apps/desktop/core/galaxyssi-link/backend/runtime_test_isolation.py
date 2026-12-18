"""Choose disposable app storage before test imports can initialize any singletons."""
import os
import sys
import tempfile
from pathlib import Path


def _test_process():
    entry = Path(sys.argv[0]).stem.lower() if sys.argv else ""
    args = getattr(sys, "orig_argv", ())
    return ("pytest" in sys.modules or entry in {"pytest", "py.test", "unittest"}
            or entry.startswith("test_") or entry.endswith("_test")
            or any(flag == "-m" and module in {"unittest", "pytest", "unittest.__main__"}
                   for flag, module in zip(args, args[1:])))


# Never reuse inherited Desktop paths, including when Codex launches tests from a live task.
# Child helpers inherit the isolated locations. Normal app/worker imports do not opt in.
TEST_ROOT = None
if _test_process():
    _temporary = tempfile.TemporaryDirectory(prefix="galaxyssi-tests-", ignore_cleanup_errors=True)
    TEST_ROOT = Path(_temporary.name)
    for _variable, _child in (("GALAXYSSI_STATE_DIR", "state"), ("GALAXYSSI_DATA_DIR", "pairing"),
                              ("GALAXYSSI_WORKSPACE_ROOT", "workspace"), ("CODEX_HOME", "codex"),
                              ("APPDATA", "roaming"), ("LOCALAPPDATA", "local"), ("HOME", "home")):
        (TEST_ROOT / _child).mkdir()
        os.environ[_variable] = str(TEST_ROOT / _child)
    os.environ["USERPROFILE"] = os.environ["HOME"]
    os.environ["GALAXYSSI_TEST_ROOT"] = str(TEST_ROOT)
    os.environ["GALAXYSSI_DATABASE_PATH"] = str(TEST_ROOT / "galaxyssi.db")
    os.environ["GALAXYSSI_LINK_PORT"] = "0"
    for _key in ("GALAXYSSI_CONFIG_PATH", "GALAXYSSI_SIGNAL_STORE_PATH", "GALAXYSSI_LINK_STORE_PATH",
                 "GALAXYSSI_LINK_STORAGE_KEY", "GALAXYSSI_LINK_TOKEN", "GALAXYSSI_DESKTOP_TASK_STREAM_TOKEN",
                 "GALAXYSSI_SOURCE_ROOT", "GALAXYSSI_DESKTOP_MANAGED", "GALAXYSSI_DISABLE_HERMES"):
        os.environ.pop(_key, None)
    os.environ["GALAXYSSI_DISABLE_EXTERNAL_SERVICES"] = "1"

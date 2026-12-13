import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import agent_gateway
import codex_desktop_runtime as runtime
from desktop_agent_runtime_server import AgentFaultDomainRegistry, DesktopAgentFaultIsolated


class DesktopRuntimeTests(unittest.TestCase):
    def setUp(self):
        runtime.discover_cli.cache_clear()
        self.addCleanup(runtime.discover_cli.cache_clear)
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.dict(os.environ, LOCALAPPDATA=str(root), GALAXYSSI_CODEX_CLI=""))
        self.old = root / "OpenAI/Codex/bin/old/codex.exe"
        self.old.parent.mkdir(parents=True)
        self.old.touch()
        self.package = root / "app/resources/codex.exe"
        self.package.parent.mkdir(parents=True)
        self.package.touch()
        self.probe = self.enterContext(patch.object(runtime, "_installed_package_cli", return_value=self.package))

    def test_prefers_current_installed_version_and_keeps_explicit_override(self):
        with patch.object(runtime, "_run", side_effect=lambda args, timeout:
                          "codex-cli 0.177.1" if args[0] == str(self.package) else "codex-cli 0.167.0-alpha.3.2"):
            for _ in range(2):
                self.assertEqual(str(self.package), agent_gateway._find_codex_desktop_cli())
            self.probe.assert_called_once()
            os.environ["GALAXYSSI_CODEX_CLI"] = str(self.old)
            self.assertEqual(str(self.old), agent_gateway._find_codex_desktop_cli())

    def test_refreshes_removed_package_without_restarting_desktop(self):
        with patch.object(runtime, "_version", return_value=(1, 2, 3, True)):
            self.assertEqual(str(self.package), agent_gateway._find_codex_desktop_cli())
            replacement = self.package.with_name("updated.exe")
            self.package.rename(replacement)
            self.probe.return_value = replacement
            for _ in range(2):
                self.assertEqual(str(replacement), agent_gateway._find_codex_desktop_cli())
            self.assertEqual(2, self.probe.call_count)

    def test_newer_standalone_cli_or_missing_store_package(self):
        with patch.object(runtime, "_run", side_effect=lambda args, timeout:
                          "codex-cli 0.177.1-alpha.3" if args[0] == str(self.package) else "codex-cli 0.177.1"):
            self.assertEqual(str(self.old), agent_gateway._find_codex_desktop_cli())
        runtime.discover_cli.cache_clear()
        self.probe.return_value = None
        self.assertEqual(str(self.old), agent_gateway._find_codex_desktop_cli())

    def test_rejected_selection_does_not_quarantine_codex_but_transport_failure_does(self):
        rejection = "The 'gpt-6.3-astra' model is not supported when using Codex with a ChatGPT account."
        state = {"status": "unavailable", "detail": rejection}
        with patch.object(agent_gateway, "_agent_runtime", {"codex": state}), \
                patch.object(agent_gateway, "_agent_runtime_loaded", True):
            self.assertEqual("ready", agent_gateway._agent_runtime_snapshot("codex")["status"])
            state["detail"] = "timeout"
            self.assertEqual("unavailable", agent_gateway._agent_runtime_snapshot("codex")["status"])
        registry = AgentFaultDomainRegistry(failure_threshold=1)
        registry.acquire("codex")
        registry.fail("codex", rejection)
        registry.acquire("codex")
        registry.fail("codex", "network timeout")
        with self.assertRaises(DesktopAgentFaultIsolated):
            registry.acquire("codex")

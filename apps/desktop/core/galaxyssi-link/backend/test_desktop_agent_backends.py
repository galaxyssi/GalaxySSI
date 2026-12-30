"""Offline end-to-end command and mobile discovery contracts; never run a user's CLI."""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import agent_config
import agent_gateway as gateway
import mqtt_bridge


class DesktopBackendTest(unittest.TestCase):
    commands = {
        "antigravity": ("agy acp", "agy -p {prompt}"),
        "grok": ("grok agent stdio", "grok -p {prompt}"),
        "claude": ("claude-agent-acp", "claude -p"),
    }

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(agent_config, "_config_path", return_value=self.root / "config.json"))
        self.enterContext(patch.object(gateway, "_agent_runtime_snapshot", return_value={}))
        self.enterContext(patch("acp_runtime.acp_runtime")).return_value.supports.return_value = False
        self.enterContext(patch.object(gateway, "desktop_agent_provider")).return_value.enumerate.return_value = []
        self.enterContext(patch("command_lookup.which", return_value=None))

    def test_config_and_missing_cli_status(self):
        defaults = agent_config.load_config()
        for key, (acp, cli) in self.commands.items():
            with self.subTest(key=key):
                self.assertEqual(acp, agent_config.acp_agent_runtime_config(key, defaults)["command"])
                self.assertEqual(cli, agent_config.command_for(key))
                self.assertEqual("needs_setup", gateway.agent_status(gateway.BASE_AGENTS[key], quick=True)["status"])
        self.assertFalse(agent_config.acp_agent_runtime_config("grok")["prewarm"])
        self.assertFalse(agent_config.acp_agent_runtime_config("antigravity")["prewarm"])

    def test_supervised_planning_discards_custom_execution_flags(self):
        for key, binary, flag, value in (
            ("grok", "grok", "--sandbox", "read-only"),
            ("antigravity", "agy", "--mode", "plan"),
        ):
            spec = gateway.BASE_AGENTS[key]
            command = gateway._plan_only_command(spec, [binary, "--custom-option", "-p", "{prompt}"])
            self.assertEqual(value, command[command.index(flag) + 1])
            self.assertNotIn("--custom-option", command)
            self.assertEqual(["-p", "{prompt}"], command[-2:])
            with self.assertRaises(RuntimeError):
                gateway._plan_only_command(spec, ["unknown-wrapper", "-p"])

    def test_print_mode_passes_user_text_once_and_preserves_unicode(self):
        sample = '你好，检查 "a & b" | %PATH%\n第二行; $input'
        script = (
            "import sys; data=sys.argv[2].encode() if len(sys.argv)>2 else sys.stdin.buffer.read(); "
            "assert sys.argv[1]=='-p' and len(sys.argv) in (2,3); "
            "sys.stdout.buffer.write(b'received:'+data)"
        )
        with (
            patch("task_workspace.task_workspace", return_value=self.root),
            patch("host_execution_config_guard.HostExecutionConfigGuard.begin") as guard,
        ):
            guard.return_value.finish.return_value = ()
            for key in self.commands:
                with self.subTest(key=key):
                    spec = gateway.BASE_AGENTS[key]
                    command = gateway._command_for(spec)
                    args = [sys.executable, "-c", script, *command[1:]]
                    response = gateway._run_cli_agent_process(
                        spec, args, sample, original_text=sample, task_id="", conversation_id="",
                        response_language="", restricted_workspace=True, working_directory=self.root,
                    )
                    self.assertEqual("received:" + sample, response)

    def test_mobile_advertisement_keeps_backend_and_machine_distinct(self):
        with (
            patch.object(gateway, "_quick_agent_available", return_value=(True, "Detected")),
            patch.object(mqtt_bridge, "get_signal_bundle", return_value={"identityKeySha256": "fp"}),
            patch.object(mqtt_bridge, "desktop_name", return_value="Lab"),
            patch.object(mqtt_bridge, "get_client", return_value=None),
            patch.object(mqtt_bridge, "connector_diagnostics") as diagnostics,
            patch("agent_reputation_ledger.agent_reputation_ledger", return_value=None),
        ):
            diagnostics.return_value = {"agents": [
                gateway.agent_status(gateway.BASE_AGENTS[key], quick=True) for key in self.commands
            ]}
            for pc in ("desktop_a", "desktop_b"):
                with patch.object(mqtt_bridge, "desktop_id", return_value=pc):
                    for detailed in (True, False):
                        rows = mqtt_bridge.mobile_connector_agents("test-route", detailed=detailed)
                        self.assertEqual({pc + ":" + key for key in self.commands}, {row["id"] for row in rows})
                        for row in rows:
                            self.assertEqual("ready", row["status"])
                            self.assertEqual(row["agent_id"], mqtt_bridge._agent_id_from_contact(row["id"]))
                            self.assertNotIn("configured_command", row)
                            self.assertNotIn("api_key", row)

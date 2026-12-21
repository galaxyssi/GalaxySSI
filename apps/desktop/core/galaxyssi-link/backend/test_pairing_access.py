from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from pairing_access import (
    AGENT_CHAT,
    DESKTOP_CONTROL,
    DESKTOP_EXECUTOR,
    DESKTOP_EXTERNAL_FILES,
    DESKTOP_NATIVE_TOOLS,
    EXECUTOR_FULL,
    RESTRICTED,
    apply_restricted_agent_boundary,
    grant_binding,
    grant_for_executor,
    has_scope,
    has_full_executor,
    normalize_grant,
)


class PairingAccessTests(unittest.TestCase):
    def test_missing_revoked_or_unpaired_records_never_authorize_operations(self):
        granted = {"access": grant_for_executor(True)}
        self.assertTrue(has_full_executor(granted))
        for client in (None, {}, dict(granted, revoked=True), dict(granted, revoked_at=100),
                       dict(granted, paired=False)):
            self.assertFalse(has_full_executor(client))
            self.assertFalse(has_scope(client, AGENT_CHAT))

    def test_inconsistent_or_unknown_grants_never_enable_desktop_execution(self):
        grant = grant_for_executor(True)
        for invalid in (dict(grant, contract_version="unknown"), dict(grant, version=True),
                        dict(grant, version=2), dict(grant, issued_at="bad"),
                        dict(grant, scopes=dict.fromkeys(grant["scopes"])),
                        dict(grant, scopes=grant["scopes"] + ["unknown"]), None):
            self.assertFalse(has_full_executor({
                "access": invalid, "access_profile": DESKTOP_EXECUTOR, "access_scopes": grant["scopes"]
            }))

    def test_full_executor_grant_contains_every_desktop_scope(self) -> None:
        grant = grant_for_executor(True, issued_at_millis=100)

        self.assertEqual(DESKTOP_EXECUTOR, grant["profile"])
        self.assertTrue(grant["desktop_executor"])
        self.assertIn(EXECUTOR_FULL, grant["scopes"])
        self.assertIn(DESKTOP_CONTROL, grant["scopes"])
        self.assertIn(DESKTOP_NATIVE_TOOLS, grant["scopes"])
        self.assertIn(DESKTOP_EXTERNAL_FILES, grant["scopes"])
        self.assertNotIn("desktop.approval.bypass", grant["scopes"])

    def test_partial_or_self_asserted_executor_grant_fails_closed(self) -> None:
        grant = normalize_grant({
            "profile": DESKTOP_EXECUTOR,
            "desktop_executor": True,
            "scopes": ["agent.chat", "agent.attachments.explicit", EXECUTOR_FULL],
        })

        self.assertEqual(RESTRICTED, grant["profile"])
        self.assertFalse(grant["desktop_executor"])
        self.assertNotIn(EXECUTOR_FULL, grant["scopes"])

    def test_grant_binding_changes_when_the_pairing_consent_changes(self) -> None:
        first = {"access": grant_for_executor(True, issued_at_millis=100)}
        same = {"access": grant_for_executor(True, issued_at_millis=100)}
        replacement = {"access": grant_for_executor(True, issued_at_millis=101)}

        self.assertEqual(grant_binding(first), grant_binding(same))
        self.assertNotEqual(grant_binding(first), grant_binding(replacement))

    def test_restricted_prompt_removes_external_paths_but_keeps_task_workspace(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory).resolve()
            allowed = workspace / "downloads" / "input" / "brief.txt"
            prompt = (
                f'Use "{allowed}" and read '
                '"C:\\Users\\agent\\Documents\\private.txt".'
            )

            bounded = apply_restricted_agent_boundary(prompt, workspace)

        self.assertIn(str(allowed), bounded)
        self.assertNotIn("private.txt", bounded)
        self.assertIn("[blocked external Desktop path]", bounded)
        self.assertIn("External Desktop path references removed from this request: 1", bounded)


if __name__ == "__main__":
    unittest.main()

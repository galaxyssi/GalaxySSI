import os
import unittest
from unittest.mock import patch

from agent_invocation_profiles import (
    AgentInvocationSelection,
    effective_agent_invocation,
    effective_agent_model,
    invocation_profile_for,
    requested_agent_invocation,
)


class AgentInvocationProfileTests(unittest.TestCase):
    def test_codex_profile_uses_configured_command_model_and_all_efforts(self):
        profile = invocation_profile_for(
            "codex",
            ["codex", "exec", "--model", "gpt-5.6-sol", "-"],
        )

        self.assertEqual("gpt-5.6-sol", profile.default_model)
        self.assertEqual(
            (
                "gpt-6.3-astra",
                "gpt-6.2-astra",
                "gpt-6.2-sol",
                "gpt-6.1-terra",
                "gpt-6-astra",
                "gpt-6-sol",
                "gpt-6-luna",
                "gpt-5.6-sol",
                "gpt-5.6-terra",
                "gpt-5.6-luna",
                "gpt-5.5",
            ),
            profile.models,
        )
        self.assertEqual(("low", "medium", "high", "xhigh"), profile.reasoning_efforts)
        self.assertEqual(
            "\u590d\u6742\u7f16\u7801\u4e0e\u957f\u671f\u4efb\u52a1",
            next(entry["description"] for entry in profile.public()["models"] if entry["id"] == "gpt-5.6-sol"),
        )

    def test_codex_additional_models_are_advertised_without_duplicates(self):
        with patch.dict(
            os.environ,
            {"GALAXYSSI_CODEX_MODELS": "gpt-5.6-sol,gpt-5.6-sol-fast"},
        ):
            profile = invocation_profile_for(
                "codex",
                ["codex", "exec", "--model", "gpt-5.6-sol", "-"],
            )

        self.assertEqual(1, profile.models.count("gpt-5.6-sol"))
        self.assertEqual("gpt-5.6-sol-fast", profile.models[-1])
        self.assertEqual(len(profile.models), len(set(profile.models)))

    def test_gpt6_models_are_selectable_and_preserved_for_image_input(self):
        command = ["codex", "exec", "--model", "gpt-5.6-sol", "-"]
        for model in ("gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-astra", "gpt-6-sol", "gpt-6-luna"):
            for effort in ("auto", "low", "medium", "high", "xhigh"):
                with self.subTest(model=model, effort=effort):
                    selection = requested_agent_invocation(
                        "codex", {"model_id": model, "reasoning_effort": effort}, command)
                    self.assertEqual(model, selection.model_id)
                    self.assertEqual("" if effort == "auto" else effort, selection.reasoning_effort)
                    self.assertEqual(selection, effective_agent_invocation(
                        "codex", selection, has_image_input=True))

    def test_removed_gpt54_models_cannot_reappear_from_saved_configuration(self):
        for model in ("gpt-5.4", "gpt-5.4-mini"):
            with self.subTest(model=model), patch.dict(os.environ, {"GALAXYSSI_CODEX_MODELS": model}):
                command = ["codex", "--model", model]
                profile = invocation_profile_for("codex", command)
                self.assertNotIn(model, profile.models)
                self.assertEqual("gpt-5.6-sol", profile.default_model)
                self.assertEqual("gpt-5.6-sol", requested_agent_invocation(
                    "codex", {"model_id": model}, command).model_id)
                self.assertEqual("gpt-5.6-sol", effective_agent_model(
                    "codex", model, has_image_input=False))

    def test_known_codex_default_does_not_change_catalog_order(self):
        for model in ("gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6-astra", "gpt-6-sol", "gpt-6-luna", "gpt-5.6-sol", "gpt-5.5"):
            with self.subTest(model=model):
                profile = invocation_profile_for("codex", ["codex", "--model", model])
                self.assertEqual(model, profile.default_model)
                self.assertEqual(("gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra"), profile.models[:4])

    def test_astra_catalog_preserves_defaults_and_deduplicates_configuration(self):
        self.assertEqual("gpt-5.6-sol", invocation_profile_for("codex", []).default_model)
        with patch.dict(os.environ, {"GALAXYSSI_CODEX_MODELS": "gpt-6-astra,gpt-6-astra"}):
            profile = invocation_profile_for("codex", ["codex", "--model", "gpt-6-astra"])
        self.assertEqual("gpt-6-astra", profile.default_model)
        self.assertEqual(1, profile.models.count("gpt-6-astra"))
        public = profile.public()
        model = next(value for value in public["models"] if value["id"] == "gpt-6-astra")
        self.assertIn("Astra", model["description"])

    def test_claude_profile_advertises_models_without_reasoning_effort(self):
        profile = invocation_profile_for("claude", ["claude", "-p"])

        self.assertEqual("best", profile.default_model)
        self.assertEqual(("best", "claude-fable-5-2", "claude-opus-5-5",
                          "claude-sonnet-5-5", "claude-haiku-5-5"), profile.models[:5])
        self.assertIn("opusplan", profile.models)
        self.assertEqual((), profile.reasoning_efforts)

    def test_saved_claude_model_ids_keep_their_versions_without_duplicate_rows(self):
        profile = invocation_profile_for("claude", ["claude", "-p"])
        aliases = profile.public()["model_aliases"]
        self.assertEqual(4, len(aliases))
        for saved, canonical in aliases.items():
            with self.subTest(saved=saved), patch.dict(os.environ, {"GALAXYSSI_CLAUDE_MODELS": saved}):
                self.assertNotIn(saved, profile.models)
                self.assertIn(canonical, profile.models)
                self.assertEqual(canonical, requested_agent_invocation(
                    "claude", {"model_id": saved}, ["claude", "-p"]).model_id)
                self.assertEqual(canonical, requested_agent_invocation(
                    "claude", None, ["claude", "--model", saved]).model_id)

    def test_claude_selected_model_is_validated_without_reasoning(self):
        selection = requested_agent_invocation(
            "claude",
            {"model_id": "opus[1m]", "reasoning_effort": "auto"},
            ["claude", "-p"],
        )

        self.assertEqual("opus[1m]", selection.model_id)
        self.assertEqual("", selection.reasoning_effort)

    def test_selected_model_and_extra_high_effort_are_validated(self):
        selection = requested_agent_invocation(
            "codex",
            {"model_id": "gpt-5.6-sol", "reasoning_effort": "xhigh"},
            ["codex", "exec", "--model", "gpt-5.6-sol", "-"],
        )

        self.assertEqual("gpt-5.6-sol", selection.model_id)
        self.assertEqual("xhigh", selection.reasoning_effort)

    def test_unadvertised_model_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "not advertised"):
            requested_agent_invocation(
                "codex",
                {"model_id": "unknown-model", "reasoning_effort": "high"},
                ["codex", "exec", "--model", "gpt-5.6-sol", "-"],
            )

    def test_automatic_effort_keeps_desktop_policy(self):
        selection = requested_agent_invocation(
            "codex",
            {"model_id": "gpt-5.6-sol", "reasoning_effort": "auto"},
            ["codex", "exec", "--model", "gpt-5.6-sol", "-"],
        )

        self.assertEqual("", selection.reasoning_effort)

    def test_retired_codex_image_turn_uses_current_default(self):
        self.assertEqual(
            "gpt-5.6-sol",
            effective_agent_model(
                "codex",
                "gpt-5.3-codex-spark",
                has_image_input=True,
            ),
        )

    def test_retired_codex_preserves_requested_reasoning(self):
        requested = AgentInvocationSelection(
            model_id="gpt-5.3-codex-spark",
            reasoning_effort="xhigh",
        )

        effective = effective_agent_invocation(
            "codex",
            requested,
            has_image_input=True,
        )

        self.assertEqual("gpt-5.6-sol", effective.model_id)
        self.assertEqual("xhigh", effective.reasoning_effort)
        self.assertEqual("gpt-5.3-codex-spark", requested.model_id)
        self.assertEqual("xhigh", requested.reasoning_effort)

    def test_retired_codex_text_turn_uses_current_default(self):
        self.assertEqual(
            "gpt-5.6-sol",
            effective_agent_model(
                "codex",
                "gpt-5.3-codex-spark",
                has_image_input=False,
            ),
        )

    def test_retired_command_and_environment_cannot_restore_catalog_entry(self):
        for args in (["--model", "gpt-5.3-codex-spark"], ["--model=GPT-5.3-CODEX-SPARK"]):
            with self.subTest(args=args), patch.dict(os.environ, {
                "GALAXYSSI_CODEX_MODELS": "gpt-5.3-codex-spark,GPT-5.3-CODEX-SPARK,gpt-custom"
            }):
                command = ["codex", "exec", *args, "-"]
                profile = invocation_profile_for("codex", command)
                self.assertFalse(any("spark" in model.lower() for model in profile.models))
                self.assertEqual("gpt-5.6-sol", profile.default_model)
                self.assertIn("gpt-custom", profile.models)
                self.assertEqual("gpt-5.6-sol", requested_agent_invocation("codex", None, command).model_id)

    def test_retired_saved_selection_uses_configured_available_default(self):
        selected = requested_agent_invocation("codex", {
            "model_id": " GPT-5.3-CODEX-SPARK ", "reasoning_effort": "xhigh"
        }, ["codex", "--model", "gpt-6-astra"])
        self.assertEqual(AgentInvocationSelection("gpt-6-astra", "xhigh"), selected)

    def test_available_command_without_explicit_selection_is_not_changed(self):
        self.assertEqual(AgentInvocationSelection(), requested_agent_invocation(
            "codex", None, ["codex", "--model", "gpt-6-astra"]))

    def test_non_codex_image_turn_does_not_override_provider_model(self):
        self.assertEqual(
            "best",
            effective_agent_model("claude", "best", has_image_input=True),
        )


if __name__ == "__main__":
    unittest.main()

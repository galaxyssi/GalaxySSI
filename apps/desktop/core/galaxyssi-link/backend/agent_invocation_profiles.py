"""Validated per-Agent model and reasoning configuration."""
from __future__ import annotations

import os
import re
from dataclasses import dataclass
from typing import Mapping, Sequence


MODEL_ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:/\[\]-]{0,127}$")
CODEX_REASONING_EFFORTS = ("low", "medium", "high", "xhigh")
DEFAULT_CODEX_MODEL = "gpt-5.6-sol"
RETIRED_CODEX_MODELS = frozenset({"gpt-5.3-codex-spark", "gpt-5.4", "gpt-5.4-mini"})
CODEX_MODELS = (
    ("gpt-6.3-astra", "GPT-6.3 Astra"),
    ("gpt-6.2-astra", "GPT-6.2 Astra"),
    ("gpt-6.2-sol", "GPT-6.2 Sol"),
    ("gpt-6.1-terra", "GPT-6.1 Terra"),
    ("gpt-6-astra", "GPT-6 Astra\uff0c\u590d\u6742\u63a8\u7406\u3001\u7f16\u7801\u4e0e\u591a\u6b65\u9aa4\u4efb\u52a1"),
    ("gpt-6-sol", "GPT-6 Sol\uff0c\u7f16\u7801\u4e0e Agent \u5de5\u4f5c\u6d41"),
    ("gpt-6-luna", "GPT-6 Luna\uff0c\u5feb\u901f\u3001\u9ad8\u6548\u7684\u65e5\u5e38\u4efb\u52a1"),
    ("gpt-5.6-sol", "\u590d\u6742\u7f16\u7801\u4e0e\u957f\u671f\u4efb\u52a1"),
    ("gpt-5.6-terra", "\u80fd\u529b\u3001\u901f\u5ea6\u3001\u6210\u672c\u5747\u8861"),
    ("gpt-5.6-luna", "\u5feb\u901f\u3001\u4f4e\u6210\u672c"),
    ("gpt-5.5", "\u590d\u6742\u7f16\u7801\u3001\u7814\u7a76\u548c\u901a\u7528\u4efb\u52a1"),
)
CLAUDE_MODELS = (
    ("best", "Claude Code alias for Opus"),
    ("claude-fable-5-2", "Claude Fable 5.2"),
    ("claude-opus-5-5", "Claude Opus 5.5"),
    ("claude-sonnet-5-5", "Claude Sonnet 5.5"),
    ("claude-haiku-5-5", "Claude Haiku 5.5"),
    ("opusplan", "Opus \u89c4\u5212\uff0cSonnet \u6267\u884c"),
    ("opus[1m]", "Opus\uff0c100 \u4e07\u4e0a\u4e0b\u6587"),
    ("sonnet[1m]", "Sonnet\uff0c100 \u4e07\u4e0a\u4e0b\u6587"),
    ("claude-fable-5", "Claude Fable 5"),
    ("claude-opus-5", "Claude Opus 5"),
    ("claude-sonnet-5", "Claude Sonnet 5"),
    ("claude-haiku-4-5-20251001", "Claude Haiku 4.5"),
)
CLAUDE_MODEL_ALIASES = {
    "fableclaude-fable-5": "claude-fable-5",
    "opusclaude-opus-5": "claude-opus-5",
    "sonnetclaude-sonnet-5": "claude-sonnet-5",
    "haikuclaude-haiku-4-5-20251001": "claude-haiku-4-5-20251001",
}


@dataclass(frozen=True)
class AgentInvocationProfile:
    agent_id: str
    default_model: str = ""
    models: tuple[str, ...] = ()
    reasoning_efforts: tuple[str, ...] = ()
    model_descriptions: tuple[tuple[str, str], ...] = ()

    @property
    def configurable(self) -> bool:
        return bool(self.models or self.reasoning_efforts)

    def public(self) -> dict:
        descriptions = dict(self.model_descriptions)
        return {
            "default_model": self.default_model,
            "models": [
                {
                    "id": model,
                    "display_name": model,
                    "description": descriptions.get(model, ""),
                }
                for model in self.models
            ],
            "reasoning_efforts": list(self.reasoning_efforts),
            **({"model_aliases": CLAUDE_MODEL_ALIASES.copy()} if self.agent_id == "claude" else {}),
        }


@dataclass(frozen=True)
class AgentInvocationSelection:
    model_id: str = ""
    reasoning_effort: str = ""


def effective_agent_invocation(
    agent_id: str,
    selection: AgentInvocationSelection,
    *,
    has_image_input: bool,
) -> AgentInvocationSelection:
    """Return a per-turn invocation without mutating the saved conversation choice."""
    clean_agent_id = str(agent_id or "").strip().casefold()
    if (
        clean_agent_id == "codex"
        and selection.model_id.strip().casefold() in RETIRED_CODEX_MODELS
    ):
        return AgentInvocationSelection(
            model_id=DEFAULT_CODEX_MODEL,
            reasoning_effort=selection.reasoning_effort,
        )
    return selection


def effective_agent_model(
    agent_id: str,
    model_id: str,
    *,
    has_image_input: bool,
) -> str:
    """Normalize legacy selections for both text and image turns."""
    return effective_agent_invocation(
        agent_id,
        AgentInvocationSelection(model_id=str(model_id or "").strip()),
        has_image_input=has_image_input,
    ).model_id


def invocation_profile_for(
    agent_id: str,
    command: Sequence[str] | None,
) -> AgentInvocationProfile:
    clean_agent_id = str(agent_id or "").strip().casefold()
    command_model = _canonical_model(clean_agent_id, _command_model(command))
    catalog = {
        "codex": CODEX_MODELS,
        "claude": CLAUDE_MODELS,
    }.get(clean_agent_id, ())
    configured_models = tuple(_canonical_model(clean_agent_id, model) for model in _configured_models(clean_agent_id))
    catalog_ids = tuple(model_id for model_id, _ in catalog)
    models = _unique_valid_models((
        # A configured default must not move a known Codex model to the top.
        "" if clean_agent_id == "codex" and command_model in catalog_ids else command_model,
        *catalog_ids,
        *configured_models,
    ))
    if clean_agent_id == "codex":
        models = tuple(model for model in models if model.casefold() not in RETIRED_CODEX_MODELS)
    if clean_agent_id not in {"codex", "claude"}:
        return AgentInvocationProfile(agent_id=clean_agent_id)
    default_model = (
        command_model
        if command_model in models
        else (DEFAULT_CODEX_MODEL if clean_agent_id == "codex" else
              ("best" if clean_agent_id == "claude" and "best" in models else (models[0] if models else "")))
    )
    return AgentInvocationProfile(
        agent_id=clean_agent_id,
        default_model=default_model,
        models=models,
        reasoning_efforts=(CODEX_REASONING_EFFORTS if clean_agent_id == "codex" else ()),
        model_descriptions=tuple(catalog),
    )


def requested_agent_invocation(
    agent_id: str,
    value: object,
    command: Sequence[str] | None,
) -> AgentInvocationSelection:
    if not isinstance(value, Mapping):
        clean_agent_id = str(agent_id).strip().casefold()
        configured_model = _command_model(command)
        retired_codex = clean_agent_id == "codex" and configured_model.casefold() in RETIRED_CODEX_MODELS
        if retired_codex or configured_model != _canonical_model(clean_agent_id, configured_model):
            return AgentInvocationSelection(model_id=invocation_profile_for(agent_id, command).default_model)
        return AgentInvocationSelection()
    profile = invocation_profile_for(agent_id, command)
    requested_model = _canonical_model(profile.agent_id, str(value.get("model_id") or "").strip())
    if profile.agent_id == "codex" and requested_model.casefold() in RETIRED_CODEX_MODELS:
        requested_model = profile.default_model
    requested_effort = str(value.get("reasoning_effort") or "").strip().casefold()
    if requested_effort == "auto":
        requested_effort = ""
    if requested_model:
        if not MODEL_ID_PATTERN.fullmatch(requested_model):
            raise ValueError("Agent model id is invalid")
        if requested_model not in profile.models:
            raise ValueError(f"Agent model is not advertised by {agent_id}: {requested_model}")
    if requested_effort and requested_effort not in profile.reasoning_efforts:
        raise ValueError(
            f"Agent reasoning effort is not supported by {agent_id}: {requested_effort}"
        )
    if (requested_model or requested_effort) and not profile.configurable:
        raise ValueError(f"Agent does not expose configurable invocation options: {agent_id}")
    return AgentInvocationSelection(
        model_id=requested_model or profile.default_model,
        reasoning_effort=requested_effort,
    )


def _canonical_model(agent_id: str, model_id: str) -> str:
    return CLAUDE_MODEL_ALIASES.get(model_id, model_id) if agent_id == "claude" else model_id


def _configured_models(agent_id: str) -> tuple[str, ...]:
    if not agent_id:
        return ()
    raw = os.environ.get(f"GALAXYSSI_{agent_id.upper().replace('-', '_')}_MODELS", "")
    return tuple(part.strip() for part in re.split(r"[,;]", raw) if part.strip())


def _command_model(command: Sequence[str] | None) -> str:
    values = [str(value or "").strip() for value in command or ()]
    for index, value in enumerate(values):
        if value.startswith("--model="):
            candidate = value.partition("=")[2]
            return candidate if MODEL_ID_PATTERN.fullmatch(candidate) else ""
        if value in {"--model", "-m"} and index + 1 < len(values):
            candidate = values[index + 1]
            return candidate if MODEL_ID_PATTERN.fullmatch(candidate) else ""
    return ""


def _unique_valid_models(values: Sequence[str]) -> tuple[str, ...]:
    result: list[str] = []
    for value in values:
        clean = str(value or "").strip()
        if clean and MODEL_ID_PATTERN.fullmatch(clean) and clean not in result:
            result.append(clean)
    return tuple(result)

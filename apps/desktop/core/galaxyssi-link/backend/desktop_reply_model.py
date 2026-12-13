"""Collect only model IDs and effort from the successful Desktop adapter call."""
from contextlib import contextmanager
from contextvars import ContextVar

from agent_invocation_profiles import CODEX_REASONING_EFFORTS, MODEL_ID_PATTERN, _command_model


_capture = ContextVar("desktop_reply_model", default=None)


def _effort_options(command):
    for index, arg in enumerate(command):
        if arg == "--":
            break
        prefix = "--config=" if arg.startswith("--config=") else ""
        if prefix or (index and command[index - 1] in ("-c", "--config")):
            key, _, value = arg[len(prefix):].partition("=")
            if key.strip() == "model_reasoning_effort":
                yield index, prefix, value.strip().strip("\"'")


def command_effort(command):
    options = list(_effort_options(command))
    effort = options[-1][2] if options else ""
    return effort if effort in CODEX_REASONING_EFFORTS else ""


def apply_command_effort(command, effort):
    args = list(command)
    value = f'model_reasoning_effort="{effort}"'
    options = list(_effort_options(args))
    for index, prefix, _ in options:
        args[index] = prefix + value
    if not options and _capture.get() is not None and args[1:2] == ["exec"]:
        args[2:2] = ["-c", value]
    return args


@contextmanager
def capture_reply_model():
    receipt = {}
    token = _capture.set(receipt)
    try:
        yield receipt
    finally:
        _capture.reset(token)


def observe(model, effort="", *, source="dispatch"):
    receipt = _capture.get()
    if receipt is None:
        return
    receipt.clear()
    if isinstance(model, str) and MODEL_ID_PATTERN.fullmatch(model):
        receipt.update(model=model, source=source)
    if effort in CODEX_REASONING_EFFORTS:
        receipt["effort"] = effort


def observe_command(command):
    if _capture.get() is not None:
        observe(_command_model(command), command_effort(command))


def observe_http(payload, result):
    if _capture.get() is None or not isinstance(result, dict):
        return
    reasoning = result.get("reasoning")
    effort = reasoning.get("effort") if isinstance(reasoning, dict) else ""
    model = result.get("model")
    observe(model or payload.get("model"), effort, source="provider" if model else "dispatch")

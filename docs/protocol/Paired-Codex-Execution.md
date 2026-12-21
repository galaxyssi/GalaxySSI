# Paired Codex execution

An ordinary Android Agent turn can use the selected desktop Codex as its
executor. This is distinct from asking Codex for a phone action plan and
from the per-call [realtime voice handoff](Realtime-Voice-Handoff.md).

Use the existing encrypted text task envelope with:

| Field | Value |
| --- | --- |
| `connector_task_mode` | `paired_codex_execute_v1` |
| `execution_mode` | `auto_complete` |
| `content` | The original submitted text, without phone planner instructions |
| `contact_id` | The paired Codex destination |
| `conversation_id`, `turn_id`, `task_id` | The originating chat, turn and stable task identity |
| `agent_invocation` | Selected model and reasoning effort, when specified |

Android matches the submitted text against the turn receipt and checks the
paired desktop identity again before dispatch. Retries reuse the source
message ID. No phone tool history, screen observation or automatic attachment
is appended. This mode does not apply to phone operations, team requests,
private report processing or plan-only turns.

Desktop requires an authenticated Signal request, the paired device's current
executor grant and a Codex target. The mode is not a grant. Desktop derives a
separate Codex session from the paired device and conversation so that follow-ups
can use the same execution context without reusing a restricted planner thread.
It passes the request to Codex with the desktop profile's available apps and
tools. A missing account connection or tool permission is not supplied by the
relay. Results use the original client conversation and task identifiers.

Upgrade both endpoints together. Unmarked phone requests retain their existing
behavior; a planner request is never promoted based on its text.

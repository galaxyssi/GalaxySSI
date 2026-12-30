# Remote Codex follow-ups

On the existing paired Remote Codex channel, `op: "steer"` adds text to
one running Codex turn. It is a write, not a history request or a new
conversation. It uses a fresh `request_id`, the current catalog and
nonempty `text`. Do not attach a branch override.

- For an observed turn, send `thread` and `expected_turn`.
- For a turn just submitted from the phone, `parent_request` identifies the
  original writer in the same pairing and catalog. Desktop can wait for its
  turn ID; any supplied thread or turn ID must match that writer.

Desktop claims the request once and rechecks authorization and turn
ownership before steering. Follow-ups bypass the original writer's FIFO.
`received` acknowledges receipt only. `steered` with `turn_id` acknowledges
the live update, not completion of the task. On `steer_stale` or
`steer_unavailable`, do not enqueue the text as a new prompt or retry it
against a different turn. Preserve unconfirmed input for review.

The original command remains the receipt anchor. For interactive turns
the final reply must follow the last user input. Ordinary noninteractive
verification still requires a single user message.

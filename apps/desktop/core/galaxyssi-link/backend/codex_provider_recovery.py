"""Bound retries of a failed provider connection, not the lifetime of useful work."""
from dataclasses import dataclass, field


@dataclass
class ProviderRecovery:
    started: float | None = None
    error: str = ""
    terminal: bool = False
    budget_seconds: float = 120.0
    history_ready: bool = True
    _seen_items: set[tuple[str, str]] = field(default_factory=set, init=False, repr=False)

    def remember_history(self, turn_id, items):
        """A thread snapshot can establish prior identities, never provider recovery."""
        if isinstance(items, list):
            self._seen_items.update((turn_id, item["id"]) for item in items if isinstance(item, dict)
                                    and isinstance(item.get("id"), str) and item["id"].strip())
            self.history_ready = True

    def observe_item(self, turn_id, method, params, *, owned, request):
        if not method.startswith("item/"):
            return
        item = params.get("item") or {}
        if not isinstance(item, dict):
            return
        identity = params.get("callId") if method == "item/tool/call" else item.get("id") or params.get("itemId")
        if not isinstance(identity, str) or not identity.strip() or (turn_id, identity) in self._seen_items:
            return
        # Remember IDs even before an outage and on output/completion before a delayed start.
        self._seen_items.add((turn_id, identity))
        if not owned or not self.history_ready or self.started is None:
            return
        if method == "item/tool/call" and request and isinstance(params.get("tool"), str) and params["tool"].strip():
            self.recovered()
        elif (method == "item/started" and not request and item.get("id") == identity
              and item.get("status") in (None, "inProgress")):
            kind = item.get("type")
            if kind in ("dynamicToolCall", "mcpToolCall", "webSearch", "fileChange") or (
                    kind == "commandExecution" and item.get("source") == "agent"
                    and item.get("exitCode") is None and not item.get("aggregatedOutput")):
                self.recovered()

    def observe(self, params: dict, now: float):
        error = params.get("error")
        if not isinstance(error, dict) or not isinstance(params.get("willRetry"), bool):
            return
        if self.started is None:
            self.started = now
        self.error = str(error.get("message") or "Codex provider connection failed")[:1600]
        self.terminal = self.terminal or not params["willRetry"]

    def recovered(self):
        if not self.terminal:
            self.started, self.error = None, ""

    def expired(self, now: float) -> bool:
        return self.terminal or self.started is not None and now - self.started >= self.budget_seconds

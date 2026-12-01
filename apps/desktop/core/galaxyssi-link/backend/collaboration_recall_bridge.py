"""On-demand, authenticated, task-bound read-only recall from the originating phone."""
from __future__ import annotations

import json
import hashlib
import logging
import math
import threading
import time
import uuid
from collections import Counter
from dataclasses import dataclass, field

from agent_task_recovery_query import IDENTITY_FIELDS, TASK_FIELDS
from collaboration_transport_feedback import ExchangeObservations, PublicationRejected, ResponseUnconfirmed
from collaboration_retry_timing import ResponseRetryTiming

TOOL = "collaboration_recall"
REQUEST = "collaboration_recall_request"
RESPONSE = "collaboration_recall_result"
CONTRACT = "galaxyssi.collaboration-recall/2"
ACTIVE = frozenset({"starting", "running", "recovering"})
RETRY_INITIAL_SECONDS = 2.0
RETRY_MAX_SECONDS = 8.0
AUTHORIZE_TIMEOUT_SECONDS = 12.0
AUTHORIZE_MAX_PUBLISHES = 3
GENERATION_NOT_READY = "generation_not_ready"
RECOVERY_PROBE_DELAYS = (0.0, 0.3, 0.7)
log = logging.getLogger(__name__)
RULE_TOPICS = ("catalog", "all", "foundation", "learning", "procedures", "transfer", "innovation",
               "team_invention", "prediction", "tools", "workflows", "retention", "self_research", "coordination")
NUMERIC_CASE_FILTERS = ("failed", "all", "domain_error", "improved", "regressed", "error_reduced",
                        "error_increased", "domain_recovered", "domain_failed")


def tool_spec():
    return {"type": "function", "name": TOOL, "description": (
        "Read already saved collaboration goal/context, workspace versions or original evidence. "
        "The host binds this to your current member assignment; never supply group/member/dispatch IDs. "
        "Use mode=goal_contract with optional section=goal, criteria, source or context:<exact section name> "
        "and cursor='' to recover omitted material directly. Keep section unchanged while following next_cursor until null; "
        "null ends that section, not the full snapshot. Omit section to browse all pinned material. "
        "Use mode=workspace to browse exact revisions, then object_id/revision/offset to read them. "
        "Use mode=source_access with exact workspace object_id/revision/sha256 and optional cursor to inspect direct parent and tool-evidence availability. "
        "Follow next_cursor with the same root. Available means readable now, not read or verified. Read relevant originals; "
        "for unavailable sources coordinate explicit input changes or report the evidence gap, not repeated unchanged reads. "
        "This does not grant access or choose which evidence is sufficient. "
        "Use mode=evidence to browse originals, then evidence_id/sha256/offset; follow next_offset. "
        "Use mode=archive with record_id/offset to read complete dependency handoffs; follow next_offset. "
        "Use mode=evolution/cursor for scoped learning records. Use evolution_rules with topic=catalog to discover typed contracts, "
        "then topic=<id>/offset to read a chosen schema; keep the same topic while paging. Omitted topic reads all. "
        "Use mode=capabilities with query/cursor to find related saved methods, tools and failure lessons; "
        "follow next_cursor even after an empty page, then read exact workspace originals before reuse. "
        "Use mode=method_history with exact method object_id/revision/sha256 and cursor to inspect prior usage; "
        "read returned record_id/offset for original conditions, errors and delivery. Tool releases instead return native observations; "
        "follow their read_original selectors for exact parameters, outputs and errors. Replays are not new executions and failed requests "
        "may precede execution. Follow empty pages. These are not quality measurements. "
        "For workflow methods, add view=evaluations to find registered comparisons and reviews, including inconclusive, regressed, "
        "rejected and earlier results. Follow next_cursor even after empty pages and read_original for full conditions and measurements. "
        "Several records can describe one experiment, not independent trials. No records means unknown evaluation history. "
        "Use the evidence to choose reuse, revision, further testing or rejection; recall neither adopts a method nor proves causality. "
        "Use mode=numeric_cases with exact trial object_id/revision/sha256, optional case_filter (default failed) and cursor "
        "to inspect host-computed counterexamples or regressions. Follow next_cursor using the same trial and case_filter; "
        "concatenate content pages before decoding cases. Use mode=workspace for the full model and original trial. "
        "These saved numeric checks are not independent reference truth or proof of generalization. "
        "Use mode=workflow_check with exact rule object_id/revision/sha256 and inputs:{} to inspect applicability before dispatch. "
        "Partial inputs are declared/unverified; keep inputs and reference unchanged while paging with offset. "
        "Whole request must fit 4096 characters. Reports unknown reasons, known blockers and whether resolving unknowns may change selection, "
        "not method quality or probe value. Choose evidence acquisition, method revision or alternatives yourself; neither method is certified. "
        "Use mode=problems/cursor for original failed tool observations; these are symptoms, not diagnosed causes. "
        "Active incremental coordinators can use mode=team_updates/cursor to discover newly published exact versions. "
        "Follow next_cursor to an empty page and reuse that cursor later; read the versions before judging sufficiency. "
        "Alternatively, mode=team_updates with work_id from the inventory (without cursor) reads the complete current work contract before a dependency revision. "
        "Other members cannot use team_updates. Original goal snapshots and independent research isolation are unchanged. "
        "Workers may use mode=peer_updates/cursor during their existing assignment to read interim requests explicitly addressed to them "
        "from peers allowed by the host work contract peer_updates_from. Read the exact versions and observations before accepting, rejecting or deferring a request. "
        "Use next_cursor to caught_up_at_read, then reuse it at useful checkpoints, not a busy polling loop. Empty does not mean peers finished. "
        "all revisions and their observations in that milestone are shared with eligible recipients. No extra model is started. "
        "Read-only, no web search, phone UI access or task execution."),
        "inputSchema": {"type": "object", "properties": {
            "mode": {"type": "string", "enum": ["goal_contract", "workspace", "evidence", "source_access", "archive", "evolution", "capabilities", "method_history", "evolution_rules", "problems", "numeric_cases", "team_updates", "peer_updates", "workflow_check"]},
            "inputs": {"type": "object", "additionalProperties": True},
            "query": {"type": "string", "maxLength": 1000},
            "view": {"type": "string", "maxLength": 16, "enum": ["evaluations"]},
            "work_id": {"type": "string", "maxLength": 160},
            "case_filter": {"type": "string", "maxLength": 32, "enum": list(NUMERIC_CASE_FILTERS)},
            "topic": {"type": "string", "maxLength": 32, "enum": list(RULE_TOPICS)},
            "record_id": {"type": "string", "maxLength": 64},
            "cursor": {"type": "string", "maxLength": 512},
            "section": {"type": "string", "maxLength": 512},
            "object_id": {"type": "string", "maxLength": 64},
            "revision": {"type": "integer", "minimum": 1},
            "evidence_id": {"type": "string", "maxLength": 64},
            "sha256": {"type": "string", "maxLength": 64},
            "offset": {"type": "integer", "minimum": 0}},
            "required": ["mode"], "additionalProperties": False}}


def validate_arguments(arguments):
    properties = tool_spec()["inputSchema"]["properties"]
    if not isinstance(arguments, dict) or set(arguments) - properties.keys():
        raise ValueError("Recall accepts only scoped record selectors")
    if arguments.get("mode") not in properties["mode"]["enum"]:
        raise ValueError("Invalid recall mode")
    for key, value in arguments.items():
        spec = properties[key]
        if spec["type"] == "string":
            if not isinstance(value, str) or len(value) > spec.get("maxLength", 32):
                raise ValueError("Invalid recall selector")
        elif spec["type"] == "object":
            if not isinstance(value, dict):
                raise ValueError("Workflow inputs must be a JSON object, not encoded text")
        elif type(value) is not int or not spec["minimum"] <= value <= 2**31 - 1:
            raise ValueError("Invalid recall offset/revision")
    if arguments["mode"] == "goal_contract":
        if set(arguments) - {"mode", "cursor", "section"}:
            raise ValueError("Goal recall accepts only mode, cursor and optional section")
        if "section" in arguments:
            section = arguments["section"]
            if section not in {"goal", "criteria", "source"} and not (
                    section.startswith("context:") and section[len("context:"):].strip()):
                raise ValueError("Use section=goal, criteria, source or context:<exact section name>")
    elif "section" in arguments:
        raise ValueError("Section is only supported for goal/context recall")
    if arguments["mode"] in {"evolution", "problems"} and set(arguments) - {"mode", "cursor"}:
        raise ValueError("Evolution/problem recall accepts only mode and cursor")
    if arguments["mode"] == "team_updates":
        allowed = {"mode", "work_id"} if "work_id" in arguments else {"mode", "cursor"}
        if set(arguments) - allowed or "work_id" in arguments and not arguments["work_id"].strip():
            raise ValueError("Team updates take cursor for publications OR work_id for the complete work contract")
    elif "work_id" in arguments:
        raise ValueError("Work ID is only supported for coordinator updates")
    if arguments["mode"] == "peer_updates" and set(arguments) - {"mode", "cursor"}:
        raise ValueError("Peer updates accept mode and cursor only")
    if arguments["mode"] == "capabilities":
        if set(arguments) - {"mode", "query", "cursor"} or not arguments.get("query", "").strip():
            raise ValueError("Capability search requires query and accepts optional cursor only")
    elif "query" in arguments:
        raise ValueError("Query is only supported for capability search")
    if arguments["mode"] == "evolution_rules":
        if set(arguments) - {"mode", "offset", "topic"}:
            raise ValueError("Evolution rules accept only mode, offset and topic")
        if arguments.get("topic", "all") not in RULE_TOPICS:
            raise ValueError("Unknown evolution topic; use topic=catalog")
    elif "topic" in arguments:
        raise ValueError("Topic is only supported for evolution rules")
    if arguments["mode"] == "archive":
        record_id = arguments.get("record_id", "")
        if (set(arguments) - {"mode", "record_id", "offset"}
                or len(record_id) != 64 or any(c not in "0123456789abcdef" for c in record_id)):
            raise ValueError("Archive recall requires an exact record_id and optional offset")
    if arguments["mode"] == "method_history":
        reading = "record_id" in arguments
        allowed = {"mode", "record_id", "offset"} if reading else {"mode", "object_id", "revision", "sha256", "cursor", "view"}
        ids = ("record_id",) if reading else ("object_id", "sha256")
        if (set(arguments) - allowed or (not reading and "revision" not in arguments)
                or any(len(arguments.get(key, "")) != 64 or any(c not in "0123456789abcdef" for c in arguments[key]) for key in ids)):
            raise ValueError("Method history requires exact method identity or record_id/offset")
    if "view" in arguments and (arguments["mode"] != "method_history" or arguments["view"] != "evaluations"):
        raise ValueError("View is only supported for method_history evaluations")
    if arguments["mode"] == "source_access":
        if (set(arguments) - {"mode", "object_id", "revision", "sha256", "cursor"}
                or "revision" not in arguments
                or any(len(arguments.get(key, "")) != 64 or any(c not in "0123456789abcdef" for c in arguments[key])
                       for key in ("object_id", "sha256"))):
            raise ValueError("Source access requires exact workspace object_id/revision/sha256 and optional cursor")
    if arguments["mode"] == "numeric_cases":
        if (set(arguments) - {"mode", "object_id", "revision", "sha256", "case_filter", "cursor"}
                or "revision" not in arguments
                or any(len(arguments.get(key, "")) != 64 or any(c not in "0123456789abcdef" for c in arguments[key])
                       for key in ("object_id", "sha256"))):
            raise ValueError("Numeric feedback requires exact trial object_id/revision/sha256 and optional case_filter/cursor")
        if arguments.get("case_filter", "failed") not in NUMERIC_CASE_FILTERS:
            raise ValueError("Unknown numeric case_filter")
    elif "case_filter" in arguments:
        raise ValueError("Case filter is only supported for numeric feedback")
    if arguments["mode"] == "evidence" and arguments.get("evidence_id"):
        if any(len(arguments.get(key, "")) != 64 or any(c not in "0123456789abcdef" for c in arguments[key])
               for key in ("evidence_id", "sha256")):
            raise ValueError("Original evidence recall requires exact evidence_id and sha256 from browse")
    if arguments["mode"] == "workflow_check":
        required = {"mode", "object_id", "revision", "sha256", "inputs"}
        if (not required <= set(arguments) or set(arguments) - (required | {"offset"})
                or any(len(arguments[key]) != 64 or any(c not in "0123456789abcdef" for c in arguments[key])
                       for key in ("object_id", "sha256"))):
            raise ValueError("Workflow check requires exact rule identity, inputs and optional offset")
        def json_value(value):
            if isinstance(value, dict):
                return all(isinstance(k, str) and json_value(v) for k, v in value.items())
            if isinstance(value, list):
                return all(json_value(v) for v in value)
            return value is None or type(value) in (str, bool, int) or type(value) is float and math.isfinite(value)
        try:
            if not json_value(arguments["inputs"]):
                raise ValueError("Workflow inputs must contain finite JSON values only")
            wire = json.dumps(arguments, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
            if len(wire.encode("utf-16-le")) // 2 > 4096:
                raise ValueError("Workflow check request exceeds 4096 characters; supply compact condition data")
            return json.loads(wire)
        except (TypeError, OverflowError, RecursionError, UnicodeError) as error:
            raise ValueError("Invalid workflow check JSON") from error
    elif "inputs" in arguments:
        raise ValueError("Inputs are only supported for workflow checks")
    return dict(arguments)


def task_scope(task):
    if not isinstance(task, dict) or task.get("status") not in ACTIVE or task.get("agent_id") != "codex":
        raise ValueError("Collaboration task is not active")
    if task.get("cancel_requested") or task.get("pause_requested"):
        raise ValueError("Collaboration task is paused or stopped")
    result = {key: str(task.get(source) or "") for key, source in zip(IDENTITY_FIELDS, TASK_FIELDS)}
    generation = task.get("execution_generation", 1)
    if any(not 1 <= len(value) <= 200 for value in result.values()) or type(generation) is not int or not 1 <= generation <= 2**53 - 1:
        raise ValueError("Recall requires the originating phone task identity")
    return {**result, "execution_generation": generation}


@dataclass
class Pending:
    request: dict
    deadline: float
    event: threading.Event = field(default_factory=threading.Event)
    response: dict | None = None
    response_rejections: Counter = field(default_factory=Counter)
    started_at: float = field(default_factory=time.monotonic)


class RecallBroker:
    def __init__(self, *, request_type=REQUEST, response_type=RESPONSE, contract=CONTRACT):
        self._lock = threading.Lock()
        self._pending: dict[str, Pending] = {}
        self._request_type, self._response_type, self._contract = request_type, response_type, contract
        self._retry_timing = ResponseRetryTiming(RETRY_INITIAL_SECONDS, RETRY_MAX_SECONDS)

    def authorize(self, snapshot, publish, *, active, recovery=False, timeout=AUTHORIZE_TIMEOUT_SECONDS):
        """Host-only probe. A peer which cannot attest membership grants nothing."""
        if self._contract != CONTRACT or self._request_type != REQUEST:
            return False
        window = self._window(time.monotonic(), timeout)
        scope = task_scope(snapshot())
        delays = RECOVERY_PROBE_DELAYS if recovery is True and scope["execution_generation"] > 1 else (0.0,)
        for delay in delays:
            if not active() or task_scope(snapshot()) != scope or time.monotonic() + delay >= window[0]:
                return False
            if delay:
                time.sleep(delay)
            if time.monotonic() >= window[0] or not active() or task_scope(snapshot()) != scope:
                return False
            result = self._exchange(scope, snapshot, {}, publish, active, timeout, "authorize", window=window)
            if result == {"success": True, "status": "authorized"}:
                return active() and task_scope(snapshot()) == scope and time.monotonic() < window[0]
            if result != {"success": False, "status": GENERATION_NOT_READY}:
                break
        return False

    def query(self, snapshot, arguments, publish, *, active=lambda: True, timeout=20.0):
        arguments = validate_arguments(arguments)
        scope = task_scope(snapshot())
        result = self._exchange(scope, snapshot, arguments, publish, active, timeout, "read")
        if result.get("success") is not True or arguments["mode"] != "evidence" or not arguments.get("evidence_id"):
            return result
        delivery = result.get("delivery")
        content = result.get("content")
        if (not isinstance(delivery, dict) or set(delivery) != {"receipt_id", "content_sha256"}
                or not isinstance(delivery.get("receipt_id"), str) or not 1 <= len(delivery["receipt_id"]) <= 128
                or not isinstance(content, str)
                or hashlib.sha256(content.encode("utf-8")).hexdigest() != delivery.get("content_sha256")):
            raise ValueError("Original evidence delivery was not authenticated; retry the read")
        confirmed = self._exchange(scope, snapshot, arguments, publish, active, timeout, "confirm", delivery)
        if (confirmed.get("success") is not True or confirmed.get("status") != "confirmed"
                or confirmed.get("delivery") != delivery or not isinstance(confirmed.get("host_read_coverage"), dict)):
            raise ValueError("Phone did not confirm original evidence delivery; retry the read")
        result.pop("delivery", None)
        result["host_read_coverage"] = confirmed["host_read_coverage"]
        result["delivery_status"] = "desktop_received_phone_confirmed_not_comprehension"
        return result

    def member_query(self, snapshot, arguments, publish, *, active, timeout=20.0):
        """Only the admitted native member path stamps read and confirm, not tool arguments."""
        if self._request_type != REQUEST or self._contract != CONTRACT:
            raise ValueError("Member reads require the recall broker")
        def member_publish(request):
            if request["phase"] not in {"read", "confirm"} or not active():
                raise ValueError("Recall assignment changed")
            return publish({**request, "scoped_member_recall_v1": True})
        return self.query(snapshot, arguments, member_publish, active=active, timeout=timeout)

    @staticmethod
    def _window(started, timeout):
        if type(timeout) not in (int, float) or not math.isfinite(timeout) or not 0 < timeout <= 60:
            raise ValueError("Recall timeout must be within the phone request lifetime")
        return started + timeout, int(time.time() * 1000 + timeout * 1000)

    def _exchange(self, scope, snapshot, arguments, publish, active, timeout, phase, delivery=None, *, window=None):
        started = time.monotonic()
        deadline, expires_at = window or self._window(started, timeout)
        nonce = str(uuid.uuid4())
        request = {**scope, "type": self._request_type, "contract": self._contract, "request_id": nonce,
                   "expires_at": expires_at, "arguments": arguments, "phase": phase}
        if delivery is not None:
            request["delivery"] = delivery
        pending = Pending(request, deadline)
        pending.started_at = started
        with self._lock:
            if len(self._pending) >= 128 or sum(p.request["task_id"] == scope["task_id"] for p in self._pending.values()) >= 4:
                raise ValueError("Recall capacity busy; retry after current reads finish")
            self._pending[nonce] = pending
        attempts = accepted = 0
        observations = ExchangeObservations()
        def failure_details():
            with self._lock:
                rejected = dict(pending.response_rejections)
            return observations.details(phase, attempts, accepted, response_rejections=rejected)
        next_publish = started
        retry_delay = (RETRY_INITIAL_SECONDS if phase == "authorize"
                       else self._retry_timing.delay(scope["client_route_id"], started))
        outcome = "aborted"
        try:
            while True:
                if not active() or task_scope(snapshot()) != scope:
                    raise ValueError("Recall assignment changed")
                if pending.event.is_set():
                    outcome = "returned" if pending.response["result"]["success"] else "phone_rejected"
                    return pending.response["result"]
                now = time.monotonic()
                if now >= deadline:
                    if not accepted:
                        outcome = "publish_rejected"
                        raise PublicationRejected(failure_details())
                    outcome = "response_timeout"
                    raise ResponseUnconfirmed(failure_details())
                if now >= next_publish:
                    # Reuse the nonce and expiry: phone deduplication owns in-flight reads.
                    # Never create a durable outbox or restart the model to retry an observation.
                    attempts += 1
                    published = observations.record(publish(json.loads(json.dumps(request))))
                    accepted += published
                    if attempts == 1 and not published:
                        # No copy was admitted: do not wait for a learned slow reply.
                        retry_delay = RETRY_INITIAL_SECONDS
                    # Silence retries the same challenge; only a recovery not-ready reply allows a fresh nonce.
                    next_publish = (deadline if phase == "authorize" and attempts >= AUTHORIZE_MAX_PUBLISHES
                                    else time.monotonic() + retry_delay)
                    retry_delay = min(RETRY_MAX_SECONDS, retry_delay * 2)
                    continue
                pending.event.wait(min(.25, deadline - now, next_publish - now))
        finally:
            with self._lock:
                self._pending.pop(nonce, None)
            finished = time.monotonic()
            if outcome in {"returned", "phone_rejected"}:
                self._retry_timing.completed(scope["client_route_id"], finished - started, finished)
            elif outcome == "response_timeout":
                self._retry_timing.timed_out(scope["client_route_id"], finished)
            try:
                log.info("Collaboration recall task_id=%s request_id=%s mode=%s phase=%s attempts=%d accepted=%d elapsed_ms=%d outcome=%s publish_reasons=%s",
                         scope["task_id"], nonce, arguments.get("mode", ""), phase, attempts, accepted,
                         int((time.monotonic() - started) * 1000), outcome,
                         json.dumps(dict(sorted(observations.reasons.items())), separators=(",", ":")))
            except Exception:
                pass

    def receive(self, payload, authenticated_route):
        if (not isinstance(payload, dict) or not isinstance(payload.get("request_id"), str)
                or not 1 <= len(payload["request_id"]) <= 128):
            return False
        with self._lock:
            pending = self._pending.get(payload.get("request_id"))
            now = time.monotonic()
            reason = self._receive_locked(payload, authenticated_route, pending, now)
            if (pending is not None and reason != "accepted"
                    and authenticated_route == pending.request["client_route_id"]):
                pending.response_rejections[reason] += 1
            elapsed_ms = max(0, int((now - pending.started_at) * 1000)) if pending else -1
        # Never log a body, identity value or remote exception. Diagnostics cannot
        # reject an accepted reply, hold the broker lock, or start another request.
        try:
            token = hashlib.sha256(payload["request_id"].encode()).hexdigest()[:16]
            log.info("Collaboration response rpc=%s outcome=%s elapsed_ms=%d", token, reason, elapsed_ms)
        except Exception:
            pass
        return reason == "accepted"

    def _receive_locked(self, payload, authenticated_route, pending, now):
        if pending is None:
            return "no_pending_request"
        request = pending.request
        if authenticated_route != request["client_route_id"]:
            return "route_mismatch"
        if pending.response is not None:
            return "already_received"
        if now >= pending.deadline:
            return "deadline_elapsed"
        for key, expected in (("type", self._response_type), ("contract", self._contract),
                              ("phase", request["phase"]),
                              *((key, request[key]) for key in (*IDENTITY_FIELDS, "execution_generation"))):
            if type(payload.get(key)) is not type(expected) or payload[key] != expected:
                return f"mismatch_{key}"
        if not isinstance(payload.get("result"), dict):
            return "result_not_object"
        if type(payload["result"].get("success")) is not bool:
            return "success_not_boolean"
        if request["phase"] == "authorize":
            # Never retain remote content or treat a read receipt as a grant.
            authorized = payload["result"] == {"success": True, "status": "authorized"}
            not_ready = payload["result"] == {"success": False, "status": GENERATION_NOT_READY}
            status = "authorized" if authorized else GENERATION_NOT_READY if not_ready else "unavailable"
            pending.response = {"result": {"success": authorized, "status": status}}
            pending.event.set()
            return "accepted"
        try:
            encoded = json.dumps(payload, ensure_ascii=False, allow_nan=False)
            byte_count = len(encoded.encode())
        except (TypeError, ValueError, RecursionError, UnicodeError):
            return "result_not_json"
        if byte_count > 256 * 1024:
            return "response_too_large"
        pending.response = json.loads(encoded)
        pending.event.set()
        return "accepted"


broker = RecallBroker()

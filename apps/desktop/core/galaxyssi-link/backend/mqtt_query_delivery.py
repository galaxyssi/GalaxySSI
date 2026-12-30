"""Request/response observations have a caller-owned retry, not a second outbox."""

QUERY_RESPONSES = frozenset({
    "agent_task_recovery_result", "agent_task_result_page", "agent_task_result_receipt_confirmed",
    "agent_task_evidence", "collaboration_recall_request", "collaboration_publish_request", "collaboration_tool_test_request",
})


def needs_durable_outbox(payload_type):
    return payload_type != "delivery_ack" and payload_type not in QUERY_RESPONSES


def transient_traffic(payload_type, op=None):
    """Use trusted application metadata before encryption erases the message type."""
    if payload_type == "delivery_ack":
        return "receipt"
    if payload_type == "codex_voice_event" and op == "skydive":
        return "control"
    return "control" if payload_type in QUERY_RESPONSES or payload_type == "desktop_video_v1" else "message"

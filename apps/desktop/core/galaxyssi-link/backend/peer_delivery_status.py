"""Repair interrupted delivery-status projection, never resend user content."""
from link_delivery import outbound_statuses


def project_files(route, message, *, store=None, card=None):
    from artifact_delivery import files_stored
    from peer_chat_store import peer_chat_store
    store = store or peer_chat_store()
    card = card or store.get_message(message)
    if (card and card.get("direction") == "outbound" and card.get("client_route_id") == route
            and card.get("delivery_status") in {"sent", "file_failed"} and files_stored(route, message, card["attachments"])):
        return store.update_delivery_status(message, "delivered", only_if=("sent", "file_failed"))
    return card


def reconcile(store, messages):
    pending = [(item["client_route_id"], item["message_id"]) for item in messages
               if item.get("direction") == "outbound"
               and item.get("delivery_status") in {"sending", "queued", "sent", "file_failed"}]
    if not pending:
        return messages
    states = outbound_statuses(pending)
    result = []
    for item in messages:
        route, message = item["client_route_id"], item["message_id"]
        if states.get((route, message)) == "failed":
            item = store.mark_outbound_failed(route, message) or item
        elif item.get("delivery_status") in {"sent", "file_failed"} and item.get("attachments"):
            item = project_files(route, message, store=store, card=item) or item
        result.append(item)
    return result

"""Read-only, reviewed inbox queries through Desktop's signed-in Codex App Server."""
from __future__ import annotations

import re
import time
from datetime import datetime
from email.utils import parseaddr
from urllib.parse import urlsplit


class MailUnavailable(Exception):
    def __init__(self, code, message):
        self.code = code
        super().__init__(message)


_MAILBOX = re.compile(r"[a-zA-Z0-9._%+-]{1,64}@[a-zA-Z0-9.-]{1,190}")
_SERVERS = {"codex_apps", "openai_apps"}
_TOOLS = {"gmail_get_profile", "gmail_search_emails"}
_BODY_TOOL = "gmail_read_email"
_EXCERPT_LIMIT = 1200
_INBOX_LABELS = {"unread": "UNREAD", "starred": "STARRED", "important": "IMPORTANT"}


def inbox_query(args):
    start, end = args["from_epoch"], args["until_epoch"]
    if not 0 < end - start <= 8 * 86400:
        raise MailUnavailable("mail_range_invalid", "Select at most one week of inbox messages.")
    for field in ("account", "sender"):
        if args.get(field) and not _MAILBOX.fullmatch(args[field]):
            raise MailUnavailable("mail_address_invalid", "Use one email address for the mailbox or sender.")
    phrase = args.get("keywords", "").strip()
    if phrase and not re.fullmatch(r"[\w .,+@-]{1,80}", phrase):
        raise MailUnavailable("mail_filter_invalid", "Use literal keywords, not search operators.")
    # Gmail's after operator is exclusive. Recheck returned timestamps against [start, end).
    query = f"in:inbox after:{start - 1} before:{end}"
    if "gmail_label" in args:
        label = args["gmail_label"]
        if not isinstance(label, str) or label not in _INBOX_LABELS or "importance" in args:
            raise MailUnavailable("mail_filter_invalid", "Use one supported inbox label.")
        query += " is:" + label
    if args.get("importance") == "important":
        query += " is:important"
    if args.get("sender"):
        query += " from:" + args["sender"]
    if phrase:
        query += ' "' + phrase + '"'
    return query


def _inventory(rpc, thread_id):
    params = {"threadId": thread_id, "detail": "toolsAndAuthOnly"}
    seen, rows = set(), []
    # Check every page before selecting: a second environment may expose the same tools.
    for _ in range(32):
        page = rpc("mcpServerStatus/list", dict(params))
        data = page.get("data") if isinstance(page, dict) else None
        if not isinstance(data, list) or not all(isinstance(row, dict) for row in data):
            break
        rows.extend(row for row in data if row.get("name") in _SERVERS)
        cursor = page.get("nextCursor")
        if cursor is None:
            return rows
        if not isinstance(cursor, str) or not cursor or cursor in seen:
            break
        seen.add(cursor)
        params["cursor"] = cursor
    raise MailUnavailable("mail_inventory_partial", "Desktop connector inventory was incomplete.")


def _connector(rows, *, excerpts=False):
    required = _TOOLS | {_BODY_TOOL} if excerpts else _TOOLS
    matches = []
    login, starting, unavailable = False, False, False
    for row in rows:
        if row.get("name") not in _SERVERS:
            continue
        origin = urlsplit(row.get("httpOrigin") or row.get("httpUrl") or "")
        if origin.scheme != "https" or origin.netloc not in ("chatgpt.com", "api.openai.com"):
            unavailable = True
            continue
        # A not-yet-started connector's auth snapshot isn't a sign-in challenge.
        if row.get("runtimeStatus") in ("notStarted", "starting"):
            starting = True
            continue
        if row.get("runtimeStatus") == "authenticationRequired":
            login = True
            continue
        if row.get("runtimeStatus") not in (None, "connected") or row.get("toolsError"):
            unavailable = True
            continue
        if row.get("authStatus") == "notLoggedIn":
            login = True
            continue
        tools = row.get("tools") or {}
        if not required.issubset(tools):
            continue
        if any(tools[name].get("name") != name or
               (tools[name].get("annotations") or {}).get("destructiveHint") is True
               for name in required):
            continue
        schema = tools["gmail_search_emails"].get("inputSchema") or {}
        if not {"query", "max_results"}.issubset(schema.get("properties", {})):
            continue
        if excerpts:
            schema = tools[_BODY_TOOL].get("inputSchema") or {}
            if not {"message_id", "format"}.issubset(schema.get("properties", {})):
                continue
        matches.append(row)
    if starting:
        return None
    if login and not matches and not unavailable:
        raise MailUnavailable("mail_sign_in_required", "Desktop's connected apps service requires sign-in.")
    if len(matches) != 1 or login or unavailable:
        raise MailUnavailable("mail_connector_unavailable",
                              "No unique supported Gmail connection could be verified on Desktop.")
    return matches[0]


def _plain(value, limit):
    if not isinstance(value, str):
        return ""
    return " ".join(re.sub(r"[\x00-\x1f\u202a-\u202e\u2066-\u2069]", " ", value).split())[:limit]


def _summaries(response, args):
    emails = response.get("emails")
    if not isinstance(emails, list):
        raise MailUnavailable("mail_response_invalid", "The service did not return verifiable email results.")
    messages, seen = [], set()
    partial = bool(response.get("next_page_token")) or len(emails) > 10
    for row in emails[:10]:
        if not isinstance(row, dict):
            partial = True
            continue
        try:
            timestamp = datetime.fromisoformat(str(row["email_ts"]).replace("Z", "+00:00"))
            if timestamp.tzinfo is None or not args["from_epoch"] <= timestamp.timestamp() < args["until_epoch"]:
                raise ValueError()
        except (KeyError, OSError, ValueError, OverflowError):
            partial = True
            continue
        identifier = row.get("id")
        if (not isinstance(identifier, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,96}", identifier)
                or not isinstance(row.get("labels"), list) or "INBOX" not in row["labels"]):
            partial = True
            continue
        if identifier in seen:
            continue
        if args.get("importance") == "important" and "IMPORTANT" not in row["labels"]:
            partial = True
            continue
        if "gmail_label" in args and _INBOX_LABELS[args["gmail_label"]] not in row["labels"]:
            partial = True
            continue
        sender = _plain(row.get("from_"), 320)
        if args.get("sender") and parseaddr(sender)[1].casefold() != args["sender"].casefold():
            partial = True
            continue
        seen.add(identifier)
        messages.append({
            "sender": sender[:128], "subject": _plain(row.get("subject"), 140),
            "preview": _plain(row.get("snippet"), 240), "received_at": timestamp.isoformat(),
            "source": "https://mail.google.com/mail/#all/" + identifier,
        })
    result = {"service": "Gmail", "messages": messages, "count": len(messages), "partial": partial,
              "untrusted_content": True, "from_epoch": args["from_epoch"], "until_epoch": args["until_epoch"]}
    if "gmail_label" in args:
        result["gmail_label"] = args["gmail_label"]
    return result


_DOC_NUMBER = re.compile(r"(?<![a-zA-Z0-9])(?:[A-Za-z]{1,10}[-_][0-9]{3,12}(?:[-_][0-9]{1,8})?)(?![a-zA-Z0-9])")
_DOC_EXTENSION = r"\.(?:pdf|docx|xlsx|pptx|txt|md|csv)"
_QUOTED_NAME = re.compile(r"""[《「【"'“]([\w. -]{3,80})""" + _DOC_EXTENSION + r"""[》」】"'”]""", re.IGNORECASE)
_DOC_NAME = re.compile(r"(?:^|[\s(：:])([\w.-]{3,80})" + _DOC_EXTENSION + r"(?=$|[\s),，。;；])", re.IGNORECASE)


def document_clue(result):
    """Extract literal metadata only. No message text, paths, URLs or attachment access."""
    rows = result["messages"]
    if result.get("partial") is not False or len(rows) != result["count"] or len(rows) > 10:
        raise MailUnavailable("mail_scope_partial", "Inbox coverage incomplete. Narrow the sender or date range.")
    clues = {}
    for row in rows:
        source = row.get("source")
        if not isinstance(source, str) or not re.fullmatch(r"https://mail\.google\.com/mail/#all/[A-Za-z0-9_-]{1,96}", source):
            raise MailUnavailable("mail_source_invalid", "Could not verify the source message.")
        sender = parseaddr(row.get("sender", ""))[1].casefold()
        if not _MAILBOX.fullmatch(sender):
            raise MailUnavailable("mail_sender_invalid", "Could not distinguish the message sender.")

        def add_name(match):
            stem = match.group(1).strip()
            if (stem and not _DOC_NUMBER.search(stem) and stem[0].isalnum() and ".." not in stem
                    and any(c.isalpha() for c in stem)):
                clues.setdefault((sender, stem.casefold()), (stem, source))
            return " "

        for field in ("subject", "preview"):
            text = re.sub(r"\S*(?:https?://|[/\\@])\S*", " ", row[field], flags=re.IGNORECASE)
            for match in _DOC_NUMBER.finditer(text):
                value = match.group()
                clues.setdefault((sender, value.casefold()), (value, source))
            for match in _DOC_NAME.finditer(_QUOTED_NAME.sub(add_name, text)):
                add_name(match)
    if not clues:
        raise MailUnavailable("mail_clue_missing", "No document name or reference number in the reviewed previews.")
    if len(clues) != 1:
        raise MailUnavailable("mail_clue_ambiguous", "Multiple document references. Ask which customer or document.")
    return next(iter(clues.values()))


def _plain_body(part, depth=0) -> tuple[str, bool] | None:
    """Only the main inline text. Never descend into attached messages or load remote parts."""
    if not isinstance(part, dict) or depth > 6 or part.get("filename"):
        return None
    for header in part.get("headers") or []:
        if not isinstance(header, dict):
            return None
        if str(header.get("name")).casefold() == "content-disposition":
            if str(header.get("value")).split(";", 1)[0].strip().casefold() != "inline":
                return None
    mime = str(part.get("mime_type")).split(";", 1)[0].strip().casefold()
    body = part.get("body") or {}
    if not isinstance(body, dict) or body.get("attachment_id"):
        return None
    if mime == "text/plain":
        text = body.get("content")
        if not isinstance(text, str):
            return None
        # Bound whitespace normalization; a long mostly blank message can still be clipped.
        excerpt = _plain(text[:65536], _EXCERPT_LIMIT + 1)
        return excerpt[:_EXCERPT_LIMIT], len(text) > 65536 or len(excerpt) > _EXCERPT_LIMIT
    children = part.get("parts")
    if not isinstance(children, list) or not children:
        return None
    if mime in ("multipart/mixed", "multipart/related", "multipart/signed"):
        return _plain_body(children[0], depth + 1)
    if mime == "multipart/alternative":
        for child in children[:8]:
            if isinstance(child, dict) and str(child.get("mime_type")).split(";")[0].lower() == "text/plain":
                return _plain_body(child, depth + 1)
    return None


def _include_excerpts(result, call):
    # Derive IDs only from the validated and locally constructed source URLs. No planner-provided IDs.
    messages = result["messages"]
    result["detail"] = "excerpts"
    result["excerpt_count"] = 0
    if len(messages) > 3:
        result["partial"] = True
    for message in messages[:3]:
        identifier = message["source"].rsplit("/", 1)[1]
        data = call(_BODY_TOOL, {"message_id": identifier, "format": "full"})
        labels = data.get("label_ids")
        date = str(data.get("internal_date", ""))
        if (data.get("id") != identifier or not isinstance(labels, list) or "INBOX" not in labels
                or ("gmail_label" in result and _INBOX_LABELS[result["gmail_label"]] not in labels)
                or not re.fullmatch(r"[0-9]{1,14}", date)
                or not result["from_epoch"] <= int(date) // 1000 < result["until_epoch"]):
            raise MailUnavailable("mail_identity_changed", "The inbox message no longer matches the reviewed scope.")
        body = _plain_body(data.get("payload"))
        if not body or not body[0]:
            result["partial"] = True
            continue
        message["excerpt"], clipped = body
        result["excerpt_count"] += 1
        if clipped:
            result["partial"] = True


def read_inbox(request, args, cancelled):
    """No model turn, no user project and no unrestricted tool selection."""
    query = inbox_query(args)
    excerpts = args.get("detail") == "excerpts"
    deadline = time.monotonic() + 45
    thread_id = None

    def check():
        if cancelled():
            raise MailUnavailable("cancelled", "Inbox query cancelled.")
        if time.monotonic() >= deadline:
            raise MailUnavailable("mail_timeout", "Desktop could not verify inbox results before the deadline.")

    def rpc(method, params):
        check()
        return request(method, params, timeout=max(1, int(deadline - time.monotonic())))

    try:
        config = rpc("config/read", {"includeLayers": False})["config"]
        servers = config.get("mcp_servers") or {}
        if not isinstance(servers, dict) or (config.get("features") or {}).get("apps") is False:
            raise MailUnavailable("mail_apps_disabled", "Connected apps are unavailable in Desktop Codex.")
        # Do not load user-defined MCP servers, override disabled apps or attach an existing thread.
        session = rpc("thread/start", {
            "ephemeral": True, "sandbox": "read-only", "approvalPolicy": "never",
            "config": {"features.shell_tool": False, "web_search": "disabled",
                       "mcp_servers": {name: {"enabled": False} for name in servers}},
        })
        thread_id = session["thread"]["id"]
        if not isinstance(thread_id, str) or not thread_id:
            raise ValueError()
        # Only discovery can be retried. Never replay a profile, search or message read.
        for delay in (0, 0.2, 0.4, 0.8):
            check()
            if delay:
                time.sleep(delay)
            rows = _inventory(rpc, thread_id)
            check()
            row = _connector(rows, excerpts=excerpts)
            if row is not None:
                break
        if row is None:
            raise MailUnavailable("mail_connector_unavailable", "The mail connection is still starting.")

        def call(name, arguments):
            if name not in _TOOLS and not (excerpts and name == _BODY_TOOL):
                raise ValueError()
            params = {"threadId": thread_id, "server": row["name"], "tool": name, "arguments": arguments}
            if row.get("environmentId") is not None:
                params["environmentId"] = row["environmentId"]
            result = rpc("mcpServer/tool/call", params)
            check()
            if result.get("isError") or not isinstance(result.get("structuredContent"), dict):
                raise MailUnavailable("mail_read_unavailable", "Gmail did not confirm the read. Check Desktop access.")
            return result["structuredContent"]

        def mailbox():
            profile = call("gmail_get_profile", {})
            address = profile.get("email") or profile.get("emailAddress") or ""
            if not isinstance(address, str) or not _MAILBOX.fullmatch(address):
                raise MailUnavailable("mail_account_mismatch", "Could not verify the connected mailbox.")
            return address.casefold(), profile.get("id")

        owner = mailbox()
        if args.get("account") and owner[0] != args["account"].casefold():
            raise MailUnavailable("mail_account_mismatch", "The requested mailbox could not be verified. No search ran.")

        def check_owner():
            if mailbox() != owner:
                raise MailUnavailable("mail_account_mismatch", "The connected mailbox changed during review.")

        response = call("gmail_search_emails", {"query": query, "max_results": 10})
        # The account may change independently of the phone pairing. Never reuse a message ID across accounts.
        check_owner()
        result = _summaries(response, args)
        if excerpts and result["messages"]:
            _include_excerpts(result, call)
            check_owner()
        elif excerpts:
            result.update(detail="excerpts", excerpt_count=0)
        check()
        return result
    except MailUnavailable:
        raise
    except TimeoutError:
        raise MailUnavailable("mail_timeout", "The Gmail service did not respond in time.") from None
    except Exception:
        # RPC errors can contain account and message data.
        raise MailUnavailable("mail_service_unavailable", "Desktop could not verify the Gmail connection.") from None
    finally:
        if isinstance(thread_id, str) and thread_id:
            try:
                request("thread/unsubscribe", {"threadId": thread_id}, timeout=3)
            except Exception:
                pass

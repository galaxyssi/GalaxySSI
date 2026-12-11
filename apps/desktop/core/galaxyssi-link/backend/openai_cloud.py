"""Adapt the Desktop cloud tool loop to OpenAI's stateless Responses API."""
from __future__ import annotations

CHAT_URL = "https://api.openai.com/v1/chat/completions"
RESPONSES_URL = "https://api.openai.com/v1/responses"


def _input_items(messages):
    for message in messages:
        role = message["role"]
        content = message.get("content")
        if role == "tool":
            yield {"type": "function_call_output", "call_id": message["tool_call_id"], "output": content}
            continue
        if role == "assistant" and message.get("_response_items"):
            # Replay the exact sequence, including encrypted reasoning, only within this tool loop.
            yield from message["_response_items"]
            continue
        if isinstance(content, list):
            parts = []
            for part in content:
                if part["type"] == "text":
                    parts.append({"type": "input_text", "text": part["text"]})
                elif part["type"] == "image_url":
                    image = part["image_url"]
                    parts.append({"type": "input_image", "image_url": image["url"],
                                  "detail": image.get("detail", "auto")})
                else:
                    raise ValueError("Unsupported OpenAI input part")
            content = parts
        if content:
            yield {"role": role, "content": content}


def _request(payload):
    body = {"model": payload["model"], "input": list(_input_items(payload["messages"])), "store": False}
    if payload.get("max_tokens"):
        body["max_output_tokens"] = payload["max_tokens"]
    if payload.get("tools"):
        body["tools"] = [{"type": "function", "strict": False, **tool["function"]} for tool in payload["tools"]]
        body["include"] = ["reasoning.encrypted_content"]
        # Each loop iteration can always supply an output for a single call.
        body["parallel_tool_calls"] = False
    return body


def _completion(data):
    if data.get("status") != "completed" or data.get("error"):
        raise RuntimeError("OpenAI response did not complete")
    parts, calls = [], []
    for item in data["output"]:
        if item["type"] == "message":
            for part in item["content"]:
                if part["type"] == "output_text":
                    parts.append(part["text"])
                elif part["type"] == "refusal":
                    parts.append(part["refusal"])
        elif item["type"] == "function_call":
            if item.get("status", "completed") != "completed" or not item.get("call_id"):
                raise RuntimeError("Incomplete OpenAI function call")
            calls.append({"type": "function", "id": item["call_id"],
                          "function": {"name": item["name"], "arguments": item["arguments"]}})
    message = {"role": "assistant", "content": "".join(parts)}
    if calls:
        message.update(tool_calls=calls, _response_items=data["output"])
    return {"choices": [{"message": message}], "usage": data.get("usage", {})}


def post_cloud_json(post, url, payload, **kwargs):
    # Upgrade saved GPT-6 settings on the official endpoint only. Never reroute a proxy key.
    if url == RESPONSES_URL or (url == CHAT_URL and payload["model"].startswith("gpt-6")):
        return _completion(post(RESPONSES_URL, _request(payload), **kwargs))
    return post(url, payload, **kwargs)

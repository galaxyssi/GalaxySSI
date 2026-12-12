package com.galaxyssi.chat

import org.json.JSONArray
import org.json.JSONObject

/** One conversation loop. Never persist encrypted reasoning or share it across model routes. */
class OpenAiResponses private constructor() {
    companion object {
        const val ENDPOINT = "https://api.openai.com/v1/responses"

        internal fun forEndpoint(url: String): OpenAiResponses? =
            if (url == ENDPOINT) OpenAiResponses() else null
    }

    private val reasoningByCall = mutableMapOf<String, List<JSONObject>>()

    internal fun request(chat: JSONObject): JSONObject {
        val input = JSONArray()
        val messages = chat.getJSONArray("messages")
        for (i in 0 until messages.length()) appendMessage(input, messages.getJSONObject(i))
        val body = JSONObject().put("model", chat.getString("model")).put("input", input)
            .put("stream", chat.optBoolean("stream")).put("store", false)
        val limit = chat.optInt("max_completion_tokens", chat.optInt("max_tokens"))
        if (limit > 0) body.put("max_output_tokens", limit)
        chat.optJSONObject("response_format")?.let { format ->
            val schema = format.optJSONObject("json_schema")
            val flat = if (schema == null) format else JSONObject(schema.toString()).put("type", "json_schema")
            body.put("text", JSONObject().put("format", flat))
        }
        chat.optJSONArray("tools")?.let { tools ->
            val functions = JSONArray()
            for (i in 0 until tools.length()) {
                val function = tools.getJSONObject(i).getJSONObject("function")
                functions.put(JSONObject().put("type", "function").put("name", function.getString("name"))
                    .put("description", function.opt("description")).put("parameters", function.opt("parameters"))
                    .put("strict", function.optBoolean("strict", false)))
            }
            body.put("tools", functions).put("tool_choice", chat.opt("tool_choice"))
                .put("parallel_tool_calls", chat.opt("parallel_tool_calls"))
                .put("include", JSONArray().put("reasoning.encrypted_content"))
        }
        return body
    }

    private fun appendMessage(input: JSONArray, message: JSONObject) {
        val role = message.getString("role")
        if (role == "tool") {
            input.put(JSONObject().put("type", "function_call_output")
                .put("call_id", message.getString("tool_call_id")).put("output", message.getString("content")))
            return
        }
        val calls = message.optJSONArray("tool_calls")
        if (!message.isNull("content")) {
            val content = message.get("content")
            if (content is JSONArray || content.toString().isNotEmpty()) {
                input.put(JSONObject().put("role", role).put("content",
                    if (content is JSONArray) parts(content) else content))
            }
        }
        if (calls == null) return
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val id = call.getString("id")
            val function = call.getJSONObject("function")
            reasoningByCall[id]?.forEach { input.put(it) }
            input.put(JSONObject().put("type", "function_call").put("call_id", id)
                .put("name", function.getString("name")).put("arguments", function.getString("arguments")))
        }
    }

    private fun parts(content: JSONArray) = JSONArray().apply {
        for (i in 0 until content.length()) {
            val part = content.getJSONObject(i)
            when (part.getString("type")) {
                "text" -> put(JSONObject().put("type", "input_text").put("text", part.getString("text")))
                "image_url" -> {
                    val image = part.getJSONObject("image_url")
                    put(JSONObject().put("type", "input_image").put("image_url", image.getString("url"))
                        .put("detail", image.optString("detail", "auto")))
                }
                else -> error("Unsupported OpenAI input part")
            }
        }
    }

    // Keep the existing tool validators and execution loop. Only completed calls are executable.
    internal fun completion(response: JSONObject): JSONObject {
        check(response.optString("status") == "completed" && response.isNull("error")) {
            "OpenAI response did not complete"
        }
        val output = response.getJSONArray("output")
        val calls = JSONArray()
        val text = StringBuilder()
        val pending = mutableListOf<JSONObject>()
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            when (item.getString("type")) {
                "reasoning" -> if (!item.isNull("encrypted_content")) {
                    pending.add(JSONObject().put("type", "reasoning")
                        .put("encrypted_content", item.getString("encrypted_content"))
                        .put("summary", item.optJSONArray("summary") ?: JSONArray()))
                }
                "message" -> {
                    val content = item.getJSONArray("content")
                    for (j in 0 until content.length()) {
                        val part = content.getJSONObject(j)
                        when (part.getString("type")) {
                            "output_text" -> text.append(part.getString("text"))
                            "refusal" -> text.append(part.getString("refusal"))
                        }
                    }
                }
                "function_call" -> {
                    check(item.optString("status", "completed") == "completed")
                    val id = item.getString("call_id")
                    if (pending.isNotEmpty()) {
                        reasoningByCall[id] = pending.toList()
                        pending.clear()
                    }
                    calls.put(JSONObject().put("type", "function").put("id", id).put("function",
                        JSONObject().put("name", item.getString("name")).put("arguments", item.getString("arguments"))))
                }
            }
        }
        val message = JSONObject().put("role", "assistant").put("content", text.toString())
        if (calls.length() > 0) message.put("tool_calls", calls)
        val choice = JSONObject().put("message", message)
            .put("finish_reason", if (calls.length() > 0) "tool_calls" else "stop")
        return JSONObject().put("choices", JSONArray().put(choice)).put("id", response.opt("id"))
            .put("model", response.opt("model")).put("usage", response.opt("usage"))
    }
}

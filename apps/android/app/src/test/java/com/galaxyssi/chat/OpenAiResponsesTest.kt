package com.galaxyssi.chat

import com.galaxyssi.chat.voice.modelstream.ModelStreamProvider
import com.galaxyssi.chat.voice.modelstream.ModelStreamProviderAdapters
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OpenAiResponsesTest {
    private val codec = requireNotNull(OpenAiResponses.forEndpoint(OpenAiResponses.ENDPOINT))
    private fun chat() = JSONObject().put("model", "gpt-6.2-astra").put("messages", JSONArray())
    private fun completed(output: JSONArray) = JSONObject().put("status", "completed")
        .put("model", "gpt-6.2-astra").put("output", output)

    @Test fun onlyDirectResponsesUsesTheCodec() {
        assertNull(OpenAiResponses.forEndpoint("https://openrouter.ai/api/v1/chat/completions"))
        assertNull(OpenAiResponses.forEndpoint("https://api.openai.com/v1/chat/completions"))
        assertNull(OpenAiResponses.forEndpoint("https://proxy.example/v1/responses"))
    }

    @Test fun convertsVisionAndToolDefinitionsWithoutChangingTheSource() {
        val body = chat().put("stream", true).put("temperature", 0.1).put("max_tokens", 500)
            .put("tools", JSONArray("""[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]"""))
            .put("tool_choice", "auto")
        body.getJSONArray("messages").put(JSONObject("""{"role":"system","content":"Answer briefly"}"""))
            .put(JSONObject("""{"role":"user","content":[{"type":"text","text":"Read"},
                {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AA==","detail":"high"}}]}"""))
        val wire = codec.request(body)
        assertTrue(wire.getBoolean("stream"))
        assertFalse(wire.getBoolean("store"))
        assertFalse(wire.has("temperature") || wire.has("max_tokens") || wire.has("messages"))
        assertEquals(500, wire.getInt("max_output_tokens"))
        val parts = wire.getJSONArray("input").getJSONObject(1).getJSONArray("content")
        assertEquals("input_text", parts.getJSONObject(0).getString("type"))
        assertEquals("input_image", parts.getJSONObject(1).getString("type"))
        assertEquals("data:image/jpeg;base64,AA==", parts.getJSONObject(1).getString("image_url"))
        assertEquals("high", parts.getJSONObject(1).getString("detail"))
        val tool = wire.getJSONArray("tools").getJSONObject(0)
        assertEquals("lookup", tool.getString("name"))
        assertFalse(tool.getBoolean("strict"))
        assertTrue(body.getJSONArray("tools").getJSONObject(0).has("function"))
    }

    @Test fun encryptedReasoningAndToolResultsStayBoundToTheSameLoopAndCall() {
        val output = JSONArray("""[
            {"type":"reasoning","encrypted_content":"opaque","summary":[]},
            {"type":"function_call","id":"fc_part","call_id":"call_1","name":"lookup","arguments":"{}"}
        ]""")
        val reply = codec.completion(completed(output))
        assertFalse(reply.toString().contains("opaque"))
        val body = chat()
        body.getJSONArray("messages").put(reply.getJSONArray("choices").getJSONObject(0).getJSONObject("message"))
            .put(JSONObject("""{"role":"tool","tool_call_id":"call_1","content":"result"}"""))
        val input = codec.request(body).getJSONArray("input")
        assertEquals("opaque", input.getJSONObject(0).getString("encrypted_content"))
        assertEquals("call_1", input.getJSONObject(1).getString("call_id"))
        assertEquals("function_call_output", input.getJSONObject(2).getString("type"))
        assertEquals("call_1", input.getJSONObject(2).getString("call_id"))
        assertEquals("result", input.getJSONObject(2).getString("output"))
        assertFalse(OpenAiResponses.forEndpoint(OpenAiResponses.ENDPOINT)!!.request(body).toString().contains("opaque"))
    }

    @Test fun structuredResponseAndUsageSurviveNonStreamingMode() {
        val body = chat().put("response_format", JSONObject("""{"type":"json_schema",
            "json_schema":{"name":"plan","strict":true,"schema":{"type":"object"}}}"""))
        assertEquals("plan", codec.request(body).getJSONObject("text").getJSONObject("format").getString("name"))
        val response = completed(JSONArray("""[{"type":"message","content":[{"type":"output_text","text":"{}"}]}]"""))
            .put("usage", JSONObject("""{"input_tokens":11,"output_tokens":2,"input_tokens_details":{"cached_tokens":7}}"""))
        val parser = ModelStreamProviderAdapters.create(ModelStreamProvider.OPENAI_COMPATIBLE, codec)
        val frame = parser.parseCompleteJson(response.toString())
        assertEquals(listOf("{}"), frame.textDeltas)
        assertEquals(7L, frame.usage?.cachedInputTokens)
        assertTrue(frame.terminal)
    }

    @Test fun incompleteCallsAreNeverForwardedForExecution() {
        val parser = ModelStreamProviderAdapters.create(ModelStreamProvider.OPENAI_COMPATIBLE, codec)
        assertNotNull(parser.parse("""{"type":"response.failed"}""").error)
        val frame = parser.parseCompleteJson("""{"status":"incomplete","output":[{"type":"function_call"}]}""")
        assertNotNull(frame.error)
        assertTrue(frame.toolDeltas.isEmpty())
    }
}

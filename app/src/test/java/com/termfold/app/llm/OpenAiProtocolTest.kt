package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OpenAiProtocolTest {

    private val toolsJson = JSONArray().put(
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "read_file")
                    .put("description", "Read a file")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject().put("path", JSONObject().put("type", "string")),
                            ),
                    ),
            ),
    ).toString()

    @Test
    fun `parseRequest reads streaming model sampling messages and tools`() {
        val body = JSONObject()
            .put("model", "qwen-local")
            .put("stream", true)
            .put("max_tokens", 768)
            .put("temperature", 0.2)
            .put("top_p", 0.8)
            .put("top_k", 20)
            .put("seed", 42)
            .put("stop", JSONArray().put("</s>"))
            .put("tool_choice", "auto")
            .put(
                "tools",
                JSONArray().put(
                    JSONObject().put("type", "function").put(
                        "function",
                        JSONObject().put("name", "read_file").put("parameters", JSONObject().put("type", "object")),
                    ),
                ),
            )
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "You code."))
                    .put(JSONObject().put("role", "user").put("content", "Read it"))
                    .put(
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_1")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "read_file")
                                                .put("arguments", "{\"path\":\"a.kt\"}"),
                                        ),
                                ),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", "call_1")
                            .put("content", "fun main() {}"),
                    ),
            )
        val request = OpenAiProtocol.parseRequest(body)
        assertEquals("qwen-local", request.model)
        assertTrue(request.stream)
        assertEquals(768, request.maxTokens)
        assertEquals(0.2f, request.temperature, 0.0001f)
        assertEquals(0.8f, request.topP, 0.0001f)
        assertEquals(20, request.topK)
        assertEquals(42, request.seed)
        assertEquals(listOf("</s>"), request.stop)
        assertNotNull(request.toolsJson)
        assertTrue(request.toolsJson!!.contains("read_file"))
        assertEquals("\"auto\"", request.toolChoiceJson)
        assertEquals(4, request.messages.size)
        val assistant = request.messages[2]
        assertEquals(1, assistant.toolCalls.size)
        assertEquals("read_file", assistant.toolCalls[0].name)
        assertEquals("{\"path\":\"a.kt\"}", assistant.toolCalls[0].arguments)
        assertEquals("call_1", request.messages[3].toolCallId)
    }

    @Test
    fun `parseRequest extracts multimodal image parts and text parts`() {
        val body = JSONObject()
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "What is broken?"))
                                .put(
                                    JSONObject().put("type", "image_url").put(
                                        "image_url",
                                        JSONObject().put("url", "data:image/png;base64,QUJD"),
                                    ),
                                ),
                        ),
                ),
            )
        val request = OpenAiProtocol.parseRequest(body)
        assertEquals("What is broken?", request.messages[0].content)
        assertEquals(listOf("QUJD"), request.imagesBase64)
        assertEquals(listOf("QUJD"), request.messages[0].imagesBase64)
    }

    @Test
    fun `parseRequest rejects missing or empty messages`() {
        try {
            OpenAiProtocol.parseRequest(JSONObject())
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("messages"))
        }
        try {
            OpenAiProtocol.parseRequest(JSONObject().put("messages", JSONArray()))
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("messages"))
        }
    }

    @Test
    fun `tool instructions are appended to system prompt and tool call history is rendered`() {
        val request = GenerationRequest(
            messages = listOf(
                ChatMessage("system", "Base rules"),
                ChatMessage("user", "Fix the bug"),
                ChatMessage(
                    "assistant",
                    "",
                    toolCalls = listOf(ToolCall("call_7", "read_file", "{\"path\":\"a.kt\"}")),
                ),
                ChatMessage("tool", "contents", toolCallId = "call_7"),
            ),
            toolsJson = toolsJson,
            toolChoiceJson = "\"auto\"",
        )
        val adapted = OpenAiProtocol.adaptMessages(request)
        assertEquals("system", adapted[0].role)
        assertTrue(adapted[0].content.contains("Base rules"))
        assertTrue(adapted[0].content.contains("Available tools (OpenAI JSON Schema)"))
        assertTrue(adapted[0].content.contains("read_file"))
        assertTrue(adapted[0].content.contains("Tool choice: \"auto\""))
        assertTrue(adapted[2].content.contains("\"tool_calls\""))
        assertTrue(adapted[2].content.contains("read_file"))
        assertTrue(adapted[3].content.startsWith("Tool result (call_7):"))
        assertTrue(adapted[3].content.contains("contents"))

        // Without an existing system message the instruction becomes the new first message.
        val injected = OpenAiProtocol.adaptMessages(
            request.copy(messages = listOf(ChatMessage("user", "hi"))),
        )
        assertEquals("system", injected.first().role)
        assertTrue(injected.first().content.contains("tool_calls"))
    }

    @Test
    fun `single prompt uses gemma turn markers or chatml`() {
        val messages = listOf(
            PromptMessage("system", "Rules"),
            PromptMessage("user", "Hello"),
            PromptMessage("assistant", "Hi"),
        )
        val gemma = OpenAiProtocol.toSinglePrompt(messages, "/models/gemma-4-E2B-it.litertlm")
        assertTrue(gemma.contains("<start_of_turn>user\nSystem: Rules<end_of_turn>"))
        assertTrue(gemma.startsWith("<start_of_turn>user"))
        assertTrue(gemma.endsWith("<start_of_turn>model\n"))

        val qwen = OpenAiProtocol.toSinglePrompt(messages, "/models/qwen.gguf")
        assertTrue(qwen.contains("<|im_start|>system\nRules<|im_end|>"))
        assertTrue(qwen.contains("<|im_start|>assistant\nHi<|im_end|>"))
        assertTrue(qwen.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun `parseToolCalls understands tagged envelope fenced and plain tool calls`() {
        val tagged = OpenAiProtocol.parseToolCalls(
            "<think>maybe</think><tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\"}}</tool_call>",
        )
        assertEquals(1, tagged.size)
        assertEquals("read_file", tagged[0].name)
        assertEquals("{\"path\":\"a\"}", tagged[0].arguments)

        val envelope = OpenAiProtocol.parseToolCalls(
            "{\"tool_calls\":[{\"name\":\"list_dir\",\"arguments\":{}},{\"name\":\"read_file\",\"arguments\":{\"path\":\"b\"}}]}",
        )
        assertEquals(2, envelope.size)
        assertEquals("list_dir", envelope[0].name)
        assertEquals("read_file", envelope[1].name)

        val fenced = OpenAiProtocol.parseToolCalls(
            "```json\n{\"function\":{\"name\":\"run\",\"arguments\":\"{\\\"cmd\\\":\\\"ls\\\"}\"}}\n```",
        )
        assertEquals(1, fenced.size)
        assertEquals("run", fenced[0].name)

        assertTrue(OpenAiProtocol.parseToolCalls("Just a normal answer").isEmpty())
        assertTrue(OpenAiProtocol.parseToolCalls("").isEmpty())
    }

    @Test
    fun `route converts model tool JSON only when tools were sent`() {
        val request = GenerationRequest(messages = listOf(ChatMessage("user", "hi")), toolsJson = toolsJson)
        val toolText = "{\"tool_calls\":[{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\"}}]}"
        val routed = OpenAiProtocol.route(request, toolText)
        assertEquals("tool_calls", routed.finishReason)
        assertTrue(routed.content.isEmpty())
        assertEquals(1, routed.toolCalls.size)
        assertEquals("read_file", routed.toolCalls[0].name)

        val plain = OpenAiProtocol.route(request, "Plain answer")
        assertEquals("stop", plain.finishReason)
        assertEquals("Plain answer", plain.content)
        assertTrue(plain.toolCalls.isEmpty())

        val limited = OpenAiProtocol.route(request.copy(toolsJson = null), "cut off", hitTokenLimit = true)
        assertEquals("length", limited.finishReason)
        assertEquals("cut off", limited.content)
    }

    @Test
    fun `non streaming tool completion JSON carries OpenAI tool_calls and null content`() {
        val routed = RoutedCompletion(
            content = "",
            toolCalls = listOf(ToolCall("call_abc", "read_file", "{\"path\":\"a\"}")),
            finishReason = "tool_calls",
        )
        val json = JSONObject(OpenAiProtocol.completionJson("id", 100L, "qwen", routed, 12, 8))
        assertEquals("chat.completion", json.getString("object"))
        val choice = json.getJSONArray("choices").getJSONObject(0)
        assertEquals("tool_calls", choice.getString("finish_reason"))
        val message = choice.getJSONObject("message")
        assertEquals("assistant", message.getString("role"))
        assertTrue(message.isNull("content"))
        val call = message.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("call_abc", call.getString("id"))
        assertEquals("function", call.getString("type"))
        assertEquals("read_file", call.getJSONObject("function").getString("name"))
        assertEquals("{\"path\":\"a\"}", call.getJSONObject("function").getString("arguments"))
        assertEquals(20, json.getJSONObject("usage").getInt("total_tokens"))
    }

    @Test
    fun `routed SSE stream emits complete tool call deltas finish reason and DONE`() {
        val routed = RoutedCompletion(
            content = "",
            toolCalls = listOf(ToolCall("call_1", "read_file", "{\"path\":\"a\"}")),
            finishReason = "tool_calls",
        )
        val events = OpenAiProtocol.streamEventsForRouted("id", 5L, "qwen", routed)
        assertEquals(3, events.size)
        assertTrue(events[0].startsWith("data: "))
        val chunk = JSONObject(events[0].removePrefix("data: ").trim())
        assertEquals("chat.completion.chunk", chunk.getString("object"))
        val delta = chunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        assertEquals("assistant", delta.getString("role"))
        assertTrue(delta.isNull("content"))
        val call = delta.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(0, call.getInt("index"))
        assertEquals("call_1", call.getString("id"))
        assertEquals("read_file", call.getJSONObject("function").getString("name"))
        assertEquals("{\"path\":\"a\"}", call.getJSONObject("function").getString("arguments"))

        val finish = JSONObject(events[1].removePrefix("data: ").trim())
        assertEquals(
            "tool_calls",
            finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
        )
        assertEquals(OpenAiProtocol.SSE_DONE, events[2])

        val textEvents = OpenAiProtocol.streamEventsForRouted(
            "id",
            5L,
            "qwen",
            RoutedCompletion("hi", emptyList(), "stop"),
        )
        assertTrue(textEvents[0].contains("\"content\":\"hi\""))
        assertEquals(OpenAiProtocol.SSE_DONE, textEvents.last())
    }

    @Test
    fun `error and models payloads match OpenAI shapes`() {
        val error = JSONObject(OpenAiProtocol.errorJson("boom"))
        assertEquals("boom", error.getJSONObject("error").getString("message"))
        assertEquals("invalid_request_error", error.getJSONObject("error").getString("type"))

        val models = JSONObject(OpenAiProtocol.modelsJson(listOf("a", "b", "a", " ")))
        assertEquals("list", models.getString("object"))
        val data = models.getJSONArray("data")
        assertEquals(2, data.length())
        assertEquals("a", data.getJSONObject(0).getString("id"))
        assertEquals("model", data.getJSONObject(0).getString("object"))
        assertEquals("shellforge-local", data.getJSONObject(0).getString("owned_by"))
    }

    @Test
    fun `argumentsObject parses valid JSON and tolerates empty arguments`() {
        assertNull(OpenAiProtocol.argumentsObject("not json"))
        assertEquals("{}", OpenAiProtocol.argumentsObject("").toString())
        assertEquals("a.kt", OpenAiProtocol.argumentsObject("{\"path\":\"a.kt\"}")!!.getString("path"))
    }
}

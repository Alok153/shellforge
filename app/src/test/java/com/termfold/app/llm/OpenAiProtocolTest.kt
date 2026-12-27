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

    @Test
    fun `parseRequest reads thinking overrides from top level and chat_template_kwargs`() {
        fun parse(extra: (JSONObject) -> Unit): GenerationRequest {
            val body = JSONObject().put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", "Think")),
            )
            extra(body)
            return OpenAiProtocol.parseRequest(body)
        }
        assertNull(parse { }.enableThinking)
        assertEquals(false, parse { it.put("enable_thinking", false) }.enableThinking)
        assertEquals(true, parse { it.put("enable_thinking", true) }.enableThinking)
        assertEquals(false, parse { it.put("enable_thinking", 0) }.enableThinking)
        assertEquals(
            false,
            parse { it.put("chat_template_kwargs", JSONObject().put("enable_thinking", false)) }.enableThinking,
        )
        assertEquals(
            true,
            parse { it.put("chat_template_kwargs", JSONObject().put("enable_thinking", "true")) }.enableThinking,
        )
        assertEquals(
            "top-level enable_thinking wins over chat_template_kwargs",
            true,
            parse {
                it.put("enable_thinking", true)
                    .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            }.enableThinking,
        )
        assertEquals(
            false,
            parse {
                it.put("enable_thinking", false)
                    .put("chat_template_kwargs", JSONObject().put("enable_thinking", true))
            }.enableThinking,
        )
        assertNull(parse { it.put("enable_thinking", JSONObject.NULL) }.enableThinking)
        assertNull(
            parse { it.put("chat_template_kwargs", JSONObject().put("other", false)) }.enableThinking,
        )
    }

    @Test
    fun `supportsThinkingMode identifies Qwen3 and Qwen3_5 families`() {
        assertTrue(OpenAiProtocol.supportsThinkingMode("Qwen3-4B"))
        assertTrue(OpenAiProtocol.supportsThinkingMode("Qwen3.5-4B-Instruct"))
        assertTrue(OpenAiProtocol.supportsThinkingMode("qwen3_8b"))
        assertTrue(OpenAiProtocol.supportsThinkingMode("org/model", "Qwen3.5 4B GGUF"))
        assertFalse(OpenAiProtocol.supportsThinkingMode("Qwen2.5-7B"))
        assertFalse(OpenAiProtocol.supportsThinkingMode("Llama-3.1-8B"))
        assertFalse(OpenAiProtocol.supportsThinkingMode("qwen-local"))
        assertFalse(OpenAiProtocol.supportsThinkingMode())
    }

    @Test
    fun `off thinking mode prefills an empty think block and detects open prefills`() {
        val assistant = "<|im_start|>assistant\n"
        val expectedOff = "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        assertEquals(
            expectedOff,
            OpenAiProtocol.adaptThinkingPrompt(assistant, enableThinking = false, modelHint = "Qwen3.5-4B"),
        )
        assertEquals(
            expectedOff,
            OpenAiProtocol.adaptThinkingPrompt(
                "<|im_start|>assistant\n<think>\n",
                enableThinking = false,
                modelHint = "Qwen3-4B GGUF qwen3",
            ),
        )
        val alreadyOff = OpenAiProtocol.adaptThinkingPrompt(expectedOff, false, "Qwen3-4B")
        assertEquals(expectedOff, alreadyOff)
        val onPrompt = assistant + "<think>\n"
        assertEquals(onPrompt, OpenAiProtocol.adaptThinkingPrompt(onPrompt, true, "Qwen3.5-4B"))
        assertEquals(
            "non-thinking models are left untouched",
            assistant,
            OpenAiProtocol.adaptThinkingPrompt(assistant, enableThinking = false, modelHint = "Llama-3.1"),
        )
        assertTrue(OpenAiProtocol.promptEndsInOpenThink("<|im_start|>assistant\n<think>\n"))
        assertTrue(OpenAiProtocol.promptEndsInOpenThink("<|im_start|>assistant\n<think>"))
        assertFalse(OpenAiProtocol.promptEndsInOpenThink(assistant))
        assertFalse(OpenAiProtocol.promptEndsInOpenThink("...assistant\n<think>\n\n</think>\n\n"))
    }

    @Test
    fun `splitThinking separates tags implicit reasoning unclosed and multiple blocks`() {
        val text = "  <think>\nPlan step one\n</think>\n\nFinal answer  "
        val on = OpenAiProtocol.splitThinking(text, separateReasoning = true)
        assertEquals("Plan step one", on.reasoningContent)
        assertEquals("Final answer", on.content)
        val off = OpenAiProtocol.splitThinking(text, separateReasoning = false)
        assertEquals("", off.reasoningContent)
        assertEquals("Final answer", off.content)

        val implicit = OpenAiProtocol.splitThinking("reasoning only</think>answer")
        assertEquals("reasoning only", implicit.reasoningContent)
        assertEquals("answer", implicit.content)

        val unclosed = OpenAiProtocol.splitThinking("<think>still thinking")
        assertEquals("still thinking", unclosed.reasoningContent)
        assertEquals("", unclosed.content)

        val multiple = OpenAiProtocol.splitThinking(
            "<think>first</think>middle<thinking>second</thinking>tail",
            separateReasoning = true,
        )
        assertEquals("first\n\nsecond", multiple.reasoningContent)
        assertEquals("middletail", multiple.content)

        val plain = OpenAiProtocol.splitThinking("Just an answer")
        assertEquals("", plain.reasoningContent)
        assertEquals("Just an answer", plain.content)
    }

    @Test
    fun `route and completion JSON expose reasoning_content only when thinking is on`() {
        val request = GenerationRequest(
            messages = listOf(ChatMessage("user", "Solve it")),
            enableThinking = true,
        )
        val routed = OpenAiProtocol.route(request, "<think>Plan</think>\nAnswer")
        assertEquals("Plan", routed.reasoningContent)
        assertEquals("Answer", routed.content)
        val json = JSONObject(OpenAiProtocol.completionJson("id", 100L, "qwen3", routed, 5, 7))
        val message = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals("Answer", message.getString("content"))
        assertEquals("Plan", message.getString("reasoning_content"))

        val events = OpenAiProtocol.streamEventsForRouted("id", 4L, "qwen3", routed)
        assertEquals(4, events.size)
        val reasoningChunk = JSONObject(events[0].removePrefix("data: ").trim())
        val reasoningDelta = reasoningChunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        assertEquals("assistant", reasoningDelta.getString("role"))
        assertEquals("Plan", reasoningDelta.getString("reasoning_content"))
        assertFalse(reasoningDelta.has("content"))
        val contentChunk = JSONObject(events[1].removePrefix("data: ").trim())
        val contentDelta = contentChunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        assertEquals("Answer", contentDelta.getString("content"))
        assertFalse(contentDelta.has("reasoning_content"))

        val offRequest = request.copy(enableThinking = false)
        val offRouted = OpenAiProtocol.route(offRequest, "<think>Plan</think>\nAnswer")
        assertEquals("", offRouted.reasoningContent)
        assertEquals("Answer", offRouted.content)
        val offJson = JSONObject(OpenAiProtocol.completionJson("id", 100L, "qwen3", offRouted, 5, 7))
        val offMessage = offJson.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals("Answer", offMessage.getString("content"))
        assertFalse(offMessage.has("reasoning_content"))
        val offEvents = OpenAiProtocol.streamEventsForRouted("id", 4L, "qwen3", offRouted)
        assertEquals(3, offEvents.size)
        assertFalse(offEvents.joinToString("").contains("reasoning_content"))
    }

    @Test
    fun `stream splitter separates explicit tags across chunks and trims edges`() {
        val splitter = OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = true)
        val parts = ArrayList<StreamTextPart>()
        listOf("<thi", "nk>rea", "son</thi", "nk>\nAns", "wer").forEach { chunk ->
            parts += splitter.feed(chunk)
        }
        parts += splitter.finish()
        val reasoning = parts.filter { it.reasoning }.joinToString("") { it.text }
        val content = parts.filterNot { it.reasoning }.joinToString("") { it.text }
        assertEquals("reason", reasoning)
        assertEquals("Answer", content)
        assertEquals(
            listOf(StreamTextPart("hello", reasoning = false)),
            OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = true).feed("hello"),
        )
    }

    @Test
    fun `stream splitter handles implicit leading reasoning and leading whitespace`() {
        val splitter = OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = true)
        val parts = ArrayList<StreamTextPart>()
        parts += splitter.feed("Implicit plan</thi")
        parts += splitter.feed("nk>\nVisible answer")
        parts += splitter.finish()
        assertEquals("Implicit plan", parts.filter { it.reasoning }.joinToString("") { it.text }.trim())
        assertEquals("Visible answer", parts.filterNot { it.reasoning }.joinToString("") { it.text }.trim())

        val whitespace = OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = true)
        val wsParts = whitespace.feed("  \n<think>x</think>y") + whitespace.finish()
        assertEquals("x", wsParts.filter { it.reasoning }.joinToString("") { it.text }.trim())
        assertEquals("y", wsParts.filterNot { it.reasoning }.joinToString("") { it.text }.trim())
    }

    @Test
    fun `stream splitter drops reasoning when thinking is off`() {
        val splitter = OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = false)
        val parts = splitter.feed("<think>hidden</think>\nShown answer") + splitter.finish()
        assertTrue(parts.none { it.reasoning })
        assertEquals("Shown answer", parts.joinToString("") { it.text }.trim())
        assertFalse(parts.joinToString("") { it.text }.contains("think"))
    }
}

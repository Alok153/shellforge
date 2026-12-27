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
    fun `parseToolCalls understands gemma 4 call syntax and native tags`() {
        val raw = "<|tool_call>call:write{path:<|\"|>hello.html<|\"|>,content:<|\"|><!DOCTYPE html>\n<html><body><h1>Hello</h1></body></html><|\"|>,count:2,flag:true,nested:{a:1},list:[1,false,null]}<tool_call|>"
        val calls = OpenAiProtocol.parseToolCalls(raw, setOf("write"))
        assertEquals(1, calls.size)
        assertEquals("write", calls[0].name)
        val args = JSONObject(calls[0].arguments)
        assertEquals("hello.html", args.getString("path"))
        assertEquals("<!DOCTYPE html>\n<html><body><h1>Hello</h1></body></html>", args.getString("content"))
        assertEquals(2, args.getInt("count"))
        assertTrue(args.getBoolean("flag"))
        assertEquals(1, args.getJSONObject("nested").getInt("a"))
        assertEquals(3, args.getJSONArray("list").length())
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

    @Test
    fun `tool parser handles singular envelope and raw declared standalone calls`() {
        val singular = OpenAiProtocol.parseToolCalls(
            "Sure.\n<tool_call>{\"tool_call\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"src/Main.kt\"}}}</tool_call>",
            declaredTools = setOf("read_file"),
        )
        assertEquals(1, singular.size)
        assertEquals("read_file", singular[0].name)
        assertEquals("{\"path\":\"src/Main.kt\"}", singular[0].arguments)
        assertEquals("function", singular[0].type)

        val raw = "{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.kt\"}}"
        val declared = OpenAiProtocol.parseToolCalls(raw, declaredTools = setOf("read_file"))
        assertEquals(1, declared.size)
        assertEquals("read_file", declared[0].name)
        assertEquals("{\"path\":\"a.kt\"}", declared[0].arguments)
        assertTrue(declared[0].id.startsWith("call_"))

        // Standalone objects are ignored unless their function name was declared by the request.
        assertTrue(OpenAiProtocol.parseToolCalls(raw, declaredTools = setOf("list_dir")).isEmpty())
        assertTrue(
            OpenAiProtocol.parseToolCalls(
                "{\"name\":\"not_a_tool\",\"arguments\":{}}",
                declaredTools = setOf("read_file"),
            ).isEmpty(),
        )
        // A plain parameters object without a tool name is never mistaken for a tool call.
        assertTrue(OpenAiProtocol.parseToolCalls("{\"path\":\"a.kt\"}", declaredTools = setOf("read_file")).isEmpty())

        val envelopeRaw = OpenAiProtocol.parseToolCalls(
            "{\"tool_call\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"nested\"}}}",
            declaredTools = setOf("read_file"),
        )
        assertEquals("nested", JSONObject(envelopeRaw.single().arguments).getString("path"))
    }

    @Test
    fun `tool parser extracts fenced multiline escaped HTML arguments intact`() {
        val html = """
            <!DOCTYPE html>
            <html lang="en">
            <head><title>Broken "page"</title></head>
            <body class='main'>
              <h1>Status &amp; details</h1>
              <p>Line with "quotes", backslash \\ and braces {"nested": [1, 2]}</p>
            </body>
            </html>
        """.trimIndent()
        val args = JSONObject()
            .put("path", "site/index.html")
            .put("content", html)
            .put("overwrite", true)
        val rawJson = JSONObject()
            .put("name", "write_file")
            .put("arguments", args)
            .toString()
        assertTrue("escaped HTML should include newline escapes", rawJson.contains("\\n"))
        val fenced = "I will write the page.\n```json\n$rawJson\n```"

        val calls = OpenAiProtocol.parseToolCalls(fenced, declaredTools = setOf("write_file"))
        assertEquals(1, calls.size)
        val call = calls.single()
        assertEquals("write_file", call.name)
        assertTrue("arguments must be a JSON-encoded string", call.arguments.startsWith("{"))
        val parsedArgs = JSONObject(call.arguments)
        assertEquals("site/index.html", parsedArgs.getString("path"))
        assertEquals(html, parsedArgs.getString("content"))
        assertTrue(parsedArgs.getBoolean("overwrite"))

        // Raw (non-fenced) escaped HTML JSON is also balanced without truncating at braces in strings.
        val rawCalls = OpenAiProtocol.parseToolCalls(rawJson, declaredTools = setOf("write_file"))
        assertEquals(1, rawCalls.size)
        assertEquals(html, JSONObject(rawCalls.single().arguments).getString("content"))

        // Arguments provided as a JSON string are normalized to a valid JSON string.
        val stringArgs = JSONObject()
            .put("name", "write_file")
            .put("arguments", "{\"path\":\"b.html\",\"content\":\"<p>hi</p>\"}")
            .toString()
        val normalized = OpenAiProtocol.parseToolCalls(stringArgs, declaredTools = setOf("write_file")).single()
        assertEquals("b.html", JSONObject(normalized.arguments).getString("path"))
        assertEquals("<p>hi</p>", JSONObject(normalized.arguments).getString("content"))
    }

    @Test
    fun `Gemma 4 tool instructions prefer angle quote literals and route hints through adaptMessages`() {
        val hint = OpenAiProtocol.toolInstructions(
            toolsJson,
            "\"auto\"",
            "gemma-4-e4b-litertlm",
        ).orEmpty()
        assertTrue(hint.contains("<|tool_call>call:"))
        assertTrue(hint.contains("<|\"|>"))
        assertTrue(hint.contains("<tool_call|>"))
        assertFalse(hint.contains("escape quotes in multi-line HTML"))

        val adapted = OpenAiProtocol.adaptMessages(
            GenerationRequest(
                model = "gemma-4-e4b-litertlm",
                messages = listOf(ChatMessage("user", "edit file")),
                toolsJson = toolsJson,
            ),
        )
        assertEquals("system", adapted.first().role)
        assertTrue(adapted.first().content.contains("<|\"|>"))

        val qwen = OpenAiProtocol.toolInstructions(toolsJson, null, "qwen3.5-local").orEmpty()
        assertTrue(qwen.contains("escape quotes in multi-line HTML"))
        assertFalse(qwen.contains("<|\"|>"))
    }

    @Test
    fun `live unescaped html quotes and raw newlines in write_file JSON repair to strict arguments`() {
        val html = """
<!DOCTYPE html>
<html>
<head>
<style>
body { margin: 0; font-family: sans-serif; }
.container { display: flex; color: #222; }
</style>
</head>
<body>
<a href="#" class="container" onclick="changeColor()">Change color</a>
<script>
function changeColor() { document.body.style.background = "black"; }
</script>
</body>
</html>
""".trimIndent() + "\n"
        val brokenArguments = "{\"path\":\"index.html\",\"content\":\"$html\"}"
        val rawJson = "{\"name\":\"write_file\",\"arguments\":$brokenArguments}"
        val tools = JSONArray().put(
            JSONObject().put("type", "function").put(
                "function",
                JSONObject()
                    .put("name", "write_file")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("path", JSONObject().put("type", "string"))
                                    .put("content", JSONObject().put("type", "string")),
                            ),
                    ),
            ),
        ).toString()
        val request = GenerationRequest(
            model = "gemma-4-e4b-litertlm",
            messages = listOf(ChatMessage("user", "Write index.html with a button")),
            toolsJson = tools,
        )

        fun assertCall(call: ToolCall) {
            assertEquals("write_file", call.name)
            val args = JSONObject(call.arguments)
            assertEquals("index.html", args.getString("path"))
            assertEquals(html, args.getString("content"))
            assertTrue(call.arguments.contains("class=\\\"container\\\""))
            assertTrue(call.arguments.contains("onclick=\\\"changeColor()\\\""))
            assertTrue(call.arguments.contains("href=\\\"#\\\""))
            assertTrue(call.arguments.contains("\\n"))
        }

        // Non-streaming tag form.
        val routed = OpenAiProtocol.route(request, "<tool_call>$rawJson</tool_call>")
        assertEquals("tool_calls", routed.finishReason)
        assertEquals("", routed.content)
        assertEquals(1, routed.toolCalls.size)
        assertCall(routed.toolCalls.single())

        // Streaming tag form split into tiny chunks.
        val tagParser = OpenAiProtocol.ToolCallStreamParser(setOf("write_file"), enabled = true)
        val tagEvents = ArrayList<ToolStreamEvent>()
        val tagged = "Thinking...\n<tool_call>$rawJson</tool_call>"
        tagged.chunked(5).forEach { tagEvents += tagParser.feed(it) }
        tagEvents += tagParser.finish()
        assertTrue(tagParser.sawToolCalls)
        val tagCalls = tagEvents.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }
        assertEquals(1, tagCalls.size)
        assertCall(tagCalls.single())
        assertTrue(
            tagEvents.filterIsInstance<ToolStreamEvent.Content>().none {
                it.text.contains("<tool_call>") || it.text.contains("function.arguments")
            },
        )

        // Streaming JSON envelope form exercises StreamEndScanner boundary detection.
        val envelope = "{\"tool_calls\":[{\"name\":\"write_file\",\"arguments\":$brokenArguments}]}"
        val jsonParser = OpenAiProtocol.ToolCallStreamParser(setOf("write_file"), enabled = true)
        val jsonEvents = ArrayList<ToolStreamEvent>()
        envelope.chunked(3).forEach { jsonEvents += jsonParser.feed(it) }
        jsonEvents += jsonParser.finish()
        assertTrue(jsonParser.sawToolCalls)
        val jsonCalls = jsonEvents.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }
        assertEquals(1, jsonCalls.size)
        assertCall(jsonCalls.single())
        assertTrue(jsonEvents.filterIsInstance<ToolStreamEvent.Content>().isEmpty())

        // A second key after the broken HTML value still finds the proper string boundary.
        val followed = "{\"tool_calls\":[{\"name\":\"write_file\",\"arguments\":" +
            "{\"content\":\"<a href=\"#\" class=\"container\" onclick=\"changeColor()\">x</a>\n\"," +
            "\"path\":\"index.html\",\"overwrite\":true}}]}"
        val followedCalls = OpenAiProtocol.parseToolCalls(followed, setOf("write_file"))
        assertEquals(1, followedCalls.size)
        val followedArgs = JSONObject(followedCalls.single().arguments)
        assertEquals(
            "<a href=\"#\" class=\"container\" onclick=\"changeColor()\">x</a>\n",
            followedArgs.getString("content"),
        )
        assertEquals("index.html", followedArgs.getString("path"))
        assertTrue(followedArgs.getBoolean("overwrite"))
    }

    @Test
    fun `non streaming and SSE tool completions keep strict OpenAI shape and finish reason`() {
        val tools = JSONArray().put(
            JSONObject().put("type", "function").put(
                "function",
                JSONObject()
                    .put("name", "write_file")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("path", JSONObject().put("type", "string"))
                                    .put("content", JSONObject().put("type", "string")),
                            ),
                    ),
            ),
        ).toString()
        val request = GenerationRequest(
            messages = listOf(ChatMessage("user", "Write the page")),
            toolsJson = tools,
        )
        val generated = """
            ```json
            {"name":"write_file","arguments":{"path":"index.html","content":"<h1>Hi</h1>\n<p>line 2</p>"}}
            ```
        """.trimIndent()
        val routed = OpenAiProtocol.route(request, generated)
        assertEquals("tool_calls", routed.finishReason)
        assertEquals("", routed.content)
        assertEquals(1, routed.toolCalls.size)
        val call = routed.toolCalls.single()
        assertEquals("write_file", call.name)
        assertEquals("index.html", JSONObject(call.arguments).getString("path"))
        assertEquals("<h1>Hi</h1>\n<p>line 2</p>", JSONObject(call.arguments).getString("content"))

        // Non-streaming chat.completion.
        val completion = JSONObject(
            OpenAiProtocol.completionJson("chatcmpl-1", 123L, "qwen", routed, 10, 20),
        )
        val choice = completion.getJSONArray("choices").getJSONObject(0)
        assertEquals("tool_calls", choice.getString("finish_reason"))
        val message = choice.getJSONObject("message")
        assertEquals("assistant", message.getString("role"))
        assertTrue("content must be JSON null for tool calls", message.isNull("content"))
        val wireCall = message.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("function", wireCall.getString("type"))
        assertTrue(wireCall.getString("id").isNotBlank())
        assertTrue(wireCall.getString("id").startsWith("call_"))
        assertEquals("write_file", wireCall.getJSONObject("function").getString("name"))
        val wireArgs = wireCall.getJSONObject("function").get("arguments")
        assertTrue("function.arguments must be a JSON-encoded string", wireArgs is String)
        assertEquals(
            "<h1>Hi</h1>\n<p>line 2</p>",
            JSONObject(wireArgs as String).getString("content"),
        )

        // Buffered SSE stream with delta.tool_calls, finish_reason and [DONE].
        val events = OpenAiProtocol.streamEventsForRouted("chatcmpl-1", 123L, "qwen", routed)
        assertEquals(3, events.size)
        val first = JSONObject(events[0].removePrefix("data: ").trim())
        assertEquals("chat.completion.chunk", first.getString("object"))
        val deltaChoice = first.getJSONArray("choices").getJSONObject(0)
        assertTrue(deltaChoice.isNull("finish_reason"))
        val delta = deltaChoice.getJSONObject("delta")
        assertEquals("assistant", delta.getString("role"))
        assertTrue(delta.isNull("content"))
        val deltaCall = delta.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(0, deltaCall.getInt("index"))
        assertEquals("function", deltaCall.getString("type"))
        assertTrue(deltaCall.getString("id").startsWith("call_"))
        val deltaFn = deltaCall.getJSONObject("function")
        assertEquals("write_file", deltaFn.getString("name"))
        val deltaArgs = deltaFn.get("arguments")
        assertTrue(deltaArgs is String)
        assertEquals("<h1>Hi</h1>\n<p>line 2</p>", JSONObject(deltaArgs as String).getString("content"))
        assertFalse(
            "raw generated tool syntax must not leak into content deltas",
            events.joinToString("").contains("```json"),
        )

        val finish = JSONObject(events[1].removePrefix("data: ").trim())
        assertEquals(
            "tool_calls",
            finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
        )
        assertEquals(OpenAiProtocol.SSE_DONE, events[2])

        // Undeclared standalone name falls back to ordinary prose, not a bogus tool call.
        val undeclared = OpenAiProtocol.route(
            request,
            "{\"name\":\"delete_everything\",\"arguments\":{}}",
        )
        assertTrue(undeclared.toolCalls.isEmpty())
        assertEquals("stop", undeclared.finishReason)
        assertTrue(undeclared.content.contains("delete_everything"))
    }
}

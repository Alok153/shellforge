package com.termfold.app.chat

import com.termfold.app.ui.components.highlightCode
import com.termfold.app.ui.theme.Palette
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatModeTest {

    private fun parseSse(lines: List<String>): List<ChatStreamEvent> {
        val parser = ChatSseParser()
        val out = ArrayList<ChatStreamEvent>()
        lines.forEach { out += parser.feedLine(it) }
        out += parser.finish()
        return out
    }

    @Test
    fun `sse parser streams content reasoning usage finish and done`() {
        val events = parseSse(
            listOf(
                ": keep-alive",
                "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}",
                "",
                "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}",
                "",
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"plan\"}}]}",
                "",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}",
                "",
                "data: [DONE]",
                "",
            ),
        )
        val content = events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text }
        val reasoning = events.filterIsInstance<ChatStreamEvent.Reasoning>().joinToString("") { it.text }
        assertEquals("Hello", content)
        assertEquals("plan", reasoning)
        val usage = events.filterIsInstance<ChatStreamEvent.Usage>().single()
        assertEquals(12, usage.promptTokens)
        assertEquals(7, usage.completionTokens)
        val done = events.filterIsInstance<ChatStreamEvent.Done>().single()
        assertEquals("stop", done.finishReason)
        assertTrue(events.none { it is ChatStreamEvent.Failure })
    }

    @Test
    fun `sse parser handles data lines without blank separators`() {
        val events = parseSse(
            listOf(
                "data: {\"choices\":[{\"delta\":{\"content\":\"one \"}}]}",
                "data: {\"choices\":[{\"delta\":{\"content\":\"two\"}}]}",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
                "data: [DONE]",
            ),
        )
        assertEquals("one two", events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
        assertEquals("stop", events.filterIsInstance<ChatStreamEvent.Done>().single().finishReason)
        assertTrue(events.none { it is ChatStreamEvent.Failure })
    }

    @Test
    fun `think tags split across chunks become reasoning without leaking markers`() {
        val splitter = ThinkTagSplitter()
        val out = ArrayList<ChatStreamEvent>()
        out += splitter.feed("A [thi")
        out += splitter.feed("nk]secret[/think] done")
        out += splitter.finish()
        val content = out.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text }
        val reasoning = out.filterIsInstance<ChatStreamEvent.Reasoning>().joinToString("") { it.text }
        assertEquals("secret", reasoning)
        assertEquals("A  done", content)
        assertFalse(content.contains("[think]"))
        assertFalse(content.contains("[/think]"))

        //  tags and [think] content from SSE delta.content also route to Reasoning.
        val sse = parseSse(
            listOf(
                "data: {\"choices\":[{\"delta\":{\"content\":\"[think]hidden[/think]answer\"}}]}",
                "",
                "data: {\"choices\":[{\"delta\":{\"content\":\" <thinking>more</thinking> end\"}}]}",
                "",
                "data: [DONE]",
                "",
            ),
        )
        assertEquals(
            "hiddenmore",
            sse.filterIsInstance<ChatStreamEvent.Reasoning>().joinToString("") { it.text },
        )
        assertEquals(
            "answer  end",
            sse.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text },
        )
    }

    @Test
    fun `sse error payload and non-stream completion fallback parse correctly`() {
        val errorEvents = parseSse(
            listOf("data: {\"error\":{\"message\":\"bad api key\"}}", ""),
        )
        val failure = errorEvents.filterIsInstance<ChatStreamEvent.Failure>().single()
        assertEquals("bad api key", failure.message)

        val body = JSONObject()
            .put("choices", org.json.JSONArray().put(
                JSONObject()
                    .put("message", JSONObject()
                        .put("role", "assistant")
                        .put("reasoning_content", "thought")
                        .put("content", "final answer"))
                    .put("finish_reason", "stop"),
            ))
            .put("usage", JSONObject().put("prompt_tokens", 9).put("completion_tokens", 4))
            .toString()
        val events = ChatSseParser.parseCompletionResponse(body)
        assertEquals("thought", events.filterIsInstance<ChatStreamEvent.Reasoning>().joinToString("") { it.text })
        assertEquals("final answer", events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text })
        val usage = events.filterIsInstance<ChatStreamEvent.Usage>().single()
        assertEquals(9, usage.promptTokens)
        assertEquals(4, usage.completionTokens)
        assertEquals("stop", events.filterIsInstance<ChatStreamEvent.Done>().single().finishReason)

        // Content arrays from providers that return [{type:"text",text:"..."}].
        assertEquals(
            "abc",
            ChatSseParser.extractContent(
                org.json.JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "ab"))
                    .put("c"),
            ),
        )
    }

    @Test
    fun `chat urls normalize pasted endpoints and parse models formats`() {
        assertEquals(
            "https://api.example.com/v1",
            ChatUrls.normalizeBaseUrl(" https://api.example.com/v1/chat/completions/ "),
        )
        assertEquals(
            "http://127.0.0.1:11434/v1",
            ChatUrls.normalizeBaseUrl("http://127.0.0.1:11434/v1/"),
        )
        assertEquals("/chat/completions", ChatUrls.normalizeApiPath(""))
        assertEquals("/chat/completions", ChatUrls.normalizeApiPath("chat/completions"))
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            ChatUrls.chatEndpoint("https://api.example.com/v1/", "chat/completions"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            ChatUrls.chatEndpoint("https://generativelanguage.googleapis.com/v1beta/openai/", ""),
        )
        assertEquals(
            "https://api.example.com/v1/models",
            ChatUrls.modelsUrl("https://api.example.com/v1/"),
        )
        // A full absolute path override is preserved verbatim.
        assertEquals(
            "https://proxy.example.com/custom/chat",
            ChatUrls.chatEndpoint("https://api.example.com/v1", "https://proxy.example.com/custom/chat"),
        )

        assertEquals(
            listOf("m1", "m2", "m3"),
            ChatUrls.parseModelsResponse(
                """{"data":[{"id":"m1"},{"id":"m2","name":"ignored"},{"name":"m3"}]}""",
            ),
        )
        assertEquals(
            listOf("a", "b"),
            ChatUrls.parseModelsResponse("""{"models":[{"name":"a"},{"id":"b"}]}"""),
        )
        assertEquals(
            listOf("x", "y"),
            ChatUrls.parseModelsResponse("""["x","y","x"]"""),
        )
        assertEquals(emptyList<String>(), ChatUrls.parseModelsResponse("not json"))
    }

    @Test
    fun `provider normalization templates and vault encode decode round trip`() {
        val provider = ChatProvider(
            id = "test",
            name = "  Test Provider  ",
            baseUrl = "https://api.example.com/v1/chat/completions/",
            apiKey = " sk-secret ",
            apiPath = "",
            models = listOf("m1", " m2 ", "m1"),
            enabledModels = listOf("m2", "missing"),
            activeModel = "missing",
        ).normalized()
        assertEquals("https://api.example.com/v1", provider.baseUrl)
        assertEquals("/chat/completions", provider.apiPath)
        assertEquals("sk-secret", provider.apiKey)
        assertEquals(listOf("m1", "m2"), provider.models)
        assertEquals(listOf("m2"), provider.enabledModels)
        assertEquals("m2", provider.activeModel)
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            provider.endpointUrl,
        )

        val encoded = ProviderVault.encode(listOf(provider.copy(syncToShell = true, includeHistory = false)))
        val decoded = ProviderVault.decode(encoded)
        assertEquals(1, decoded.size)
        val restored = decoded.single()
        assertEquals("Test Provider", restored.name)
        assertEquals("https://api.example.com/v1", restored.baseUrl)
        assertEquals("sk-secret", restored.apiKey)
        assertEquals("m2", restored.activeModel)
        assertEquals(listOf("m2"), restored.enabledModels)
        assertTrue(restored.syncToShell)
        assertFalse(restored.includeHistory)
        assertEquals(emptyList<ChatProvider>(), ProviderVault.decode("not-json"))
        assertEquals(emptyList<ChatProvider>(), ProviderVault.decode(""))

        val names = ProviderTemplates.all.map { it.name }
        assertTrue(names.any { it.contains("Google AI Studio") && it.contains("Gemini") })
        assertTrue(names.any { it == "Groq" })
        assertTrue(names.any { it == "OpenRouter" })
        assertTrue(names.any { it == "DeepSeek" })
        assertTrue(names.any { it == "Custom OpenAI-Compatible" })
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            ProviderTemplates.all.first { it.id == "deepseek" }.let {
                ChatUrls.chatEndpoint(it.baseUrl, it.apiPath)
            },
        )
        assertEquals("provider", ChatProviders.slug("!!!"))
        assertEquals("groq-2", ChatProviders.newId("Groq", setOf("groq")))
    }

    @Test
    fun `vault providers sync only flagged entries into shell custom provider ids`() {
        val synced = ChatProvider(
            id = "groq",
            name = "Groq",
            baseUrl = "https://api.groq.com/openai/v1/",
            apiKey = "gsk_test",
            models = listOf("llama", "qwen"),
            enabledModels = listOf("llama"),
            activeModel = "llama",
            syncToShell = true,
        )
        val chatOnly = synced.copy(id = "other", name = "Other", syncToShell = false)
        val custom = ChatProviderSync.customProviders(listOf(synced, chatOnly))
        assertEquals(1, custom.size)
        assertEquals("vault-groq", custom.single().id)
        assertEquals("llama", custom.single().modelId)
        assertEquals("https://api.groq.com/openai/v1", custom.single().baseUrl)
        assertEquals(listOf("llama"), custom.single().models)
        assertEquals("gsk_test", custom.single().apiKey)
    }

    @Test
    fun `chat request json includes messages images thinking and endpoint specific keys`() {
        val messages = listOf(
            ChatApiMessage("system", "sys"),
            ChatApiMessage("user", "look", listOf("data:image/jpeg;base64,AAAA")),
        )
        val local = ChatClient.buildRequestJson(
            ChatCompletionRequest(
                endpointUrl = "http://127.0.0.1:11435/v1/chat/completions",
                apiKey = "tok",
                model = "local-model",
                messages = messages,
                temperature = 0.4,
                maxTokens = 512,
                thinking = true,
            ),
        )
        assertTrue(local.getBoolean("stream"))
        assertEquals("local-model", local.getString("model"))
        assertEquals(0.4, local.getDouble("temperature"), 0.0001)
        assertEquals(512, local.getInt("max_tokens"))
        assertTrue(local.getBoolean("enable_thinking"))
        assertTrue(local.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        val user = local.getJSONArray("messages").getJSONObject(1)
        val parts = user.getJSONArray("content")
        assertEquals("text", parts.getJSONObject(0).getString("type"))
        assertEquals("look", parts.getJSONObject(0).getString("text"))
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,AAAA",
            parts.getJSONObject(1).getJSONObject("image_url").getString("url"),
        )
        val system = local.getJSONArray("messages").getJSONObject(0)
        assertEquals("sys", system.getString("content"))

        val cloud = ChatClient.buildRequestJson(
            ChatCompletionRequest(
                endpointUrl = "https://api.groq.com/openai/v1/chat/completions",
                apiKey = "gsk",
                model = "llama",
                messages = listOf(ChatApiMessage("user", "hi")),
                thinking = true,
            ),
        )
        assertTrue(cloud.getBoolean("enable_thinking"))
        assertFalse(cloud.has("chat_template_kwargs"))
    }

    @Test
    fun `chat stream meter excludes prefill and post last token idle from decode speed`() {
        var now = 1_000_000_000L
        val meter = ChatStreamMeter(
            promptChars = 40,
            startedNs = 1_000_000_000L,
            clock = { now },
        )
        now += 100_000_000L // first token after 100 ms prefill
        meter.onToken(2)
        val afterFirst = meter.snapshot()
        assertEquals(100L, afterFirst.firstTokenMs)
        assertEquals(10, afterFirst.promptTokens) // ceil(40 / 4)
        assertEquals(1, afterFirst.completionTokens)
        assertEquals(100.0, afterFirst.prefillTokensPerSec, 0.0001)
        assertEquals(0.0, afterFirst.decodeTokensPerSec, 0.0001)

        now += 200_000_000L
        meter.onToken(2)
        now += 800_000_000L
        meter.onToken(2) // last token 1.0 s after first token
        meter.onUsage(promptTokens = 20, completionTokens = 5)
        val snap = meter.snapshot()
        assertEquals(20, snap.promptTokens)
        assertEquals(5, snap.completionTokens)
        assertEquals(100L, snap.firstTokenMs)
        assertEquals(1000L, snap.decodeMs)
        assertEquals(200.0, snap.prefillTokensPerSec, 0.0001) // 20 / 0.1 s
        assertEquals(4.0, snap.decodeTokensPerSec, 0.0001) // (5 - 1) / 1.0 s

        // A long idle gap after the last token changes nothing in a later reading.
        now += 30_000_000_000L
        val later = meter.snapshot()
        assertEquals(1000L, later.decodeMs)
        assertEquals(4.0, later.decodeTokensPerSec, 0.0001)
        assertEquals(200.0, later.prefillTokensPerSec, 0.0001)
    }

    @Test
    fun `chat markdown export includes reasoning tokens and image placeholders`() {
        val thread = ChatThreadEntity(
            id = "t1",
            title = "Test Chat",
            createdAt = 1L,
            updatedAt = 2L,
            providerId = "groq",
            modelId = "llama",
            promptPreset = ChatPromptPreset.ANDROID_KOTLIN.id,
            systemPrompt = ChatPromptPreset.ANDROID_KOTLIN.systemPrompt,
        )
        val messages = listOf(
            ChatMessageEntity(
                id = "m1",
                threadId = "t1",
                role = "user",
                content = "Hi",
                createdAt = 1L,
                imagesJson = """["data:image/jpeg;base64,AA"]""",
            ),
            ChatMessageEntity(
                id = "m2",
                threadId = "t1",
                role = "assistant",
                content = "Hello **there**",
                reasoning = "think step",
                createdAt = 2L,
                promptTokens = 10,
                completionTokens = 4,
                prefillTokensPerSec = 12.5,
                decodeTokensPerSec = 3.25,
            ),
        )
        val md = ChatExport.toMarkdown(thread, messages)
        assertTrue(md.startsWith("# Test Chat"))
        assertTrue(md.contains("- Model: `llama`"))
        assertTrue(md.contains("- Provider: `groq`"))
        assertTrue(md.contains("## User"))
        assertTrue(md.contains("## Assistant"))
        assertTrue(md.contains("_ [".replace(" ", "") + "1 image attachment(s)]_"))
        assertTrue(md.contains("<details>"))
        assertTrue(md.contains("think step"))
        assertTrue(md.contains("Hello **there**"))
        assertTrue(md.contains("in 10 · out 4"))
        assertTrue(md.contains("prefill 12.5 t/s"))
        assertTrue(md.contains("decode 3.3 t/s"))
        assertEquals("test-chat", ChatExport.slug("Test Chat!!"))
        assertEquals("chat", ChatExport.slug("   "))
        assertEquals(listOf("a", "b"), ChatExport.imageList("""["a","b"]"""))
        assertEquals(emptyList<String>(), ChatExport.imageList("not json"))
        assertEquals("0.0", ChatExport.formatRate(Double.NaN))
    }

    @Test
    fun `markdown code highlighting preserves plain text and styles tokens`() {
        val code = "fun main() {\n  val answer = 42 // comment\n  println(\"hi\")\n}"
        val annotated = highlightCode("kotlin", code)
        assertEquals(code, annotated.text)
        assertTrue(annotated.spanStyles.isNotEmpty())
        assertTrue(
            "keyword should be styled",
            annotated.spanStyles.any { it.item.color == Palette.Purple },
        )
        assertTrue(
            "string should be styled",
            annotated.spanStyles.any { it.item.color == Palette.Green },
        )
        assertTrue(
            "comment should be styled",
            annotated.spanStyles.any { it.item.color == Palette.TextFaint },
        )
        assertNotNull(annotated)
    }
}

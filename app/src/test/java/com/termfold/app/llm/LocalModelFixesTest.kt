package com.termfold.app.llm

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelFixesTest {

    @Test
    fun `Gemma write stream split into 1-7 char chunks keeps CSS and JS braces intact`() {
        val raw = "<|tool_call>call:write{filePath:<|\"|>welcome.html<|\"|>,content:<|\"|><!DOCTYPE html>\n" +
            "<html><style>body { color: #fff; } .box { margin: 0; }</style>" +
            "<script>function go() { const a = [\"x\", \"y\"]; }</script></html><|\"|>}<tool_call|>"
        val parser = OpenAiProtocol.ToolCallStreamParser(
            declaredTools = setOf("write"),
            enabled = true,
        )
        val events = ArrayList<ToolStreamEvent>()
        var index = 0
        var size = 1
        while (index < raw.length) {
            val end = minOf(raw.length, index + size)
            events += parser.feed(raw.substring(index, end))
            index = end
            size = if (size >= 7) 1 else size + 1
        }
        events += parser.finish()

        assertTrue(parser.sawToolCalls)
        assertTrue(events.none { it is ToolStreamEvent.Content && it.text.isNotBlank() })
        val calls = events.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }
        assertEquals(1, calls.size)
        assertEquals("write", calls[0].name)
        val args = JSONObject(calls[0].arguments)
        assertEquals("welcome.html", args.getString("filePath"))
        assertEquals(
            "<!DOCTYPE html>\n<html><style>body { color: #fff; } .box { margin: 0; }</style>" +
                "<script>function go() { const a = [\"x\", \"y\"]; }</script></html>",
            args.getString("content"),
        )
        assertTrue(calls[0].arguments.contains("\\n"))
        assertTrue(calls[0].arguments.contains("\\\""))
    }

    @Test
    fun `streaming write tool call emits delta tool_calls and finish_reason tool_calls`() {
        val status = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B · LiteRT-LM",
            backend = "LiteRT-LM · GPU",
            contextSize = 16384,
        )
        val tools = """[{"type":"function","function":{"name":"write","parameters":{"type":"object"}}}]"""
        val raw = "<|tool_call>call:write{filePath:<|\"|>welcome.html<|\"|>,content:<|\"|><!DOCTYPE html>\n" +
            "<html><style>body { color: #fff; } .box { margin: 0; }</style>" +
            "<script>function go() { const a = [\"x\", \"y\"]; }</script></html><|\"|>}<tool_call|>"
        val server = LocalHttpServer(0, "") { request, response ->
            LocalOpenAiHandler(
                statusProvider = { status },
                modelIdsProvider = { listOf("gemma-4-e4b-litertlm") },
                capabilitiesProvider = {
                    EngineCapabilities(
                        engine = EngineKind.LITERT_LM,
                        supportsVision = false,
                        supportsGpu = true,
                        supportsNpu = false,
                        supportsOpenCl = false,
                    )
                },
                generateBlocking = { _, onChunk ->
                    var index = 0
                    var size = 1
                    while (index < raw.length) {
                        val end = minOf(raw.length, index + size)
                        onChunk(raw.substring(index, end))
                        index = end
                        size = if (size >= 7) 1 else size + 1
                    }
                    raw
                },
            ).handle(request, response)
        }
        val port = server.start()
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put("stream", true)
                .put("max_tokens", 8192)
                .put("tools", org.json.JSONArray(tools))
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject().put("role", "user").put("content", "Write welcome.html"),
                    ),
                )
                .toString()
            val payload = body.toByteArray(StandardCharsets.UTF_8)
            val response = Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
                socket.soTimeout = 5000
                val head = "POST /v1/chat/completions HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${payload.size}\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(StandardCharsets.UTF_8))
                    write(payload)
                    flush()
                }
                val text = String(BufferedInputStream(socket.getInputStream()).readBytes(), StandardCharsets.UTF_8)
                text.substringAfter("\r\n\r\n")
            }
            val eventJson = response.lines()
                .filter { it.startsWith("data: {") }
                .map { JSONObject(it.removePrefix("data: ").trim()) }
            val toolChunk = eventJson.firstOrNull { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("delta").has("tool_calls")
            }
            assertTrue("expected a delta.tool_calls chunk in $response", toolChunk != null)
            val call = toolChunk!!.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("delta").getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("write", call.getJSONObject("function").getString("name"))
            val args = JSONObject(call.getJSONObject("function").getString("arguments"))
            assertEquals("welcome.html", args.getString("filePath"))
            assertTrue(args.getString("content").contains("body { color: #fff; }"))
            assertTrue(args.getString("content").contains("function go() { const a = [\"x\", \"y\"]; }"))
            val finish = eventJson.firstOrNull { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0).optString("finish_reason") == "tool_calls"
            }
            assertTrue("expected finish_reason tool_calls", finish != null)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `complete Gemma call without final close tag still emits at onDone`() {
        val raw = "<|tool_call>call:write{path:<|\"|>a.txt<|\"|>,content:<|\"|>hello {world}<|\"|>}"
        val parser = OpenAiProtocol.ToolCallStreamParser(setOf("write"), enabled = true)
        val events = ArrayList<ToolStreamEvent>()
        raw.chunked(3).forEach { events += parser.feed(it) }
        events += parser.finish()
        val call = events.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }.single()
        val args = JSONObject(call.arguments)
        assertEquals("a.txt", args.getString("path"))
        assertEquals("hello {world}", args.getString("content"))
    }

    @Test
    fun `truncated Gemma tool call recovers complete pairs as strict JSON and reports failure`() {
        val raw = "<|tool_call>call:write{filePath:<|\"|>broken.html<|\"|>,content:<|\"|><div>{unterminated"
        var failureReason: String? = null
        var failureRaw: String? = null
        val parser = OpenAiProtocol.ToolCallStreamParser(
            declaredTools = setOf("write"),
            enabled = true,
            onParseFailure = { reason, snippet ->
                failureReason = reason
                failureRaw = snippet
            },
        )
        val events = ArrayList<ToolStreamEvent>()
        raw.chunked(5).forEach { events += parser.feed(it) }
        events += parser.finish()

        assertTrue(parser.sawToolCalls)
        val calls = events.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }
        assertEquals(1, calls.size)
        assertEquals("write", calls[0].name)
        val args = JSONObject(calls[0].arguments)
        assertEquals("broken.html", args.getString("filePath"))
        assertFalse("incomplete content must not be committed", args.has("content"))
        assertFalse(calls[0].arguments.contains("<|\"|>"))
        assertFalse(calls[0].arguments.contains("<|tool_call>"))
        // Raw tool-call markup and body must never leak into delta.content.
        val content = events.filterIsInstance<ToolStreamEvent.Content>().joinToString("") { it.text }
        assertFalse(content.contains("call:write"))
        assertFalse(content.contains("unterminated"))
        assertFalse(content.contains("<|tool_call>"))
        assertFalse(failureReason.isNullOrBlank())
        assertTrue(failureRaw.orEmpty().contains("broken.html"))
        assertTrue(failureRaw.orEmpty().contains("unterminated"))
    }

    @Test
    fun `truncated Gemma wrapper and unquoted braces recover strict JSON`() {
        val raw = "<|tool_call>call:write({filePath:<|\"|>page.html<|\"|>,content:<|\"|>body { color: red; }<|\"|>,extra:<|\"|>ignored"
        val result = GemmaToolCallParser.parseStrict(
            raw.removePrefix("<|tool_call>"),
            setOf("write"),
        )
        assertTrue(result.toString(), result.recovered)
        assertFalse(result.complete)
        val call = result.calls.single()
        val args = JSONObject(call.arguments)
        assertEquals("page.html", args.getString("filePath"))
        assertEquals("body { color: red; }", args.getString("content"))
        // Strict RFC-8259 JSON: no Gemma delimiters and JSONObject can round-trip it.
        assertEquals(args.toString(), JSONObject(call.arguments).toString())
        assertTrue(result.failureReason.orEmpty().contains("Recovered"))
    }

    @Test
    fun `streaming truncated Gemma call reports length stop reason and last 120 chars without leaking raw body`() {
        val status = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B · LiteRT-LM",
            backend = "LiteRT-LM · GPU",
            contextSize = 16384,
        )
        val raw = "<|tool_call>call:write{filePath:<|\"|>broken.html<|\"|>,content:<|\"|><div>" +
            "x".repeat(180) + "{unterminated"
        val failures = ArrayList<Pair<String, String>>()
        val server = LocalHttpServer(0, "") { request, response ->
            LocalOpenAiHandler(
                statusProvider = { status },
                modelIdsProvider = { listOf("gemma-4-e4b-litertlm") },
                capabilitiesProvider = {
                    EngineCapabilities(
                        engine = EngineKind.LITERT_LM,
                        supportsVision = false,
                        supportsGpu = true,
                        supportsNpu = false,
                        supportsOpenCl = false,
                    )
                },
                generateBlocking = { _, onChunk ->
                    raw.chunked(9).forEach(onChunk)
                    raw
                },
                onToolParseFailure = { reason, details -> failures += reason to details },
            ).handle(request, response)
        }
        val port = server.start()
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put("stream", true)
                .put("max_tokens", 8192)
                .put("tools", org.json.JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"write\",\"parameters\":{\"type\":\"object\"}}}]"))
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject().put("role", "user").put("content", "Write broken.html"),
                    ),
                )
                .toString()
            val payload = body.toByteArray(StandardCharsets.UTF_8)
            val response = Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
                socket.soTimeout = 5000
                val head = "POST /v1/chat/completions HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${payload.size}\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(StandardCharsets.UTF_8))
                    write(payload)
                    flush()
                }
                val text = String(BufferedInputStream(socket.getInputStream()).readBytes(), StandardCharsets.UTF_8)
                text.substringAfter("\r\n\r\n")
            }
            val events = response.lines()
                .filter { it.startsWith("data: {") }
                .map { JSONObject(it.removePrefix("data: ").trim()) }
            val contentText = events.joinToString("") { chunk ->
                chunk.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?.optString("content").orEmpty()
            }
            assertFalse("raw tool body leaked into content: $contentText", contentText.contains("call:write"))
            assertFalse(contentText.contains("<|tool_call>"))
            assertFalse(contentText.contains("unterminated"))
            assertFalse(contentText.contains("<|\"|>"))
            val toolChunk = events.firstOrNull { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta").has("tool_calls")
            }
            assertTrue("expected recovered tool call delta", toolChunk != null)
            val call = toolChunk!!.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("delta").getJSONArray("tool_calls").getJSONObject(0)
            val args = JSONObject(call.getJSONObject("function").getString("arguments"))
            assertEquals("broken.html", args.getString("filePath"))
            val finish = events.firstOrNull { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0).optString("finish_reason") == "tool_calls"
            }
            assertTrue("expected finish_reason tool_calls", finish != null)
            assertEquals(1, failures.size)
            val details = failures[0].second
            assertTrue(details.contains("Raw length: ${raw.length} chars"))
            assertTrue(details.contains("Stop reason: stop"))
            assertTrue("details must include exact last 120 chars: $details", details.endsWith(raw.takeLast(120)))
            assertTrue(failures[0].first.contains("Recovered") || failures[0].first.contains("truncated"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `OpenCode config sets context output and compaction guard at 8192 vs 16384`() {
        val server = ServerConfig(port = 11435, token = "tok")
        fun build(ctx: Int): JSONObject {
            val wired = listOf(WiredLocalModel("gemma", "Gemma 4 E4B", ctx, supportsVision = true))
            return JSONObject(LocalWiring.openCodeConfigJson(wired, server, "gemma"))
        }

        val small = build(8192)
        val smallModel = small.getJSONObject("provider")
            .getJSONObject(LocalWiring.PROVIDER_ID)
            .getJSONObject("models")
            .getJSONObject("gemma")
        assertEquals(8192, smallModel.getJSONObject("limit").getInt("context"))
        assertEquals(4096, smallModel.getJSONObject("limit").getInt("output"))
        assertFalse(small.getJSONObject("compaction").getBoolean("auto"))

        val large = build(16384)
        val largeModel = large.getJSONObject("provider")
            .getJSONObject(LocalWiring.PROVIDER_ID)
            .getJSONObject("models")
            .getJSONObject("gemma")
        assertEquals(16384, largeModel.getJSONObject("limit").getInt("context"))
        assertEquals(8192, largeModel.getJSONObject("limit").getInt("output"))
        assertFalse(large.has("compaction"))
        assertTrue(LocalWiring.compactionAutoAllowed(16384))
        assertFalse(LocalWiring.compactionAutoAllowed(8192))
    }

    @Test
    fun `terminal status visual mapping follows live phase and keeps loaded green after prior error`() {
        assertTrue(LocalModelStatusIndicator.backendShortLabel("LiteRT-LM · GPU") == "GPU")
        assertTrue(LocalModelStatusIndicator.backendShortLabel("CPU (SIMD)") == "CPU")

        // A healthy loaded engine stays green/Loaded even when stale prior error text existed.
        val loadedAfterPriorError = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B · LiteRT-LM",
            backend = "LiteRT-LM · GPU",
            contextSize = 16384,
            error = "previous load failure",
            errorDetails = "stale stack",
            generationError = "previous generation failed",
            generationErrorDetails = "stale generation detail",
        )
        assertEquals(
            LocalModelStatusVisual.RUNNING,
            LocalModelStatusIndicator.visual(
                loadedAfterPriorError,
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            "Loaded",
            LocalModelStatusIndicator.statusLabel(
                loadedAfterPriorError,
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        for (lane in listOf("terminal bar indicator", "quick sheet")) {
            assertTrue(
                "$lane must show Loaded for active loaded phase",
                LocalModelStatusIndicator.statusLabel(
                    loadedAfterPriorError,
                    localModeOn = true,
                    serviceAlive = true,
                ) == "Loaded",
            )
        }

        assertEquals(
            LocalModelStatusVisual.RUNNING,
            LocalModelStatusIndicator.visual(
                EngineStatus(phase = "running"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            "Running",
            LocalModelStatusIndicator.statusLabel(
                EngineStatus(phase = "running"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            LocalModelStatusVisual.LOADING,
            LocalModelStatusIndicator.visual(
                EngineStatus(phase = "loading"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            "Loading",
            LocalModelStatusIndicator.statusLabel(
                EngineStatus(phase = "loading"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            LocalModelStatusVisual.ERROR,
            LocalModelStatusIndicator.visual(
                EngineStatus(phase = "error", error = "load failed"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )
        assertEquals(
            "Error",
            LocalModelStatusIndicator.statusLabel(
                EngineStatus(phase = "error", error = "load failed"),
                localModeOn = true,
                serviceAlive = true,
            ),
        )

        // Unexpected engine death while local mode is ON is red (Error/Stopped).
        assertEquals(
            LocalModelStatusVisual.ERROR,
            LocalModelStatusIndicator.visual(
                EngineStatus(phase = "loaded"),
                localModeOn = true,
                serviceAlive = false,
            ),
        )
        assertEquals(
            LocalModelStatusVisual.ERROR,
            LocalModelStatusIndicator.visual(
                EngineStatus(
                    phase = "stopped",
                    error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
                    userRequestedUnload = false,
                ),
                localModeOn = true,
                serviceAlive = false,
            ),
        )
        assertEquals(
            "Stopped",
            LocalModelStatusIndicator.statusLabel(
                EngineStatus(
                    phase = "stopped",
                    error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
                    userRequestedUnload = false,
                ),
                localModeOn = true,
                serviceAlive = false,
            ),
        )

        // Manual unload (stopped) and local mode OFF are muted gray Unloaded.
        assertEquals(
            LocalModelStatusVisual.IDLE,
            LocalModelStatusIndicator.visual(
                EngineStatus(phase = "stopped", userRequestedUnload = true),
                localModeOn = true,
                serviceAlive = false,
            ),
        )
        assertEquals(
            "Unloaded",
            LocalModelStatusIndicator.statusLabel(
                EngineStatus(phase = "stopped", userRequestedUnload = true),
                localModeOn = true,
                serviceAlive = false,
            ),
        )
        assertEquals(
            LocalModelStatusVisual.CLI_OFF,
            LocalModelStatusIndicator.visual(
                loadedAfterPriorError,
                localModeOn = false,
                serviceAlive = true,
            ),
        )
        assertEquals(
            "Loaded · CLI OFF",
            LocalModelStatusIndicator.statusLabel(
                loadedAfterPriorError,
                localModeOn = false,
                serviceAlive = true,
            ),
        )
    }

    @Test
    fun `terminal bar quick sheet and active card map loaded to green Loaded`() {
        fun source(relative: String): String = listOf(File(relative), File("app/$relative"))
            .first { it.isFile }
            .readText()

        val terminal = source("src/main/java/com/termfold/app/ui/screens/TerminalLocalModelStatus.kt")
        assertTrue(terminal.contains("val visual = LocalModelStatusIndicator.visual("))
        assertTrue(terminal.contains("val statusLabel = statusLabelFor("))
        assertTrue(
            terminal.contains(
                "LocalModelStatusIndicator.statusLabel(status, localModeOn, serviceAlive)",
            ),
        )
        assertTrue(terminal.contains("LocalModelStatusVisual.RUNNING -> Palette.Green"))
        assertTrue(terminal.contains("text = statusLabel,"))
        assertTrue(terminal.contains("R.string.terminal_local_status_loaded"))
        assertTrue(terminal.contains("R.string.terminal_local_status_unloaded"))

        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("<string name=\"terminal_local_status_loaded\">Loaded</string>"))
        assertTrue(strings.contains("<string name=\"terminal_local_status_unloaded\">Unloaded</string>"))
        assertTrue(strings.contains("<string name=\"local_models_phase_unloaded\">Unloaded</string>"))

        val screen = source("src/main/java/com/termfold/app/ui/screens/LocalModelsScreen.kt")
        assertTrue(screen.contains("\"loaded\", \"running\" -> Palette.Green"))
        assertTrue(screen.contains("status.phase == \"loaded\" -> stringResource(R.string.local_models_phase_loaded)"))
        assertTrue(screen.contains("else -> stringResource(R.string.local_models_phase_unloaded)"))
    }

    @Test
    fun `streaming json envelope with live unescaped html quotes emits tool_calls without leak`() {
        val html = """
            <!DOCTYPE html>
            <html><body>
            <a href="#" class="container" onclick="changeColor()">x</a>
            </body></html>
        """.trimIndent() + "\n"
        val raw = "{\"tool_calls\":[{\"name\":\"write_file\",\"arguments\":{\"path\":\"index.html\",\"content\":\"$html\"}}]}"
        val parser = OpenAiProtocol.ToolCallStreamParser(setOf("write_file"), enabled = true)
        val events = ArrayList<ToolStreamEvent>()
        raw.chunked(4).forEach { events += parser.feed(it) }
        events += parser.finish()
        assertTrue(parser.sawToolCalls)
        assertEquals(0, events.count { it is ToolStreamEvent.Content })
        val call = events.filterIsInstance<ToolStreamEvent.Calls>().flatMap { it.calls }.single()
        assertEquals("write_file", call.name)
        val args = JSONObject(call.arguments)
        assertEquals("index.html", args.getString("path"))
        assertEquals(html, args.getString("content"))
        assertTrue(call.arguments.contains("class=\\\"container\\\""))
    }
}

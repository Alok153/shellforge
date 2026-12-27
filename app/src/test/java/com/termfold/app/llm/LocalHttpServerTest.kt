package com.termfold.app.llm

import com.termfold.app.chat.ChatContextBudget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * End-to-end loopback HTTP tests: real [LocalHttpServer] on an ephemeral port, real sockets and
 * [LocalOpenAiHandler]. Covers auth, /health, /v1/models, JSON completions, SSE streaming and
 * OpenAI tools/tool_choice buffering into valid tool_call deltas.
 */
class LocalHttpServerTest {

    private data class HttpReply(
        val status: Int,
        val headers: Map<String, String>,
        val bodyBytes: ByteArray,
        val rawBytes: ByteArray,
    ) {
        val body: String get() = String(bodyBytes, StandardCharsets.UTF_8)
        val contentLength: Int? get() = headers["content-length"]?.toIntOrNull()
        fun json(): JSONObject = JSONObject(body)
    }

    private class Fixture(
        token: String = "secret-token",
        var status: EngineStatus = EngineStatus(
            phase = "loaded",
            engine = "llama.cpp",
            modelId = "qwen-local",
            modelName = "Qwen Local",
            backend = "CPU",
            contextSize = 4096,
            tokensPerSec = 23.5,
            rssMb = 1400.0,
            availableRamMb = 3200,
        ),
        var capabilities: EngineCapabilities? = EngineCapabilities(
            engine = EngineKind.LLAMA_CPP,
            supportsVision = false,
            supportsGpu = false,
            supportsNpu = false,
            supportsOpenCl = false,
        ),
        var generated: String = "Hello from local",
        val streamPieces: List<String> = listOf("Hel", "lo from ", "local"),
        var defaultThinking: Boolean = false,
        var maxTokensForLoaded: Int = 512,
    ) {
        var generateCalls = 0
        var lastRequest: GenerationRequest? = null
        var generateError: Throwable? = null
        var onUnload: (() -> Unit)? = null
        var diagnostics: List<OpenAiDiagnosticsEntry> = emptyList()
        // One handler instance per fixture (as in LocalLlmService) so the diagnostics ring rolls.
        private val handler = LocalOpenAiHandler(
            statusProvider = { status },
            modelIdsProvider = { listOf("qwen-local", "gemma-local") },
            capabilitiesProvider = { capabilities },
            generateBlocking = { request, onChunk ->
                generateCalls++
                lastRequest = request
                generateError?.let { throw it }
                if (request.stream) {
                    val pieces = if (streamPieces.isNotEmpty()) streamPieces else listOf(generated)
                    pieces.forEach(onChunk)
                    pieces.joinToString("")
                } else {
                    if (request.toolsJson.isNullOrBlank()) onChunk(generated)
                    generated
                }
            },
            maxTokensForLoaded = { maxTokensForLoaded },
            nowMillis = { 1_700_000_000_000L },
            defaultThinkingMode = { defaultThinking },
            onUnloadRequest = { onUnload?.invoke() },
            onDiagnostics = { diagnostics = it },
        )
        val server = LocalHttpServer(0, token) { request, response ->
            handler.handle(request, response)
        }
        val port: Int = server.start()

        fun close() = server.stop()

        fun request(
            method: String,
            path: String,
            body: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): HttpReply {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
                socket.soTimeout = 5000
                val payload = body?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
                val head = buildString {
                    append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:").append(port).append("\r\n")
                    append("Connection: close\r\n")
                    if (payload.isNotEmpty()) {
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ").append(payload.size).append("\r\n")
                    }
                    headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                    append("\r\n")
                }.toByteArray(StandardCharsets.UTF_8)
                socket.getOutputStream().apply {
                    write(head)
                    if (payload.isNotEmpty()) write(payload)
                    flush()
                }
                val bytes = BufferedInputStream(socket.getInputStream()).readBytes()
                val split = indexOfHeaderTerminator(bytes)
                assertTrue("HTTP response has headers", split > 0)
                val headText = String(bytes, 0, split, StandardCharsets.ISO_8859_1)
                val headLines = headText.split("\r\n")
                val status = headLines.first().split(' ')[1].toInt()
                val responseHeaders = LinkedHashMap<String, String>()
                headLines.drop(1).forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        responseHeaders[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                }
                val bodyBytes = bytes.copyOfRange(split + 4, bytes.size)
                return HttpReply(status, responseHeaders, bodyBytes, bytes)
            }
        }

        private fun indexOfHeaderTerminator(bytes: ByteArray): Int {
            for (i in 0..bytes.size - 4) {
                if (bytes[i] == '\r'.code.toByte() &&
                    bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() &&
                    bytes[i + 3] == '\n'.code.toByte()
                ) {
                    return i
                }
            }
            return -1
        }
    }

    private fun assertByteExactJson(reply: HttpReply) {
        val length = reply.contentLength
        assertTrue("Content-Length header is present", length != null)
        assertEquals("Content-Length equals UTF-8 byte count", reply.bodyBytes.size, length)
        assertEquals(
            "Body bytes decode as the complete UTF-8 JSON payload",
            reply.body.toByteArray(StandardCharsets.UTF_8).size,
            reply.bodyBytes.size,
        )
        assertTrue("Body is a complete JSON document", reply.body.trim().startsWith("{"))
        assertTrue("Body is a complete JSON document", reply.body.trim().endsWith("}"))
        assertEquals("close", reply.headers["connection"])
        reply.json()
    }

    @Test
    fun `health and models routes work with optional bearer or x-api-key auth`() {
        val fixture = Fixture()
        try {
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            val healthJson = health.json()
            assertEquals("ok", healthJson.getString("status"))
            assertEquals("loaded", healthJson.getString("phase"))
            assertEquals("llama.cpp", healthJson.getString("engine"))
            assertEquals("Qwen Local", healthJson.getString("model"))
            assertEquals("qwen-local", healthJson.getString("model_id"))
            assertEquals(true, healthJson.getBoolean("loaded"))
            assertFalse(healthJson.getBoolean("user_requested_unload"))
            assertEquals(23.5, healthJson.getDouble("tokens_per_sec"), 0.001)
            assertEquals(1400.0, healthJson.getDouble("rss_mb"), 0.001)
            assertEquals(4096, healthJson.getInt("context_size"))

            assertEquals(401, fixture.request("GET", "/v1/models").status)
            assertEquals(
                401,
                fixture.request("GET", "/v1/models", headers = mapOf("Authorization" to "Bearer wrong")).status,
            )
            val bearer = fixture.request(
                "GET",
                "/v1/models",
                headers = mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, bearer.status)
            val ids = bearer.json().getJSONArray("data").let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
            }
            assertTrue(ids.contains("qwen-local"))
            assertTrue(ids.contains("gemma-local"))

            val apiKey = fixture.request(
                "GET",
                "/v1/models",
                headers = mapOf("x-api-key" to "secret-token"),
            )
            assertEquals(200, apiKey.status)

            // Unknown routes return the OpenAI error shape.
            val missing = fixture.request("GET", "/v1/nope", headers = mapOf("Authorization" to "Bearer secret-token"))
            assertEquals(404, missing.status)
            assertTrue(missing.json().getJSONObject("error").getString("message").contains("/v1/nope"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `non streaming chat completion returns OpenAI JSON`() {
        val fixture = Fixture()
        try {
            val body = JSONObject()
                .put("model", "qwen-local")
                .put("messages", org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val unauth = fixture.request("POST", "/v1/chat/completions", body)
            assertEquals(401, unauth.status)

            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            val json = reply.json()
            assertEquals("chat.completion", json.getString("object"))
            assertEquals("qwen-local", json.getString("model"))
            val choice = json.getJSONArray("choices").getJSONObject(0)
            assertEquals("stop", choice.getString("finish_reason"))
            assertEquals("Hello from local", choice.getJSONObject("message").getString("content"))
            assertEquals(1, fixture.generateCalls)
            assertFalse(fixture.lastRequest!!.stream)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `streaming chat completion emits SSE chunks then finish and DONE`() {
        val fixture = Fixture()
        try {
            val body = JSONObject()
                .put("model", "qwen-local")
                .put("stream", true)
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Write code")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            assertEquals("text/event-stream; charset=utf-8", reply.headers["content-type"])
            assertTrue(reply.body.endsWith(OpenAiProtocol.SSE_DONE))
            val frames = reply.body.split("\n\n").map { it.trim() }.filter { it.startsWith("data: ") }
            assertTrue(frames.size >= 4)
            val deltas = frames.dropLast(2).map { frame ->
                JSONObject(frame.removePrefix("data: ").trim())
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("delta")
            }
            assertEquals("assistant", deltas.first().getString("role"))
            val content = deltas.joinToString("") { delta ->
                if (delta.has("content") && !delta.isNull("content")) delta.getString("content") else ""
            }
            assertEquals("Hello from local", content)
            val finish = JSONObject(frames[frames.size - 2].removePrefix("data: ").trim())
            assertEquals(
                "stop",
                finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
            )
            assertTrue(fixture.lastRequest!!.stream)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `streaming gemma native tool call fragmented in tiny chunks never leaks tags`() {
        val raw = "<|tool_call>call:write{path:<|\"|>hello.html<|\"|>,content:<|\"|><!DOCTYPE html>\n<html><body><h1>Hello</h1></body></html><|\"|>}<tool_call|>"
        val random = java.util.Random(4242)
        val pieces = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            val len = 1 + random.nextInt(5)
            val end = minOf(raw.length, i + len)
            pieces += raw.substring(i, end)
            i = end
        }
        val fixture = Fixture(streamPieces = pieces)
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put("stream", true)
                .put("tool_choice", "auto")
                .put(
                    "tools",
                    org.json.JSONArray()
                        .put(
                            JSONObject().put("type", "function").put(
                                "function",
                                JSONObject().put("name", "write"),
                            ),
                        )
                        .put(
                            JSONObject().put("type", "function").put(
                                "function",
                                JSONObject().put("name", "read"),
                            ),
                        ),
                )
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Create hello.html")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            val frames = reply.body.split("\n\n").map { it.trim() }.filter { it.startsWith("data: ") }
            val content = StringBuilder()
            val calls = ArrayList<JSONObject>()
            frames.forEach { frame ->
                val payload = frame.removePrefix("data: ").trim()
                if (payload == "[DONE]") return@forEach
                val choice = JSONObject(payload).getJSONArray("choices").getJSONObject(0)
                val delta = choice.optJSONObject("delta") ?: return@forEach
                if (delta.has("content") && !delta.isNull("content")) {
                    content.append(delta.getString("content"))
                }
                delta.optJSONArray("tool_calls")?.let { arr ->
                    for (j in 0 until arr.length()) calls += arr.getJSONObject(j)
                }
            }
            assertFalse("raw tool tag must never leak", content.contains("<|tool_call>"))
            assertFalse("raw closing tag must never leak", content.contains("<tool_call|>"))
            assertFalse(content.contains("call:write"))
            assertEquals(1, calls.size)
            val fn = calls[0].getJSONObject("function")
            assertEquals("write", fn.getString("name"))
            val args = JSONObject(fn.getString("arguments"))
            assertEquals("hello.html", args.getString("path"))
            assertEquals(
                "<!DOCTYPE html>\n<html><body><h1>Hello</h1></body></html>",
                args.getString("content"),
            )
            val finish = JSONObject(frames[frames.size - 2].removePrefix("data: ").trim())
            assertEquals(
                "tool_calls",
                finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `streaming prose before gemma tool call streams prose then tool delta`() {
        val raw = "First, I will read the current file.\n<|tool_call>call:read{path:<|\"|>hello.html<|\"|>}<tool_call|>"
        val pieces = raw.chunked(3)
        val fixture = Fixture(streamPieces = pieces)
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put("stream", true)
                .put(
                    "tools",
                    org.json.JSONArray().put(
                        JSONObject().put("type", "function").put(
                            "function",
                            JSONObject().put("name", "read"),
                        ),
                    ),
                )
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Read it")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            val frames = reply.body.split("\n\n").map { it.trim() }.filter { it.startsWith("data: ") }
            val content = StringBuilder()
            val calls = ArrayList<JSONObject>()
            frames.forEach { frame ->
                val payload = frame.removePrefix("data: ").trim()
                if (payload == "[DONE]") return@forEach
                val choice = JSONObject(payload).getJSONArray("choices").getJSONObject(0)
                val delta = choice.optJSONObject("delta") ?: return@forEach
                if (delta.has("content") && !delta.isNull("content")) {
                    content.append(delta.getString("content"))
                }
                delta.optJSONArray("tool_calls")?.let { arr ->
                    for (j in 0 until arr.length()) calls += arr.getJSONObject(j)
                }
            }
            assertEquals("First, I will read the current file.\n", content.toString())
            assertFalse(reply.body.contains("<|tool_call>"))
            assertEquals(1, calls.size)
            assertEquals("read", calls[0].getJSONObject("function").getString("name"))
            assertEquals(
                "{\"path\":\"hello.html\"}",
                calls[0].getJSONObject("function").getString("arguments"),
            )
            val finish = JSONObject(frames[frames.size - 2].removePrefix("data: ").trim())
            assertEquals(
                "tool_calls",
                finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `live unescaped HTML quotes in write_file JSON work non streaming and streaming`() {
        val html = """
<!DOCTYPE html>
<html>
<head>
<style>
body { margin: 0; }
.container { display: flex; color: rebeccapurple; }
</style>
</head>
<body>
<a href="#" class="container" onclick="changeColor()">Change color</a>
<script>function changeColor() { document.body.style.background = "black"; }</script>
</body>
</html>
""".trimIndent() + "\n"
        val broken = "{\"name\":\"write_file\",\"arguments\":{\"path\":\"index.html\",\"content\":\"$html\"}}"
        val raw = "<tool_call>$broken</tool_call>"
        val tools = org.json.JSONArray().put(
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
        )
        fun body(stream: Boolean): String = JSONObject()
            .put("model", "gemma-4-e4b-litertlm")
            .put("stream", stream)
            .put("tools", tools)
            .put(
                "messages",
                org.json.JSONArray().put(
                    JSONObject().put("role", "user").put("content", "Write index.html"),
                ),
            )
            .toString()
        val auth = mapOf("Authorization" to "Bearer secret-token")

        val nonStream = Fixture(streamPieces = emptyList(), generated = raw)
        try {
            val reply = nonStream.request("POST", "/v1/chat/completions", body(false), auth)
            assertEquals(reply.body, 200, reply.status)
            val choice = reply.json().getJSONArray("choices").getJSONObject(0)
            assertEquals("tool_calls", choice.getString("finish_reason"))
            val message = choice.getJSONObject("message")
            assertTrue(message.isNull("content"))
            val call = message.getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("write_file", call.getJSONObject("function").getString("name"))
            val args = JSONObject(call.getJSONObject("function").getString("arguments"))
            assertEquals("index.html", args.getString("path"))
            assertEquals(html, args.getString("content"))
        } finally {
            nonStream.close()
        }

        val stream = Fixture(streamPieces = raw.chunked(5), generated = raw)
        try {
            val reply = stream.request("POST", "/v1/chat/completions", body(true), auth)
            assertEquals(reply.body, 200, reply.status)
            val frames = reply.body.split("\n\n").map { it.trim() }.filter { it.startsWith("data: ") }
            val eventJson = frames.filter { it.startsWith("data: {") }
                .map { JSONObject(it.removePrefix("data: ").trim()) }
            val toolDelta = eventJson.firstOrNull { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("delta").has("tool_calls")
            }
            assertTrue("expected tool_calls delta in ${reply.body}", toolDelta != null)
            val call = toolDelta!!.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("delta").getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("write_file", call.getJSONObject("function").getString("name"))
            val args = JSONObject(call.getJSONObject("function").getString("arguments"))
            assertEquals("index.html", args.getString("path"))
            assertEquals(html, args.getString("content"))
            assertTrue(call.getJSONObject("function").getString("arguments").contains("class=\\\"container\\\""))
            assertTrue(eventJson.any { chunk ->
                chunk.getJSONArray("choices").getJSONObject(0).optString("finish_reason") == "tool_calls"
            })
            assertFalse(eventJson.any { chunk ->
                val delta = chunk.getJSONArray("choices").getJSONObject(0).optJSONObject("delta")
                val content = if (delta != null && !delta.isNull("content")) {
                    delta.optString("content")
                } else {
                    ""
                }
                content.contains("<html") || content.contains("<tool_call") || content.contains("<!DOCTYPE")
            })
            assertTrue(frames.last().startsWith("data: [DONE]"))
        } finally {
            stream.close()
        }
    }

    @Test
    fun `streaming with tools is buffered into valid tool_call deltas`() {
        val fixture = Fixture(
            streamPieces = emptyList(),
            generated = "{\"tool_calls\":[{\"name\":\"read_file\",\"arguments\":{\"path\":\"src/Main.kt\"}}]}",
        )
        try {
            val body = JSONObject()
                .put("model", "qwen-local")
                .put("stream", true)
                .put("tool_choice", "auto")
                .put(
                    "tools",
                    org.json.JSONArray().put(
                        JSONObject().put("type", "function").put(
                            "function",
                            JSONObject()
                                .put("name", "read_file")
                                .put("parameters", JSONObject().put("type", "object")),
                        ),
                    ),
                )
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Read Main")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            val frames = reply.body.split("\n\n").map { it.trim() }.filter { it.startsWith("data: ") }
            assertEquals(3, frames.size)
            val chunk = JSONObject(frames[0].removePrefix("data: ").trim())
            val delta = chunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
            assertTrue(delta.isNull("content"))
            val call = delta.getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("read_file", call.getJSONObject("function").getString("name"))
            assertEquals(
                "{\"path\":\"src/Main.kt\"}",
                call.getJSONObject("function").getString("arguments"),
            )
            val finish = JSONObject(frames[1].removePrefix("data: ").trim())
            assertEquals(
                "tool_calls",
                finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
            )
            assertEquals(OpenAiProtocol.SSE_DONE, frames[2] + "\n\n")
            // Raw tool JSON never leaks as user-visible content.
            assertFalse(reply.body.contains("\"content\":\"{\\\"tool_calls\\\""))

            // The tool prompt adapter + tool_choice were passed to the engine request.
            val sent = fixture.lastRequest!!
            assertTrue(sent.toolsJson!!.contains("read_file"))
            assertEquals("\"auto\"", sent.toolChoiceJson)
            assertTrue(OpenAiProtocol.adaptMessages(sent)[0].content.contains("Tool choice: \"auto\""))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `non streaming tools return OpenAI tool_calls and finish reason`() {
        val fixture = Fixture(
            streamPieces = emptyList(),
            generated = "{\"tool_calls\":[{\"id\":\"call_x\",\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"a\\\"}\"}]}",
        )
        try {
            val body = JSONObject()
                .put(
                    "tools",
                    org.json.JSONArray().put(
                        JSONObject().put("type", "function").put(
                            "function",
                            JSONObject().put("name", "read_file"),
                        ),
                    ),
                )
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Use tool")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(200, reply.status)
            val choice = reply.json().getJSONArray("choices").getJSONObject(0)
            assertEquals("tool_calls", choice.getString("finish_reason"))
            val message = choice.getJSONObject("message")
            assertTrue(message.isNull("content"))
            val call = message.getJSONArray("tool_calls").getJSONObject(0)
            assertEquals("call_x", call.getString("id"))
            assertEquals("read_file", call.getJSONObject("function").getString("name"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `errors are reported as OpenAI error JSON for unloaded model bad JSON and unsupported images`() {
        val fixture = Fixture()
        try {
            val auth = mapOf("Authorization" to "Bearer secret-token")
            val badJson = fixture.request("POST", "/v1/chat/completions", "{not json", auth)
            assertEquals(400, badJson.status)
            assertEquals(
                "invalid_request_error",
                badJson.json().getJSONObject("error").getString("type"),
            )

            val noMessages = fixture.request("POST", "/v1/chat/completions", "{}", auth)
            assertEquals(400, noMessages.status)

            val imageBody = JSONObject()
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject().put("role", "user").put(
                            "content",
                            org.json.JSONArray().put(
                                JSONObject().put("type", "image_url").put(
                                    "image_url",
                                    JSONObject().put("url", "data:image/png;base64,QUJD"),
                                ),
                            ),
                        ),
                    ),
                )
                .toString()
            val image = fixture.request("POST", "/v1/chat/completions", imageBody, auth)
            assertEquals(400, image.status)
            assertTrue(image.json().getJSONObject("error").getString("message").contains("Image input"))

            // Vision capability allows the image through to the engine.
            fixture.capabilities = EngineCapabilities(
                engine = EngineKind.LITERT_LM,
                supportsVision = true,
                supportsGpu = true,
                supportsNpu = true,
                supportsOpenCl = false,
            )
            val vision = fixture.request("POST", "/v1/chat/completions", imageBody, auth)
            assertEquals(200, vision.status)
            assertEquals(listOf("QUJD"), fixture.lastRequest!!.imagesBase64)

            // No model loaded -> 503 with actionable guidance.
            fixture.status = EngineStatus(phase = "idle", serverError = null)
            val unavailable = fixture.request(
                "POST",
                "/v1/chat/completions",
                JSONObject()
                    .put(
                        "messages",
                        org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
                    )
                    .toString(),
                auth,
            )
            assertEquals(503, unavailable.status)
            assertEquals(
                "service_unavailable",
                unavailable.json().getJSONObject("error").getString("type"),
            )
            assertTrue(unavailable.json().getJSONObject("error").getString("message").contains("Local Models"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `http health and generation errors never leak internal class names or raw throwable text`() {
        val fixture = Fixture()
        try {
            val raw = "NoClassDefFoundError: Could not initialize class com.termfold.app.llm.nativebridge.LlamaBridge"
            fixture.status = fixture.status.copy(phase = "error", error = raw)
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            val healthError = health.json().getString("error")
            assertFalse(healthError.contains("com.termfold"))
            assertFalse(healthError.contains("LlamaBridge"))
            assertFalse(healthError.contains("NoClassDefFoundError"))

            fixture.status = fixture.status.copy(phase = "loaded", error = null)
            fixture.generateError = NoClassDefFoundError(
                "Could not initialize class com.termfold.app.llm.nativebridge.LlamaBridge",
            )
            val body = JSONObject()
                .put("model", "qwen-local")
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")),
                )
                .toString()
            val reply = fixture.request(
                "POST",
                "/v1/chat/completions",
                body,
                mapOf("Authorization" to "Bearer secret-token"),
            )
            assertEquals(500, reply.status)
            val message = reply.json().getJSONObject("error").getString("message")
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("com.termfold"))
            assertFalse(message.contains("LlamaBridge"))
            assertFalse(message.contains("NoClassDefFoundError"))
            assertTrue(message.contains("native engine library"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `http responses return complete UTF-8 JSON and SSE with exact byte Content-Length`() {
        val longUnicode = "你好，本地模型！🚀 café naïve — " +
            "多字节内容用于验证 Content-Length 按 UTF-8 字节数而不是字符数计算。".repeat(24)
        val streamPieces = listOf("你好", "，本地", "模型 🚀", "！", "café")
        val fixture = Fixture(
            status = EngineStatus(
                phase = "loaded",
                engine = "llama.cpp",
                modelId = "qwen-local-模型",
                modelName = "Qwen 本地 🚀",
                backend = "GPU (OpenCL)",
                backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
                backendNote = "Adreno 830",
                contextSize = 4096,
                tokensPerSec = 12.5,
                rssMb = PreflightGuard.rssKiBToMb(4_893_760L),
                availableRamMb = 3200,
            ),
            generated = longUnicode,
            streamPieces = streamPieces,
        )
        val auth = mapOf("Authorization" to "Bearer secret-token")
        try {
            // GET /health: multibyte model name, accurate RSS, live backend reason.
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            assertByteExactJson(health)
            assertTrue(
                "Multibyte health body has more UTF-8 bytes than chars",
                health.body.length < health.contentLength!!,
            )
            val healthJson = health.json()
            assertEquals("Qwen 本地 🚀", healthJson.getString("model"))
            assertEquals("qwen-local-模型", healthJson.getString("model_id"))
            assertEquals(BackendReason.ADRENO_OPENCL_ACTIVE, healthJson.getString("backend_reason"))
            assertEquals(4779.06, healthJson.getDouble("rss_mb"), 0.01)

            // GET /v1/models: complete UTF-8 JSON with exact byte length.
            val models = fixture.request("GET", "/v1/models", headers = auth)
            assertEquals(200, models.status)
            assertByteExactJson(models)
            val ids = models.json().getJSONArray("data").let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
            }
            assertTrue(ids.contains("qwen-local-模型"))
            assertTrue(ids.contains("gemma-local"))

            // POST /v1/chat/completions (non-streaming): long multibyte answer arrives intact.
            val requestBody = JSONObject()
                .put("model", "qwen-local-模型")
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "你好")),
                )
                .toString()
            val chat = fixture.request("POST", "/v1/chat/completions", requestBody, auth)
            assertEquals(200, chat.status)
            assertByteExactJson(chat)
            assertTrue(chat.body.length < chat.contentLength!!)
            val content = chat.json().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            assertEquals(longUnicode, content)
            assertTrue(
                "Content-Length covers the full multibyte content plus JSON envelope",
                chat.contentLength!! > longUnicode.toByteArray(StandardCharsets.UTF_8).size,
            )

            // POST /v1/chat/completions (SSE): every frame is valid UTF-8 JSON and DONE is intact.
            val streamBody = JSONObject()
                .put("model", "qwen-local-模型")
                .put("stream", true)
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "流式")),
                )
                .toString()
            val sse = fixture.request("POST", "/v1/chat/completions", streamBody, auth)
            assertEquals(200, sse.status)
            assertEquals("text/event-stream; charset=utf-8", sse.headers["content-type"])
            assertEquals("close", sse.headers["connection"])
            assertFalse(sse.headers.containsKey("content-length"))
            assertTrue(sse.body.endsWith(OpenAiProtocol.SSE_DONE))
            val frames = sse.body.split("\n\n").map { it.trim() }
                .filter { it.startsWith("data: ") && it != OpenAiProtocol.SSE_DONE.trim() }
            assertTrue(frames.size >= streamPieces.size + 1)
            val deltas = frames.map { frame ->
                JSONObject(frame.removePrefix("data: ").trim())
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("delta")
            }
            assertEquals("assistant", deltas.first().getString("role"))
            val assembled = deltas.joinToString("") { delta ->
                if (delta.has("content") && !delta.isNull("content")) delta.getString("content") else ""
            }
            assertEquals(streamPieces.joinToString(""), assembled)
            val finish = JSONObject(frames.last().removePrefix("data: ").trim())
            assertEquals(
                "stop",
                finish.getJSONArray("choices").getJSONObject(0).getString("finish_reason"),
            )
            val rawText = String(sse.rawBytes, StandardCharsets.UTF_8)
            assertTrue(rawText.contains("你好"))
            assertTrue(rawText.contains("模型 🚀"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `loopback server only binds localhost and requires POST for chat`() {
        val fixture = Fixture(token = "")
        try {
            val wrongMethod = fixture.request("GET", "/v1/chat/completions")
            assertEquals(405, wrongMethod.status)
            assertEquals("POST", wrongMethod.headers["allow"])
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `health exposes live OpenCL diagnostics and system info verbatim`() {
        val activeReason = "Adreno 830 OpenCL active · n_gpu_layers=99 · f16 KV"
        val systemInfo = "CPU : ARMv8.2 = 1 | OpenCL : Adreno = 1 | "
        val fixture = Fixture(
            status = EngineStatus(
                phase = "loaded",
                engine = "llama.cpp",
                modelId = "qwen3.5-4b",
                modelName = "Qwen3.5 4B",
                backend = "GPU (OpenCL)",
                backendNote = "OpenCL GPU: Adreno (TM) 830",
                backendReason = activeReason,
                systemInfo = systemInfo,
                contextSize = 4096,
                modelBytes = 2_740_937_888L,
                tokensPerSec = 21.5,
                prefillTokensPerSec = 88.0,
                decodeTokensPerSec = 21.5,
                rssMb = 1400.0,
                availableRamMb = 3200L,
            ),
        )
        try {
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            val json = health.json()
            assertEquals(activeReason, json.getString("backend_reason"))
            assertEquals(systemInfo, json.getString("system_info"))
            assertEquals("OpenCL GPU: Adreno (TM) 830", json.getString("backend_note"))
            assertEquals(21.5, json.getDouble("decode_tokens_per_sec"), 0.001)
            assertEquals(88.0, json.getDouble("prefill_tokens_per_sec"), 0.001)
            assertEquals(2_740_937_888L, json.getLong("model_bytes"))
            assertEquals(3200L, json.getLong("available_ram_mb"))

            val dlerror = "libOpenCL.so: dlopen failed: library \"libOpenCL.so\" not found; " +
                "libOpenCL_adreno.so: dlopen failed: library \"libOpenCL_adreno.so\" not found"
            fixture.status = fixture.status.copy(
                backend = "CPU",
                backendReason = dlerror,
                systemInfo = null,
            )
            val fallbackJson = fixture.request("GET", "/health").json()
            assertEquals(dlerror, fallbackJson.getString("backend_reason"))
            assertTrue(fallbackJson.isNull("system_info"))

            val platformError = "libOpenCL.so: clGetPlatformIDs failed: CL_PLATFORM_NOT_FOUND_KHR (-1001)"
            fixture.status = fixture.status.copy(backendReason = platformError)
            assertEquals(platformError, fixture.request("GET", "/health").json().getString("backend_reason"))

            fixture.status = fixture.status.copy(backendReason = "OpenCL not compiled in")
            assertEquals(
                "OpenCL not compiled in",
                fixture.request("GET", "/health").json().getString("backend_reason"),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `health backend_reason carries combined OpenCL shim and ggml device diagnostics`() {
        val reason = "CPU (SIMD) fallback · OpenCL unavailable: OpenCL runtime unavailable" +
            " · shim: libOpenCL.so: dlopen failed: library \"libOpenCL.so\" not found" +
            " · ggml: device 'Adreno (TM) 830' OpenCL C version 1.2 below 2.0 required"
        val fixture = Fixture(
            status = EngineStatus(
                phase = "loaded",
                engine = "llama.cpp",
                modelId = "qwen-local",
                modelName = "Qwen Local",
                backend = "CPU (SIMD)",
                backendNote = "CPU (SIMD) fallback",
                backendReason = reason,
                contextSize = 4096,
                rssMb = 1400.0,
                availableRamMb = 3200,
            ),
        )
        try {
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            assertByteExactJson(health)
            val json = health.json()
            assertEquals(reason, json.getString("backend_reason"))
            assertEquals("CPU (SIMD) fallback", json.getString("backend_note"))
            val reported = json.getString("backend_reason")
            assertTrue(reported.contains("dlopen failed"))
            assertTrue(reported.contains("shim:"))
            assertTrue(reported.contains("ggml:"))
            assertTrue(reported.contains("OpenCL C version 1.2 below 2.0 required"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `loopback internal unload acknowledges and health reports manual stopped`() {
        val fixture = Fixture(
            status = EngineStatus(
                phase = "loaded",
                engine = "llama.cpp",
                modelId = "qwen-local",
                modelName = "Qwen Local",
                backend = "GPU (OpenCL)",
                backendNote = "Adreno 830",
                backendReason = BackendReason.ADRENO_OPENCL_ACTIVE,
                contextSize = 4096,
                modelBytes = 2_740_937_888L,
                rssMb = 2867.2,
                error = "stale error",
            ),
        )
        var unloadCalls = 0
        fixture.onUnload = { unloadCalls++ }
        try {
            // GET is rejected with 405 + Allow: POST and does not tear down the engine.
            val wrongMethod = fixture.request("GET", "/internal/unload")
            assertEquals(405, wrongMethod.status)
            assertEquals("POST", wrongMethod.headers["allow"])
            assertEquals(0, unloadCalls)

            // The loopback fallback works without any bearer token, even when auth is enabled.
            val reply = fixture.request("POST", "/internal/unload", "{}")
            assertEquals(200, reply.status)
            assertByteExactJson(reply)
            val json = reply.json()
            assertEquals("ok", json.getString("status"))
            assertTrue(json.getBoolean("unloading"))
            assertTrue(json.getBoolean("user_requested_unload"))
            assertEquals(1, unloadCalls)

            // The service reports loaded=false, phase=stopped and clears model/error fields.
            fixture.status = fixture.status.asManualUnloadStopped(now = 42L)
            val health = fixture.request("GET", "/health")
            assertEquals(200, health.status)
            val healthJson = health.json()
            assertFalse(healthJson.getBoolean("loaded"))
            assertEquals("stopped", healthJson.getString("phase"))
            assertTrue(healthJson.getBoolean("user_requested_unload"))
            assertTrue(healthJson.isNull("model"))
            assertTrue(healthJson.isNull("model_id"))
            assertTrue(healthJson.isNull("backend"))
            assertTrue(healthJson.isNull("backend_reason"))
            assertTrue(healthJson.isNull("error"))
            assertEquals(0.0, healthJson.getDouble("rss_mb"), 0.001)

            // A reload marks it running again and clears the manual flag.
            fixture.status = fixture.status.copy(phase = "loaded", userRequestedUnload = false, modelId = "qwen-local")
            val reloaded = fixture.request("GET", "/health").json()
            assertTrue(reloaded.getBoolean("loaded"))
            assertFalse(reloaded.getBoolean("user_requested_unload"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `thinking defaults off and request overrides control per request`() {
        val plan = "<" + "think>" + "Plan: check both modes." + "</" + "think>" + "\nAnswer: 42"
        val fixture = Fixture(generated = plan)
        val auth = mapOf("Authorization" to "Bearer secret-token")
        fun ask(extra: JSONObject.() -> Unit): HttpReply {
            val body = JSONObject()
                .put("model", "qwen3")
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Solve")),
                )
                .apply(extra)
            return fixture.request("POST", "/v1/chat/completions", body.toString(), auth)
        }
        try {
            // Default Thinking mode is OFF: no request override means enableThinking=false.
            assertFalse(fixture.defaultThinking)
            val defaultOff = ask { }
            assertEquals(200, defaultOff.status)
            val defaultOffMessage = defaultOff.json().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")
            assertEquals("Answer: 42", defaultOffMessage.getString("content"))
            assertFalse(defaultOffMessage.has("reasoning_content"))
            assertEquals(false, fixture.lastRequest!!.enableThinking)

            // Per-request enable_thinking=true turns reasoning on.
            val on = ask { put("enable_thinking", true) }
            assertEquals(200, on.status)
            val onMessage = on.json().getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            assertEquals("Answer: 42", onMessage.getString("content"))
            assertEquals("Plan: check both modes.", onMessage.getString("reasoning_content"))
            assertEquals(true, fixture.lastRequest!!.enableThinking)

            // Explicit false still wins over a model-level Thinking default.
            fixture.defaultThinking = true
            val off = ask { put("enable_thinking", false) }
            val offMessage = off.json().getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            assertEquals("Answer: 42", offMessage.getString("content"))
            assertFalse(offMessage.has("reasoning_content"))
            assertEquals(false, fixture.lastRequest!!.enableThinking)

            // chat_template_kwargs also overrides the default.
            val kwargs = ask {
                put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            }
            val kwargsMessage = kwargs.json().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")
            assertEquals("Answer: 42", kwargsMessage.getString("content"))
            assertFalse(kwargsMessage.has("reasoning_content"))
            assertEquals(false, fixture.lastRequest!!.enableThinking)

            // Without a request flag, the per-model toggle is honored.
            val defaultOn = ask { }
            val defaultOnMessage = defaultOn.json().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")
            assertEquals("Answer: 42", defaultOnMessage.getString("content"))
            assertEquals("Plan: check both modes.", defaultOnMessage.getString("reasoning_content"))
            assertEquals(true, fixture.lastRequest!!.enableThinking)

            val overrideOn = ask { put("enable_thinking", true) }
            val overrideMessage = overrideOn.json().getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")
            assertEquals("Answer: 42", overrideMessage.getString("content"))
            assertEquals("Plan: check both modes.", overrideMessage.getString("reasoning_content"))
            assertEquals(true, fixture.lastRequest!!.enableThinking)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `streaming separates reasoning_content and keeps think tokens out of content`() {
        val pieces = listOf("<thi", "nk>Plan</thi", "nk>\nAnswer")
        val fixture = Fixture(
            generated = pieces.joinToString(""),
            streamPieces = pieces,
        )
        val auth = mapOf("Authorization" to "Bearer secret-token")
        fun streamBody(extra: JSONObject.() -> Unit): String = JSONObject()
            .put("model", "qwen3")
            .put("stream", true)
            .put(
                "messages",
                org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Stream")),
            )
            .apply(extra)
            .toString()
        try {
            val on = fixture.request(
                "POST",
                "/v1/chat/completions",
                streamBody { put("enable_thinking", true) },
                auth,
            )
            assertEquals(200, on.status)
            val onFrames = on.body.split("\n\n").map { it.trim() }
                .filter { it.startsWith("data: ") && it != OpenAiProtocol.SSE_DONE.trim() }
            val onDeltas = onFrames.map { frame ->
                JSONObject(frame.removePrefix("data: ").trim())
                    .getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
            }
            val onReasoning = onDeltas.joinToString("") { delta ->
                if (delta.has("reasoning_content") && !delta.isNull("reasoning_content")) {
                    delta.getString("reasoning_content")
                } else ""
            }
            val onContent = onDeltas.joinToString("") { delta ->
                if (delta.has("content") && !delta.isNull("content")) delta.getString("content") else ""
            }
            assertEquals("Plan", onReasoning)
            assertEquals("Answer", onContent)
            assertFalse(onContent.contains("think"))
            assertFalse(onReasoning.contains("<"))
            assertEquals("assistant", onDeltas.first().getString("role"))
            assertEquals("Plan", onDeltas.first().getString("reasoning_content"))

            val off = fixture.request(
                "POST",
                "/v1/chat/completions",
                streamBody { put("enable_thinking", false) },
                auth,
            )
            assertEquals(200, off.status)
            assertFalse(off.body.contains("reasoning_content"))
            assertFalse(off.body.contains("Plan"))
            val offFrames = off.body.split("\n\n").map { it.trim() }
                .filter { it.startsWith("data: ") && it != OpenAiProtocol.SSE_DONE.trim() }
            val offContent = offFrames.joinToString("") { frame ->
                val delta = JSONObject(frame.removePrefix("data: ").trim())
                    .getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
                if (delta.has("content") && !delta.isNull("content")) delta.getString("content") else ""
            }
            assertEquals("Answer", offContent)
            assertEquals(false, fixture.lastRequest!!.enableThinking)
        } finally {
            fixture.close()
        }
    }

    private fun toolBody(extra: JSONObject.() -> Unit): String = JSONObject()
        .put("model", "qwen-local")
        .put(
            "messages",
            org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "Use a tool")),
        )
        .put(
            "tools",
            org.json.JSONArray().put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", "read_file")
                        .put("parameters", JSONObject().put("type", "object")),
                ),
            ),
        )
        .apply(extra)
        .toString()

    @Test
    fun `tool enabled requests ignore thinking toggle unless explicitly requested`() {
        // The model-level GUI Thinking toggle is ON.
        val fixture = Fixture(generated = "Plain tool-capable reply", defaultThinking = true)
        val auth = mapOf("Authorization" to "Bearer secret-token")
        try {
            // Tool requests without an explicit request flag must force thinking OFF so tool calls parse.
            val automatic = fixture.request("POST", "/v1/chat/completions", toolBody { }, auth)
            assertEquals(200, automatic.status)
            assertEquals(false, fixture.lastRequest!!.enableThinking)
            assertTrue(fixture.lastRequest!!.toolsJson!!.contains("read_file"))

            val streamed = fixture.request("POST", "/v1/chat/completions", toolBody { put("stream", true) }, auth)
            assertEquals(200, streamed.status)
            assertEquals(false, fixture.lastRequest!!.enableThinking)

            // Explicit enable_thinking=true always wins, even with tools.
            val explicitOn = fixture.request(
                "POST",
                "/v1/chat/completions",
                toolBody { put("enable_thinking", true) },
                auth,
            )
            assertEquals(200, explicitOn.status)
            assertEquals(true, fixture.lastRequest!!.enableThinking)

            // Explicit chat_template_kwargs override is honored too.
            val kwargsOff = fixture.request(
                "POST",
                "/v1/chat/completions",
                toolBody {
                    put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                },
                auth,
            )
            assertEquals(200, kwargsOff.status)
            assertEquals(false, fixture.lastRequest!!.enableThinking)

            // Non-tool requests still inherit the GUI/model default.
            val plain = JSONObject()
                .put("model", "qwen-local")
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
                )
                .toString()
            val inherited = fixture.request("POST", "/v1/chat/completions", plain, auth)
            assertEquals(200, inherited.status)
            assertEquals(true, fixture.lastRequest!!.enableThinking)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `handler applies dynamic default output budget and records rolling three turn diagnostics`() {
        val fixture = Fixture(streamPieces = emptyList(), generated = "short reply")
        val auth = mapOf("Authorization" to "Bearer secret-token")
        try {
            fixture.maxTokensForLoaded = 4096
            val auto = fixture.request("POST", "/v1/chat/completions", toolBody { }, auth)
            assertEquals(200, auto.status)
            assertEquals(ChatContextBudget.defaultMaxOutputTokens(4096), fixture.lastRequest!!.maxTokens)
            assertEquals(1365, fixture.lastRequest!!.maxTokens)

            fixture.maxTokensForLoaded = 2048
            val small = fixture.request("POST", "/v1/chat/completions", toolBody { }, auth)
            assertEquals(200, small.status)
            assertEquals(682, fixture.lastRequest!!.maxTokens)

            val explicit = fixture.request(
                "POST",
                "/v1/chat/completions",
                toolBody { put("max_tokens", 777) },
                auth,
            )
            assertEquals(200, explicit.status)
            assertEquals(777, fixture.lastRequest!!.maxTokens)

            // Four completions → ring keeps only the newest 3 with structured diagnostic fields.
            val plain = JSONObject()
                .put("model", "qwen-local")
                .put(
                    "messages",
                    org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
                )
                .toString()
            repeat(4) { fixture.request("POST", "/v1/chat/completions", plain, auth) }
            assertEquals(3, fixture.diagnostics.size)
            val latest = fixture.diagnostics.last()
            assertEquals("qwen-local", latest.model)
            assertEquals(0, latest.toolsCount)
            assertEquals(0, latest.thoughtChars)
            assertEquals("short reply".length, latest.rawOutputChars)
            assertEquals(0, latest.parsedToolCallsCount)
            assertEquals("stop", latest.finishReason)
            assertTrue(latest.rawHead.isNotBlank())
            assertTrue(latest.rawTail.isNotBlank())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `malformed tool output never returns a silent empty 200 and diagnostics record tools count`() {
        val fixture = Fixture(
            streamPieces = emptyList(),
            generated = "<tool_call>not a valid call</tool_call>",
            defaultThinking = true,
        )
        val auth = mapOf("Authorization" to "Bearer secret-token")
        try {
            val reply = fixture.request("POST", "/v1/chat/completions", toolBody { }, auth)
            assertEquals(200, reply.status)
            val choice = reply.json().getJSONArray("choices").getJSONObject(0)
            val message = choice.getJSONObject("message")
            assertFalse(message.isNull("content"))
            val content = message.optString("content")
            assertTrue("non-zero raw output must never produce empty content", content.isNotBlank())
            assertEquals(false, fixture.lastRequest!!.enableThinking)
            assertTrue(fixture.diagnostics.isNotEmpty())
            val entry = fixture.diagnostics.last()
            assertEquals(1, entry.toolsCount)
            assertTrue(entry.rawOutputChars > 0)
            assertEquals(0, entry.parsedToolCallsCount)
            assertTrue(entry.rawHead.isNotBlank())
            assertTrue(entry.format().contains("tools_count: 1"))
        } finally {
            fixture.close()
        }
    }
}

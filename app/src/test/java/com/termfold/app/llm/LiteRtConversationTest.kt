package com.termfold.app.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class LiteRtConversationTest {

    private fun locate(relative: String): File =
        listOf(File(relative), File("app/$relative")).first { it.isFile }

    private fun postJson(port: Int, path: String, body: String): Pair<Int, String> {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.soTimeout = 5000
            val payload = body.toByteArray(StandardCharsets.UTF_8)
            val head = "POST $path HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Connection: close\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${payload.size}\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(StandardCharsets.UTF_8))
                write(payload)
                flush()
            }
            val raw = BufferedInputStream(socket.getInputStream()).readBytes()
            val split = String(raw, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n")
            assertTrue("response must contain HTTP headers", split > 0)
            val headText = String(raw, 0, split, StandardCharsets.ISO_8859_1)
            val statusCode = headText.lineSequence().first().split(' ')[1].toInt()
            val responseBody = String(
                raw,
                split + 4,
                raw.size - (split + 4),
                StandardCharsets.UTF_8,
            )
            return statusCode to responseBody
        }
    }

    @Test
    fun `planner passes system instruction separately and keeps conversation history out of markers`() {
        val request = GenerationRequest(
            messages = listOf(
                ChatMessage("system", "You are terse."),
                ChatMessage("user", "First question"),
                ChatMessage("assistant", "First answer"),
                ChatMessage("tool", "file contents", toolCallId = "call_1"),
                ChatMessage("user", "Final question"),
            ),
        )
        val plan = LiteRtConversationPlanner.plan(request)
        assertEquals("You are terse.", plan.systemInstruction)
        assertEquals(
            listOf(
                LiteRtInitialMessage("user", "First question"),
                LiteRtInitialMessage("assistant", "First answer"),
                LiteRtInitialMessage("user", "Tool result (call_1):\nfile contents"),
            ),
            plan.history,
        )
        assertEquals("Final question", plan.userText)
        assertFalse(plan.systemInstruction.orEmpty().contains("<start_of_turn>"))
        assertFalse(plan.userText.contains("<start_of_turn>"))
    }

    @Test
    fun `parser combines all Content Text parts and extracts the thought channel`() {
        val parsed = LiteRtMessageParser.parse(
            texts = listOf("Visible ", "answer"),
            channels = mapOf(LiteRtMessageParser.THOUGHT_CHANNEL to "private plan"),
            finishReason = "stop",
        )
        assertEquals("Visible answer", parsed.text)
        assertEquals("private plan", parsed.thought)
        assertEquals("stop", parsed.finishReason)

        val unknownChannels = LiteRtMessageParser.parse(
            texts = listOf("Only visible"),
            channels = mapOf("other" to "ignored"),
        )
        assertEquals("", unknownChannels.thought)
        assertEquals("Only visible", unknownChannels.text)
        assertNull(unknownChannels.finishReason)
    }

    @Test
    fun `accumulator maps thought to reasoning only when thinking is enabled`() {
        val chunk = LiteRtMessageChunk(text = "Final", thought = "Step one")
        val thinkOpen = "\u003cthink\u003e"
        val thinkClose = "\u003c/think\u003e"

        val on = LiteRtReplyAccumulator(thinkingEnabled = true)
        val onChunks = on.onMessage(chunk) + on.finish()
        assertEquals(listOf(thinkOpen, "Step one", thinkClose, "Final"), onChunks)
        assertTrue(on.emittedThought)
        assertTrue(on.emittedContent)

        val off = LiteRtReplyAccumulator(thinkingEnabled = false)
        val offChunks = off.onMessage(chunk) + off.finish()
        assertEquals(listOf("Final"), offChunks)
        assertFalse(offChunks.contains(thinkOpen))
        assertFalse(offChunks.any { it.contains("Step one") })

        // A stream that ends inside the thought channel still closes the tag.
        val thoughtOnly = LiteRtReplyAccumulator(thinkingEnabled = true)
        val partial = thoughtOnly.onMessage(LiteRtMessageChunk(text = "", thought = "Still thinking"))
        assertEquals(listOf(thinkOpen, "Still thinking"), partial)
        assertEquals(listOf(thinkClose), thoughtOnly.finish())
    }

    @Test
    fun `runLiteRtStream waits for onDone and propagates asynchronous onError`() = runBlocking {
        val chunks = ArrayList<String>()
        val accumulator = LiteRtReplyAccumulator(thinkingEnabled = false)
        withTimeout(2000) {
            runLiteRtStream(accumulator, emit = chunks::add) { callback ->
                Thread {
                    Thread.sleep(15)
                    callback.onMessage(LiteRtMessageChunk(text = "Hello ", thought = "hidden"))
                    callback.onMessage(LiteRtMessageChunk(text = "world"))
                    callback.onDone()
                }.apply {
                    isDaemon = true
                    start()
                }
            }
        }
        assertEquals(listOf("Hello ", "world"), chunks)

        val error = IllegalStateException("native decoder exploded")
        val thrown = runCatching {
            withTimeout(2000) {
                runLiteRtStream(LiteRtReplyAccumulator(true), emit = {}) { callback ->
                    Thread {
                        Thread.sleep(15)
                        callback.onError(error)
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        }.exceptionOrNull()
        assertNotNull("onError must fail the stream instead of completing empty", thrown)
        assertEquals(IllegalStateException::class.java, thrown!!::class.java)
        assertEquals("native decoder exploded", thrown.message)
        assertTrue("cause chain must preserve the original Throwable", thrown === error || thrown.cause === error)
    }

    @Test
    fun `runLiteRtStream cancels native turn and waits for terminal callback on cancellation`() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val callbackAck = AtomicBoolean(false)
            lateinit var callbackRef: LiteRtStreamCallback
            val job = launch {
                try {
                    runLiteRtStream(
                        accumulator = LiteRtReplyAccumulator(false),
                        emit = {},
                        cancel = {
                            Thread {
                                Thread.sleep(30)
                                callbackAck.set(true)
                                callbackRef.onError(CancellationException("cancelled"))
                            }.apply {
                                isDaemon = true
                                start()
                            }
                        },
                        start = { callback ->
                            callbackRef = callback
                            started.complete(Unit)
                        },
                    )
                } catch (_: CancellationException) {
                    // Expected: cancellation is rethrown after the native callback acknowledges.
                }
            }
            started.await()
            job.cancelAndJoin()
            assertTrue("cleanup must wait for the terminal native callback", callbackAck.get())
        }

    @Test
    fun `LiteRT diagnostics preserve exact throwable and logcat tail`() {
        val error = IllegalStateException("native decoder exploded")
        val logcat = "E/LiteRT: kernel execution failed"
        val details = LiteRtGenerationDiagnostics.format(error, logcat)
        assertTrue(details.contains("java.lang.IllegalStateException: native decoder exploded"))
        assertTrue(details.contains("LiteRtConversationTest"))
        assertTrue(details.contains(LiteRtLogcat.HEADER))
        assertTrue(details.contains(logcat))

        val failure = LiteRtGenerationDiagnostics.failure(error, logcat)
        assertEquals("LiteRT-LM generation failed.", failure.message)
        assertEquals(details, failure.diagnostics)
        assertSame(error, failure.cause)
    }

    @Test
    fun `streamed LiteRT Content Text yields non-empty HTTP completion for gemma-4-e4b-litertlm`() {
        val status = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B · LiteRT-LM",
            backend = LiteRtFallback.CPU_LABEL,
            contextSize = 4096,
        )
        val server = LocalHttpServer(0, "") { request, response ->
            LocalOpenAiHandler(
                statusProvider = { status },
                modelIdsProvider = { listOf("gemma-4-e4b-litertlm") },
                capabilitiesProvider = {
                    EngineCapabilities(
                        engine = EngineKind.LITERT_LM,
                        supportsVision = false,
                        supportsGpu = true,
                        supportsNpu = true,
                        supportsOpenCl = false,
                    )
                },
                generateBlocking = { generation, onChunk ->
                    val full = StringBuilder()
                    runBlocking {
                        withTimeout(2000) {
                            runLiteRtStream(
                                accumulator = LiteRtReplyAccumulator(
                                    thinkingEnabled = generation.enableThinking == true,
                                ),
                                emit = { piece ->
                                    full.append(piece)
                                    onChunk(piece)
                                },
                                start = { callback ->
                                    Thread {
                                        callback.onMessage(
                                            LiteRtMessageChunk(
                                                text = "Visible answer",
                                                thought = "hidden",
                                            ),
                                        )
                                        callback.onDone()
                                    }.apply {
                                        isDaemon = true
                                        start()
                                    }
                                },
                            )
                        }
                    }
                    full.toString()
                },
            ).handle(request, response)
        }
        val port = server.start()
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject().put("role", "user").put("content", "Hello"),
                    ),
                )
                .put("max_tokens", 64)
                .toString()
            val (statusCode, responseBody) = postJson(port, "/v1/chat/completions", body)
            assertEquals(200, statusCode)
            val json = JSONObject(responseBody)
            val choice = json.getJSONArray("choices").getJSONObject(0)
            assertEquals("stop", choice.getString("finish_reason"))
            assertEquals(
                "Visible answer",
                choice.getJSONObject("message").getString("content"),
            )
            assertFalse(json.has("error"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `async LiteRT error returns structured HTTP 500 instead of 200 empty completion`() {
        val status = EngineStatus(
            phase = "loaded",
            engine = "LiteRT-LM",
            modelId = "gemma-4-e4b-litertlm",
            modelName = "Gemma 4 E4B · LiteRT-LM",
            backend = LiteRtFallback.CPU_LABEL,
            contextSize = 4096,
        )
        val server = LocalHttpServer(0, "") { request, response ->
            LocalOpenAiHandler(
                statusProvider = { status },
                modelIdsProvider = { listOf("gemma-4-e4b-litertlm") },
                capabilitiesProvider = {
                    EngineCapabilities(
                        engine = EngineKind.LITERT_LM,
                        supportsVision = false,
                        supportsGpu = true,
                        supportsNpu = true,
                        supportsOpenCl = false,
                    )
                },
                generateBlocking = { _, _ ->
                    val error = try {
                        runBlocking {
                            withTimeout(2000) {
                                runLiteRtStream(
                                    accumulator = LiteRtReplyAccumulator(true),
                                    emit = {},
                                    start = { callback ->
                                        Thread {
                                            Thread.sleep(15)
                                            callback.onError(
                                                IllegalStateException("native decoder exploded"),
                                            )
                                        }.apply {
                                            isDaemon = true
                                            start()
                                        }
                                    },
                                )
                            }
                        }
                        null
                    } catch (t: Throwable) {
                        t
                    }
                    throw LiteRtGenerationDiagnostics.failure(
                        requireNotNull(error),
                        "E/LiteRT: kernel execution failed",
                    )
                },
            ).handle(request, response)
        }
        val port = server.start()
        try {
            val body = JSONObject()
                .put("model", "gemma-4-e4b-litertlm")
                .put(
                    "messages",
                    org.json.JSONArray().put(
                        JSONObject().put("role", "user").put("content", "Hello"),
                    ),
                )
                .toString()
            val (statusCode, responseBody) = postJson(port, "/v1/chat/completions", body)
            assertEquals(500, statusCode)
            val json = JSONObject(responseBody)
            val error = json.getJSONObject("error")
            assertEquals("server_error", error.getString("type"))
            assertTrue(error.getString("message").isNotBlank())
            assertFalse(json.has("choices"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `LiteRT bridge reads Content Text and thought channel and backend uses Conversation API`() {
        val backend = locate("src/main/java/com/termfold/app/llm/LiteRtLmBackend.kt").readText()
        val conversation = locate("src/main/java/com/termfold/app/llm/LiteRtConversation.kt").readText()
        val bridge = locate("src/main/java/com/termfold/app/llm/LiteRtStreamBridge.kt").readText()

        assertTrue(backend.contains("eng.createConversation("))
        assertTrue(backend.contains("ConversationConfig("))
        assertTrue(backend.contains("systemInstruction = systemInstruction,"))
        assertTrue(backend.contains("initialMessages = initialMessages,"))
        assertTrue(backend.contains("samplerConfig = sampler,"))
        assertTrue(backend.contains("extraContext = extraContext,"))
        assertTrue(backend.contains("maxOutputToken = maxOutputToken,"))
        assertTrue(backend.contains("thinkingConfig = thinkingConfig,"))
        assertTrue(backend.contains("Contents.of(Content.Text("))
        assertTrue(backend.contains("Message.model(contents)"))
        assertTrue(backend.contains("Message.user(contents)"))
        assertTrue(backend.contains("\"enable_thinking\" to enableThinking"))
        assertTrue(backend.contains("conversation.sendMessageAsync("))
        assertTrue(backend.contains("contents = userContents,"))
        assertTrue(backend.contains("topK = request.topK.coerceAtLeast(1)"))
        assertTrue(backend.contains("maxOutputToken = request.maxTokens.coerceAtLeast(1)"))
        assertTrue(backend.contains("LiteRtStreamBridge.run("))
        assertTrue(backend.contains("LiteRtReplyAccumulator(enableThinking)"))
        assertTrue(backend.contains("LiteRtGenerationDiagnostics.failure(t)"))
        assertTrue(backend.contains("LiteRtLogcat.capture()"))
        assertTrue(backend.contains("activeConversation"))
        assertTrue(backend.contains("conversation.close()"))
        assertTrue(backend.contains("Log.e(TAG"))

        assertFalse(backend.contains("generateContentStream"))
        assertFalse(backend.contains("createSession"))
        assertFalse(backend.contains("SessionConfig"))
        assertFalse(backend.contains("InputData"))
        assertFalse(backend.contains("ResponseCallback"))
        assertFalse(backend.contains("toSinglePrompt"))
        assertFalse(backend.contains("adaptThinkingPrompt"))
        assertFalse(backend.contains("start_of_turn"))
        assertFalse(backend.contains("activeSession"))
        assertFalse("failed engine handle must never be closed", backend.contains("engine.close()"))

        assertTrue(bridge.contains("content is Content.Text"))
        assertTrue(bridge.contains("message.contents.contents"))
        assertTrue(bridge.contains("channels = message.channels"))
        assertTrue(bridge.contains("finishReason = message.finishReason"))
        assertTrue(bridge.contains("override fun onMessage(message: Message)"))
        assertTrue(bridge.contains("override fun onDone()"))
        assertTrue(bridge.contains("override fun onError(throwable: Throwable)"))

        assertTrue(conversation.contains("const val THOUGHT_CHANNEL = \"thought\""))
        assertTrue(conversation.contains("channels[THOUGHT_CHANNEL]"))
        assertTrue(conversation.contains("override fun onError(throwable: Throwable)"))
        assertTrue(conversation.contains("completeExceptionally(throwable)"))
        assertTrue(conversation.contains("LiteRtLogcat.capture()"))
        assertTrue(conversation.contains("LiteRtLogcat.HEADER"))
        assertTrue(conversation.contains("error.javaClass.name"))
        assertFalse(conversation.contains("engine.close()"))
    }
}

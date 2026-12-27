package com.termfold.app.llm

import com.termfold.app.chat.ChatContextBudget
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.UUID

/**
 * Routes the localhost OpenAI-compatible endpoints:
 *
 *  - `GET /health` — engine, model, live tokens/sec and RSS MB;
 *  - `POST /internal/unload` — loopback-only manual unload fallback when IPC is stale;
 *  - `GET /v1/models` — known local model ids;
 *  - `POST /v1/chat/completions` — JSON completion, SSE streaming, and OpenAI `tools` /
 *    `tool_choice` adaptation (buffered when tools are present so tool_call deltas stay valid).
 */
class LocalOpenAiHandler(
    private val statusProvider: () -> EngineStatus,
    private val modelIdsProvider: () -> List<String>,
    private val capabilitiesProvider: () -> EngineCapabilities?,
    private val generateBlocking: (GenerationRequest, (String) -> Unit) -> String,
    private val maxTokensForLoaded: () -> Int = { 512 },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val defaultThinkingMode: () -> Boolean = { false },
    private val onUnloadRequest: (() -> Unit)? = null,
    /** Surfaces tool-call parse failures in Local Models -> Details (reason, formatted details). */
    private val onToolParseFailure: ((reason: String, details: String) -> Unit)? = null,
    /** Receives the rolling last-3-turns diagnostics snapshot after every completion. */
    private val onDiagnostics: ((List<OpenAiDiagnosticsEntry>) -> Unit)? = null,
) {

    private val diagnosticsRing = OpenAiDiagnosticsRing(3)

    fun handle(request: LocalHttpRequest, response: LocalHttpResponse) {
        when {
            request.path == "/internal/unload" -> handleInternalUnload(request, response)
            request.path == "/health" -> handleHealth(request, response)
            request.path == "/v1/models" -> handleModels(request, response)
            request.path == "/v1/chat/completions" -> handleChat(request, response)
            else -> response.sendJson(
                404,
                OpenAiProtocol.errorJson("Unknown endpoint: ${request.path}", "invalid_request_error"),
            )
        }
    }

    private fun handleInternalUnload(request: LocalHttpRequest, response: LocalHttpResponse) {
        if (request.method != "POST") {
            response.sendJson(
                405,
                OpenAiProtocol.errorJson("Use POST /internal/unload", "invalid_request_error"),
                mapOf("Allow" to "POST"),
            )
            return
        }
        // Reply and close the loopback socket before scheduling teardown so the caller receives
        // the acknowledgement even though the engine process exits immediately afterwards.
        response.sendJson(
            200,
            JSONObject()
                .put("status", "ok")
                .put("unloading", true)
                .put("user_requested_unload", true)
                .toString(),
        )
        runCatching { onUnloadRequest?.invoke() }
    }

    private fun handleHealth(request: LocalHttpRequest, response: LocalHttpResponse) {
        if (request.method != "GET") {
            response.sendJson(
                405,
                OpenAiProtocol.errorJson("Use GET /health", "invalid_request_error"),
                mapOf("Allow" to "GET"),
            )
            return
        }
        val status = statusProvider()
        val json = JSONObject()
            .put("status", "ok")
            .put("phase", status.phase)
            .put("loaded", status.isLoaded)
            .put("user_requested_unload", status.userRequestedUnload)
            .put("engine", status.engine ?: "none")
            .put("model", status.modelName ?: status.modelId ?: JSONObject.NULL)
            .put("model_id", status.modelId ?: JSONObject.NULL)
            .put("tokens_per_sec", round2(status.tokensPerSec))
            .put("prefill_tokens_per_sec", round2(status.prefillTokensPerSec))
            .put("decode_tokens_per_sec", round2(status.decodeTokensPerSec))
            .put("rss_mb", round2(status.rssMb))
            .put("available_ram_mb", status.availableRamMb ?: JSONObject.NULL)
            .put("context_size", status.contextSize)
            .put("cached_prompt_tokens", status.cachedPromptTokens)
            .put("prefilled_tokens", status.prefilledTokens)
            .put("model_bytes", status.modelBytes)
            .put("moe_streaming", status.moeStreaming)
            .put("backend", status.backend ?: JSONObject.NULL)
            // Native backend diagnostics are exposed verbatim so the real device/OpenCL probe
            // result and llama_print_system_info() reach /health and ACTIVE MODEL Details intact.
            .put(
                "backend_note",
                status.backendNote?.takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put(
                "backend_reason",
                status.resolvedBackendReason()?.takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put(
                "system_info",
                status.systemInfo?.takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put(
                "mmproj_status",
                status.mmprojStatus?.takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put(
                "open_cl_cache",
                status.openClCache?.takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put(
                "error",
                LocalLlmErrors.sanitizeText(status.error).takeIf { it.isNotBlank() } ?: JSONObject.NULL,
            )
            .put("time", nowMillis())
        response.sendJson(200, json.toString())
    }

    private fun handleModels(request: LocalHttpRequest, response: LocalHttpResponse) {
        if (request.method != "GET") {
            response.sendJson(
                405,
                OpenAiProtocol.errorJson("Use GET /v1/models", "invalid_request_error"),
                mapOf("Allow" to "GET"),
            )
            return
        }
        val status = statusProvider()
        val ids = LinkedHashSet<String>()
        status.modelId?.takeIf { it.isNotBlank() }?.let { ids += it }
        modelIdsProvider().forEach { if (it.isNotBlank()) ids += it }
        response.sendJson(200, OpenAiProtocol.modelsJson(ids.toList(), nowMillis() / 1000))
    }

    private fun handleChat(request: LocalHttpRequest, response: LocalHttpResponse) {
        if (request.method != "POST") {
            response.sendJson(
                405,
                OpenAiProtocol.errorJson("Use POST /v1/chat/completions", "invalid_request_error"),
                mapOf("Allow" to "POST"),
            )
            return
        }
        val body = try {
            JSONObject(request.bodyText())
        } catch (t: Throwable) {
            response.sendJson(
                400,
                OpenAiProtocol.errorJson(
                    LocalLlmErrors.fromThrowable(
                        t,
                        "Request body must be valid JSON.",
                        fallbackReason = LocalLlmErrors.INVALID_REASON,
                    ).message,
                    "invalid_request_error",
                ),
            )
            return
        }
        val generation = try {
            OpenAiProtocol.parseRequest(body)
        } catch (t: Throwable) {
            response.sendJson(
                400,
                OpenAiProtocol.errorJson(
                    LocalLlmErrors.fromThrowable(
                        t,
                        "Invalid chat completion request.",
                        fallbackReason = LocalLlmErrors.INVALID_REASON,
                    ).message,
                    "invalid_request_error",
                ),
            )
            return
        }

        val status = statusProvider()
        if (!status.isLoaded) {
            response.sendJson(
                503,
                OpenAiProtocol.errorJson(
                    "No local model is loaded. Open Settings → Local Models and load a model first.",
                    "service_unavailable",
                ),
            )
            return
        }
        val caps = capabilitiesProvider()
        if (generation.imagesBase64.isNotEmpty() && caps?.supportsVision != true) {
            response.sendJson(
                400,
                OpenAiProtocol.errorJson(
                    "Image input is not supported by the loaded local engine; use text/code or a LiteRT-LM Gemma 4 vision model.",
                    "invalid_request_error",
                ),
            )
            return
        }

        val effectiveGeneration = when {
            // Explicit request value (Chat GUI toggle, API client) always wins.
            generation.enableThinking != null -> generation
            // Tool-enabled CLI requests (OpenCode/Pi) must not inherit the GUI Thinking toggle;
            // thinking has to be explicitly requested for tool calls to stay parseable.
            !generation.toolsJson.isNullOrBlank() -> generation.copy(enableThinking = false)
            else -> generation.copy(enableThinking = defaultThinkingMode())
        }
        val withBudget = if (
            !body.has("max_tokens") && !body.has("max_completion_tokens")
        ) {
            // Dynamic default output budget: small local windows 512..4096, large up to 16384.
            effectiveGeneration.copy(
                maxTokens = ChatContextBudget.defaultMaxOutputTokens(maxTokensForLoaded()),
            )
        } else {
            effectiveGeneration
        }
        val thinkingEnabled = effectiveGeneration.enableThinking != false

        val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
        val created = nowMillis() / 1000
        val model = effectiveGeneration.model.ifBlank { status.modelId ?: "local-model" }
        val promptEstimate = effectiveGeneration.messages.sumOf { estimateTokens(it.content) }

        if (!effectiveGeneration.stream) {
            try {
                val full = generateBlocking(withBudget) { }
                val stopReason = toolStopReason(full, withBudget.maxTokens)
                val parseFailures = ArrayList<Pair<String, String>>()
                val routed = OpenAiProtocol.route(
                    request = withBudget,
                    generatedText = full,
                    hitTokenLimit = stopReason.startsWith("length"),
                    onParseFailure = { reason, raw -> parseFailures += reason to raw },
                )
                for ((reason, raw) in parseFailures) {
                    reportToolParseFailure(reason, raw, stopReason)
                }
                // A non-streaming call with non-zero raw output must never return a silent empty
                // 200: fall back to cleaned visible text (or a diagnostic notice) when needed.
                val routedFinal = if (
                    routed.toolCalls.isEmpty() && routed.content.isBlank() && full.isNotBlank()
                ) {
                    val cleaned = cleanFallbackText(full, thinkingEnabled)
                    routed.copy(
                        content = cleaned.ifBlank {
                            "The model finished without visible text. See Local Models → Details for diagnostics."
                        },
                    )
                } else {
                    routed
                }
                val tokenText = when {
                    routed.toolCalls.isNotEmpty() -> full
                    routed.reasoningContent.isNotEmpty() -> routed.reasoningContent + "\n" + routed.content
                    else -> routed.content
                }
                val completionTokens = estimateTokens(tokenText)
                recordDiagnostics(
                    model = model,
                    toolsJson = effectiveGeneration.toolsJson,
                    thoughtChars = routed.reasoningContent.length,
                    rawOutput = full,
                    parsedToolCalls = routed.toolCalls.size,
                    finishReason = routed.finishReason,
                )
                response.sendJson(
                    200,
                    OpenAiProtocol.completionJson(
                        id = id,
                        created = created,
                        model = model,
                        routed = routedFinal,
                        promptTokens = promptEstimate,
                        completionTokens = completionTokens,
                    ),
                )
            } catch (t: Throwable) {
                response.sendJson(
                    500,
                    OpenAiProtocol.errorJson(
                        LocalLlmErrors.fromThrowable(t, "Local generation failed.").message,
                        "server_error",
                    ),
                )
            }
            return
        }

        val pendingToolParseFailures = ArrayList<Pair<String, String>>()
        val toolParser = OpenAiProtocol.ToolCallStreamParser(
            declaredTools = OpenAiProtocol.declaredToolNames(effectiveGeneration.toolsJson),
            enabled = !effectiveGeneration.toolsJson.isNullOrBlank(),
            onParseFailure = { reason, raw -> pendingToolParseFailures += reason to raw },
        )
        var started = false
        var first = true
        var thoughtChars = 0
        var parsedToolCalls = 0
        val splitter = OpenAiProtocol.ThinkingStreamSplitter(separateReasoning = thinkingEnabled)
        fun ensureStarted() {
            if (!started) {
                response.startSse()
                started = true
            }
        }
        fun sendReasoning(text: String) {
            if (text.isEmpty()) return
            ensureStarted()
            response.sendSseRaw(
                OpenAiProtocol.sseFrame(
                    OpenAiProtocol.reasoningChunkJson(id, created, model, text, first),
                ),
            )
            first = false
        }
        fun sendContent(text: String) {
            if (text.isEmpty()) return
            ensureStarted()
            response.sendSseRaw(
                OpenAiProtocol.sseFrame(
                    OpenAiProtocol.contentChunkJson(id, created, model, text, first),
                ),
            )
            first = false
        }
        fun sendToolCalls(calls: List<ToolCall>) {
            if (calls.isEmpty()) return
            parsedToolCalls += calls.size
            ensureStarted()
            response.sendSseRaw(
                OpenAiProtocol.sseFrame(
                    OpenAiProtocol.toolChunkJson(id, created, model, calls, first),
                ),
            )
            first = false
        }
        fun handleToolEvents(events: List<ToolStreamEvent>) {
            for (event in events) {
                when (event) {
                    is ToolStreamEvent.Content -> sendContent(event.text)
                    is ToolStreamEvent.Calls -> sendToolCalls(event.calls)
                }
            }
        }
        fun handleParts(parts: List<StreamTextPart>) {
            for (part in parts) {
                if (part.reasoning) {
                    thoughtChars += part.text.length
                    sendReasoning(part.text)
                } else {
                    handleToolEvents(toolParser.feed(part.text))
                }
            }
        }
        var generatedFull = ""
        try {
            generatedFull = generateBlocking(withBudget) { piece ->
                handleParts(splitter.feed(piece))
            }
            handleParts(splitter.finish())
            handleToolEvents(toolParser.finish())
            val stopReason = toolStopReason(generatedFull, withBudget.maxTokens)
            val hitLimit = stopReason.startsWith("length")
            for ((reason, raw) in pendingToolParseFailures) {
                reportToolParseFailure(reason, raw, stopReason)
            }
            // Recover a visible tool call or cleaned text when streaming suppression left nothing:
            // never return a silent empty 200 with non-zero raw output.
            if (!started && generatedFull.isNotBlank()) {
                val fallback = OpenAiProtocol.route(
                    request = withBudget,
                    generatedText = generatedFull,
                    hitTokenLimit = hitLimit,
                )
                if (fallback.toolCalls.isNotEmpty()) {
                    sendToolCalls(fallback.toolCalls)
                } else {
                    if (fallback.reasoningContent.isNotEmpty()) {
                        thoughtChars = maxOf(thoughtChars, fallback.reasoningContent.length)
                        sendReasoning(fallback.reasoningContent)
                    }
                    val cleaned = fallback.content.trim().ifBlank {
                        cleanFallbackText(generatedFull, thinkingEnabled)
                    }
                    sendContent(
                        cleaned.ifBlank {
                            "The model finished without visible text. See Local Models → Details for diagnostics."
                        },
                    )
                }
            }
            if (!started) {
                ensureStarted()
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.contentChunkJson(id, created, model, "", true),
                    ),
                )
                first = false
            }
            val finishReason = when {
                toolParser.sawToolCalls || parsedToolCalls > 0 -> "tool_calls"
                hitLimit -> "length"
                else -> "stop"
            }
            recordDiagnostics(
                model = model,
                toolsJson = effectiveGeneration.toolsJson,
                thoughtChars = thoughtChars,
                rawOutput = generatedFull,
                parsedToolCalls = parsedToolCalls,
                finishReason = finishReason,
            )
            response.sendSseRaw(
                OpenAiProtocol.sseFrame(
                    OpenAiProtocol.finishChunkJson(id, created, model, finishReason),
                ),
            )
            response.sendSseRaw(OpenAiProtocol.SSE_DONE)
            response.end()
        } catch (t: Throwable) {
            val message = LocalLlmErrors.fromThrowable(t, "Local generation failed.").message
            for ((reason, raw) in pendingToolParseFailures) {
                reportToolParseFailure(reason, raw, "error: $message")
            }
            recordDiagnostics(
                model = model,
                toolsJson = effectiveGeneration.toolsJson,
                thoughtChars = thoughtChars,
                rawOutput = generatedFull,
                parsedToolCalls = parsedToolCalls,
                finishReason = "error: $message",
            )
            if (!started) {
                response.sendJson(
                    500,
                    OpenAiProtocol.errorJson(message, "server_error"),
                )
            } else {
                // Flush both a structured error and a terminal finish chunk so the client never
                // sees an SSE socket close without finish_reason after a mid-stream abort.
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.errorJson(message, "server_error"),
                    ),
                )
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.finishChunkJson(id, created, model, "stop"),
                    ),
                )
                response.sendSseRaw(OpenAiProtocol.SSE_DONE)
                response.end()
            }
        }
    }

    private fun estimateTokens(text: String): Int =
        if (text.isBlank()) 0 else ((text.length + 3) / 4).coerceAtLeast(1)

    /** Approximate generation stop reason for tool-parse failure diagnostics. */
    private fun toolStopReason(generated: String, maxTokens: Int): String {
        val budget = maxTokens.coerceAtLeast(1)
        return if (estimateTokens(generated) >= budget) {
            "length (max_tokens=$budget)"
        } else {
            "stop"
        }
    }

    /**
     * Stores the exact parse failure metadata in Local Models -> Details: raw length, stop reason
     * and the exact last 120 characters of the raw model tool-call buffer.
     */
    private fun reportToolParseFailure(reason: String, raw: String, stopReason: String) {
        val tail = if (raw.length > 120) raw.takeLast(120) else raw
        val details = buildString {
            append("Reason: ").append(reason).append('\n')
            append("Raw length: ").append(raw.length).append(" chars\n")
            append("Stop reason: ").append(stopReason).append('\n')
            append("Last 120 chars:\n").append(tail)
        }
        runCatching { onToolParseFailure?.invoke(reason, details) }
    }

    private fun recordDiagnostics(
        model: String,
        toolsJson: String?,
        thoughtChars: Int,
        rawOutput: String,
        parsedToolCalls: Int,
        finishReason: String,
    ) {
        val toolsCount = runCatching {
            if (toolsJson.isNullOrBlank()) 0 else org.json.JSONArray(toolsJson).length()
        }.getOrDefault(0)
        val entry = OpenAiDiagnosticsEntry(
            timestamp = nowMillis(),
            model = model,
            toolsCount = toolsCount,
            thoughtChars = thoughtChars,
            rawOutputChars = rawOutput.length,
            parsedToolCallsCount = parsedToolCalls,
            finishReason = finishReason,
            rawHead = rawOutput.take(120),
            rawTail = rawOutput.takeLast(240),
        )
        val snapshot = diagnosticsRing.add(entry)
        runCatching { onDiagnostics?.invoke(snapshot) }
    }

    /** Last-resort cleaned visible text for raw output that streamed as no content. */
    private fun cleanFallbackText(raw: String, thinkingEnabled: Boolean): String {
        var text = raw
        text = text.replace(Regex("(?is)<think>.*?</think>"), "")
        text = text.replace(Regex("(?is)<thinking>.*?</thinking>"), "")
        text = text.replace(
            Regex("(?is)(?:<\\|tool_call>|<tool_call>).*?(?:<tool_call\\|>|<\\|tool_call\\|>|</tool_call>)"),
            "",
        )
        if (!thinkingEnabled) {
            text = text.replace(Regex("(?is)</?think(?:ing)?>"), "")
        }
        return text.replace(Regex("[ \\t]+\\n"), "\n").trim()
    }

    private fun round2(value: Double): Double =
        if (value.isFinite()) Math.round(value * 100.0) / 100.0 else 0.0
}

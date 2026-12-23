package com.termfold.app.llm

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.UUID

/**
 * Routes the localhost OpenAI-compatible endpoints:
 *
 *  - `GET /health` — engine, model, live tokens/sec and RSS MB;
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
) {

    fun handle(request: LocalHttpRequest, response: LocalHttpResponse) {
        when {
            request.path == "/health" -> handleHealth(request, response)
            request.path == "/v1/models" -> handleModels(request, response)
            request.path == "/v1/chat/completions" -> handleChat(request, response)
            else -> response.sendJson(
                404,
                OpenAiProtocol.errorJson("Unknown endpoint: ${request.path}", "invalid_request_error"),
            )
        }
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
            .put("engine", status.engine ?: "none")
            .put("model", status.modelName ?: status.modelId ?: JSONObject.NULL)
            .put("model_id", status.modelId ?: JSONObject.NULL)
            .put("tokens_per_sec", round2(status.tokensPerSec))
            .put("rss_mb", round2(status.rssMb))
            .put("available_ram_mb", status.availableRamMb ?: JSONObject.NULL)
            .put("context_size", status.contextSize)
            .put("backend", status.backend ?: JSONObject.NULL)
            .put("backend_note", LocalLlmErrors.sanitizeText(status.backendNote).takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put(
                "backend_reason",
                LocalLlmErrors.sanitizeText(status.resolvedBackendReason())
                    .takeIf { it.isNotBlank() } ?: JSONObject.NULL,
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

        val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
        val created = nowMillis() / 1000
        val model = generation.model.ifBlank { status.modelId ?: "local-model" }
        val promptEstimate = generation.messages.sumOf { estimateTokens(it.content) }

        if (!generation.stream) {
            try {
                val full = generateBlocking(generation) { }
                val routed = OpenAiProtocol.route(generation, full)
                val completionTokens = estimateTokens(if (routed.toolCalls.isNotEmpty()) full else routed.content)
                response.sendJson(
                    200,
                    OpenAiProtocol.completionJson(
                        id = id,
                        created = created,
                        model = model,
                        routed = routed,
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

        // With tools present, buffer the turn so the tool_call JSON is parsed into valid OpenAI
        // streamed deltas instead of leaking raw prompt-adapter text to the client.
        if (!generation.toolsJson.isNullOrBlank()) {
            try {
                val full = generateBlocking(generation) { }
                val routed = OpenAiProtocol.route(generation, full)
                response.startSse()
                OpenAiProtocol.streamEventsForRouted(id, created, model, routed).forEach {
                    response.sendSseRaw(it)
                }
                response.end()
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

        var started = false
        var first = true
        var emitted = StringBuilder()
        try {
            generateBlocking(generation) { piece ->
                if (!started) {
                    response.startSse()
                    started = true
                }
                emitted.append(piece)
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.contentChunkJson(id, created, model, piece, first),
                    ),
                )
                first = false
            }
            if (!started) {
                response.startSse()
                started = true
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.contentChunkJson(id, created, model, "", true),
                    ),
                )
                first = false
            }
            response.sendSseRaw(
                OpenAiProtocol.sseFrame(
                    OpenAiProtocol.finishChunkJson(id, created, model, "stop"),
                ),
            )
            response.sendSseRaw(OpenAiProtocol.SSE_DONE)
            response.end()
        } catch (t: Throwable) {
            if (!started) {
                response.sendJson(
                    500,
                    OpenAiProtocol.errorJson(
                        LocalLlmErrors.fromThrowable(t, "Local generation failed.").message,
                        "server_error",
                    ),
                )
            } else {
                response.sendSseRaw(
                    OpenAiProtocol.sseFrame(
                        OpenAiProtocol.errorJson(
                            LocalLlmErrors.fromThrowable(t, "Local generation failed.").message,
                            "server_error",
                        ),
                    ),
                )
                response.sendSseRaw(OpenAiProtocol.SSE_DONE)
                response.end()
            }
        }
    }

    private fun estimateTokens(text: String): Int =
        if (text.isBlank()) 0 else ((text.length + 3) / 4).coerceAtLeast(1)

    private fun round2(value: Double): Double =
        if (value.isFinite()) Math.round(value * 100.0) / 100.0 else 0.0
}

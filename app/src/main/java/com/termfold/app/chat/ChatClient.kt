package com.termfold.app.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlin.math.ceil

/** One message sent to an OpenAI-compatible endpoint. */
data class ChatApiMessage(
    val role: String,
    val text: String,
    val images: List<String> = emptyList(),
)

data class ChatCompletionResult(
    val content: String,
    val reasoning: String,
    val finishReason: String?,
    val promptTokens: Int,
    val completionTokens: Int,
)

/** Typed HTTP error from a provider so callers can classify failover/status codes. */
class ChatHttpException(
    val statusCode: Int,
    val detail: String,
    message: String,
) : IOException(message)

data class ChatCompletionRequest(
    val endpointUrl: String,
    val apiKey: String = "",
    val model: String,
    val messages: List<ChatApiMessage>,
    val temperature: Double = 0.7,
    val maxTokens: Int = 1024,
    val thinking: Boolean? = null,
    val stream: Boolean = true,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 180_000,
)

data class ChatStreamStats(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val prefillTokensPerSec: Double = 0.0,
    val decodeTokensPerSec: Double = 0.0,
    val firstTokenMs: Long = 0L,
    val decodeMs: Long = 0L,
)

/**
 * Measures chat streaming speed from actual SSE chunk arrival times. Prefill runs from request
 * start to the first non-empty delta; decode runs strictly from the first token timestamp to the
 * last token timestamp, so idle time after the last token or before the first is excluded.
 */
class ChatStreamMeter(
    promptChars: Int,
    private val startedNs: Long = System.nanoTime(),
    private val clock: () -> Long = { System.nanoTime() },
) {
    private var promptTextChars = promptChars.coerceAtLeast(0)
    private var firstTokenNs = 0L
    private var lastTokenNs = 0L
    private var streamedChars = 0
    private var usagePrompt = 0
    private var usageCompletion = 0

    fun onToken(chars: Int) {
        if (chars <= 0) return
        val now = clock()
        if (firstTokenNs == 0L) firstTokenNs = now
        lastTokenNs = now
        streamedChars += chars
    }

    fun onUsage(promptTokens: Int, completionTokens: Int) {
        if (promptTokens > 0) usagePrompt = promptTokens
        if (completionTokens > 0) usageCompletion = completionTokens
    }

    fun snapshot(): ChatStreamStats {
        val promptTokens = if (usagePrompt > 0) usagePrompt else estimateTokens(promptTextChars)
        val completionTokens = if (usageCompletion > 0) usageCompletion else estimateTokens(streamedChars)
        val firstMs = if (firstTokenNs > 0L) (firstTokenNs - startedNs) / 1_000_000L else 0L
        val decodeNs = if (firstTokenNs > 0L && lastTokenNs > firstTokenNs) lastTokenNs - firstTokenNs else 0L
        val prefillSeconds = firstMs / 1000.0
        val prefillTps = if (promptTokens > 0 && prefillSeconds > 0.0) promptTokens / prefillSeconds else 0.0
        val decodeSeconds = decodeNs / 1_000_000_000.0
        val decodeTps = if (decodeSeconds > 0.0 && completionTokens > 1) {
            (completionTokens - 1) / decodeSeconds
        } else {
            0.0
        }
        return ChatStreamStats(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            prefillTokensPerSec = prefillTps,
            decodeTokensPerSec = decodeTps,
            firstTokenMs = firstMs,
            decodeMs = decodeNs / 1_000_000L,
        )
    }

    companion object {
        fun estimateTokens(chars: Int): Int =
            if (chars <= 0) 0 else ceil(chars / 4.0).toInt().coerceAtLeast(1)
    }
}

/** OpenAI-compatible chat completions client with SSE streaming and cancellation support. */
object ChatClient {
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    /** Aborts the active HTTP stream immediately (used by Stop Generation). */
    fun cancelActive() {
        val connection = activeConnection
        activeConnection = null
        runCatching { connection?.disconnect() }
    }

    fun buildRequestJson(request: ChatCompletionRequest): JSONObject {
        val messages = JSONArray()
        request.messages.forEach { message ->
            val obj = JSONObject().put("role", message.role)
            if (message.images.isEmpty()) {
                obj.put("content", message.text)
            } else {
                val parts = JSONArray()
                if (message.text.isNotEmpty()) {
                    parts.put(JSONObject().put("type", "text").put("text", message.text))
                }
                message.images.forEach { dataUri ->
                    parts.put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", dataUri)),
                    )
                }
                obj.put("content", parts)
            }
            messages.put(obj)
        }
        val root = JSONObject()
            .put("model", request.model)
            .put("messages", messages)
            .put("stream", request.stream)
            .put("temperature", request.temperature.coerceIn(0.0, 2.0))
            .put("max_tokens", request.maxTokens.coerceAtLeast(1))
        request.thinking?.let { thinking ->
            root.put("enable_thinking", thinking)
            val endpoint = request.endpointUrl.lowercase()
            if (endpoint.contains("127.0.0.1") || endpoint.contains("localhost")) {
                root.put("chat_template_kwargs", JSONObject().put("enable_thinking", thinking))
            }
        }
        return root
    }

    /**
     * Streams chat completion events. Cancelling the collecting job aborts the HTTP connection;
     * [cancelActive] also unblocks a read immediately when the coroutine job itself winds down.
     */
    fun stream(request: ChatCompletionRequest): Flow<ChatStreamEvent> = flow {
        var connection: HttpURLConnection? = null
        var emittedAny = false
        try {
            val url = URL(request.endpointUrl)
            require(url.protocol == "http" || url.protocol == "https") {
                "Endpoint must start with http:// or https://"
            }
            connection = openConnection(request, stream = true)
            activeConnection = connection
            val payload = buildRequestJson(request).toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(2_000) }
                }.getOrNull().orEmpty()
                throw ChatHttpException(code, detail, httpErrorMessage(code, detail))
            }
            val reader = connection.inputStream.bufferedReader(Charsets.UTF_8)
            val parser = ChatSseParser()
            val nonSseBody = StringBuilder()
            var sawSseData = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                if (line.startsWith("data:")) {
                    sawSseData = true
                }
                if (!sawSseData && nonSseBody.length < 4 * 1024 * 1024) {
                    nonSseBody.append(line).append('\n')
                }
                parser.feedLine(line).forEach {
                    if (it is ChatStreamEvent.Content || it is ChatStreamEvent.Reasoning) emittedAny = true
                    emit(it)
                }
            }
            parser.finish().forEach {
                if (it is ChatStreamEvent.Content || it is ChatStreamEvent.Reasoning) emittedAny = true
                emit(it)
            }
            if (!sawSseData && nonSseBody.isNotBlank()) {
                ChatSseParser.parseCompletionResponse(nonSseBody.toString()).forEach {
                    if (it is ChatStreamEvent.Content || it is ChatStreamEvent.Reasoning) emittedAny = true
                    emit(it)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatHttpException) {
            emit(
                ChatStreamEvent.Failure(
                    message = friendlyError(e),
                    statusCode = e.statusCode,
                    retryable = ChatErrorClassifier.isFailoverStatus(e.statusCode),
                    beforeStream = !emittedAny,
                ),
            )
        } catch (t: Throwable) {
            val timeout = t is SocketTimeoutException
            val before = !emittedAny
            emit(
                ChatStreamEvent.Failure(
                    message = friendlyError(t),
                    statusCode = null,
                    retryable = before && (timeout || t is IOException || t is UnknownHostException),
                    beforeStream = before,
                ),
            )
        } finally {
            if (activeConnection === connection) activeConnection = null
            runCatching { connection?.disconnect() }
        }
    }.flowOn(Dispatchers.IO)

    /** Non-streaming helper used for silent Compaction Pass and auto-continue summaries. */
    suspend fun complete(request: ChatCompletionRequest): ChatCompletionResult {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            val streamRequest = request.copy(stream = false)
            var connection: HttpURLConnection? = null
            try {
                val url = URL(streamRequest.endpointUrl)
                require(url.protocol == "http" || url.protocol == "https") {
                    "Endpoint must start with http:// or https://"
                }
                connection = openConnection(streamRequest, stream = false)
                val payload = buildRequestJson(streamRequest).toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
                val code = connection.responseCode
                if (code !in 200..299) {
                    val detail = runCatching {
                        connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(2_000) }
                    }.getOrNull().orEmpty()
                    throw ChatHttpException(code, detail, httpErrorMessage(code, detail))
                }
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val events = ChatSseParser.parseCompletionResponse(body)
                val content = StringBuilder()
                val reasoning = StringBuilder()
                var finish: String? = null
                var promptTokens = 0
                var completionTokens = 0
                events.forEach { event ->
                    when (event) {
                        is ChatStreamEvent.Content -> content.append(event.text)
                        is ChatStreamEvent.Reasoning -> reasoning.append(event.text)
                        is ChatStreamEvent.Done -> if (event.finishReason != null) finish = event.finishReason
                        is ChatStreamEvent.Usage -> {
                            promptTokens = event.promptTokens
                            completionTokens = event.completionTokens
                        }
                        is ChatStreamEvent.Failure -> throw IOException(event.message)
                    }
                }
                ChatCompletionResult(
                    content = content.toString(),
                    reasoning = reasoning.toString(),
                    finishReason = finish,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                )
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }

    private fun openConnection(request: ChatCompletionRequest, stream: Boolean): HttpURLConnection {
        val url = URL(request.endpointUrl)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = request.connectTimeoutMs.coerceAtLeast(1_000)
            readTimeout = request.readTimeoutMs.coerceAtLeast(1_000)
            instanceFollowRedirects = true
            useCaches = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
            setRequestProperty("Cache-Control", "no-cache")
            if (request.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${request.apiKey.trim()}")
            }
            if (url.host.contains("googleapis.com", ignoreCase = true) && request.apiKey.isNotBlank()) {
                setRequestProperty("x-goog-api-key", request.apiKey.trim())
            }
        }
    }

    fun friendlyError(t: Throwable): String = when (t) {
        is UnknownHostException -> "Could not resolve the provider host. Check the connection and Base URL."
        is SocketTimeoutException -> "The provider did not respond in time."
        is IOException -> t.message?.takeIf { it.isNotBlank() } ?: "Network error talking to the provider."
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    private fun httpErrorMessage(code: Int, body: String): String {
        val clean = runCatching {
            val json = JSONObject(body.trim())
            ChatSseParser.extractErrorMessage(json.opt("error")) ?: body.trim()
        }.getOrNull() ?: body.trim()
        val short = clean.replace(Regex("\\s+"), " ").take(500)
        return if (short.isBlank()) "HTTP $code" else "HTTP $code: $short"
    }
}

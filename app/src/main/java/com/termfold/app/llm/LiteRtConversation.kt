package com.termfold.app.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** One history message passed to LiteRT-LM `ConversationConfig.initialMessages`. */
internal data class LiteRtInitialMessage(
    val role: String,
    val content: String,
)

/** Stateless `/v1/chat/completions` request split into system instruction, history and the turn. */
internal data class LiteRtConversationPlan(
    val systemInstruction: String?,
    val history: List<LiteRtInitialMessage>,
    val userText: String,
    val promptChars: Int,
)

internal object LiteRtConversationPlanner {

    /**
     * Adapts OpenAI messages for LiteRT-LM without manually applying Gemma turn markers.
     * LiteRT-LM renders its bundled `chat_template.jinja` inside `Conversation`.
     */
    fun plan(
        request: GenerationRequest,
        modelHint: String = request.model,
    ): LiteRtConversationPlan {
        val adapted = OpenAiProtocol.adaptMessages(request, modelHint)
        val systemParts = ArrayList<String>()
        val turns = ArrayList<PromptMessage>()
        for (message in adapted) {
            if (message.role == "system") {
                systemParts += message.content
            } else {
                turns += message
            }
        }
        val current = turns.lastOrNull()
        val history = turns.dropLast(if (current == null) 0 else 1).map { message ->
            LiteRtInitialMessage(
                // Prompt-adapter tool results are plain user turns; no native LiteRT tools are
                // registered, so the model reads the rendered tool result as conversation text.
                role = if (message.role == "assistant") "assistant" else "user",
                content = message.content,
            )
        }
        val systemInstruction = systemParts
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .takeIf { it.isNotEmpty() }
        val userText = current?.content.orEmpty()
        val promptChars = (systemInstruction?.length ?: 0) +
            history.sumOf { it.content.length } +
            userText.length
        return LiteRtConversationPlan(
            systemInstruction = systemInstruction,
            history = history,
            userText = userText,
            promptChars = promptChars,
        )
    }
}

/** Visible text and thought channel extracted from one LiteRT-LM streamed message. */
internal data class LiteRtMessageChunk(
    val text: String,
    val thought: String = "",
    val finishReason: String? = null,
)

internal object LiteRtMessageParser {
    const val THOUGHT_CHANNEL = "thought"

    fun combineText(parts: List<String>): String = buildString {
        for (part in parts) append(part)
    }

    fun thoughtFromChannels(channels: Map<String, String>): String =
        channels[THOUGHT_CHANNEL].orEmpty()

    fun parse(
        texts: List<String>,
        channels: Map<String, String> = emptyMap(),
        finishReason: String? = null,
    ): LiteRtMessageChunk = LiteRtMessageChunk(
        text = combineText(texts),
        thought = thoughtFromChannels(channels),
        finishReason = finishReason,
    )
}

/** Callback contract used by the stream runner; the LiteRT adapter lives in LiteRtStreamBridge. */
internal interface LiteRtStreamCallback {
    fun onMessage(chunk: LiteRtMessageChunk)

    fun onDone()

    fun onError(throwable: Throwable)
}

/**
 * Maps LiteRT-LM `Message.contents` and `Message.channels["thought"]` chunks into the string
 * stream the local OpenAI protocol expects. Thought text is wrapped in think tags only when
 * thinking is ON so the existing splitter/route pipeline maps it to `reasoning_content`; with
 * thinking OFF the channel is ignored and only visible content is emitted.
 */
internal class LiteRtReplyAccumulator(private val thinkingEnabled: Boolean) {
    private var reasoningOpen = false
    private val hiddenThought = StringBuilder()

    var finishReason: String? = null
        private set

    var emittedThought: Boolean = false
        private set

    var emittedContent: Boolean = false
        private set

    /** True when the model emitted only hidden thought and it was surfaced to avoid an empty turn. */
    var usedThoughtFallback: Boolean = false
        private set

    fun onMessage(chunk: LiteRtMessageChunk): List<String> = onParsed(chunk)

    fun onParsed(parsed: LiteRtMessageChunk): List<String> {
        val out = ArrayList<String>(4)
        if (parsed.finishReason != null) finishReason = parsed.finishReason
        if (parsed.thought.isNotEmpty()) {
            emittedThought = true
            if (thinkingEnabled) {
                if (!reasoningOpen) {
                    reasoningOpen = true
                    out += "\u003cthink\u003e"
                }
                out += parsed.thought
            } else {
                hiddenThought.append(parsed.thought)
            }
        }
        if (parsed.text.isNotEmpty()) {
            if (reasoningOpen) {
                reasoningOpen = false
                out += "\u003c/think\u003e"
            }
            emittedContent = true
            out += parsed.text
        }
        return out
    }

    fun finish(): List<String> {
        if (reasoningOpen) {
            reasoningOpen = false
            return listOf("\u003c/think\u003e")
        }
        // Thinking OFF must never yield a silent 0-content turn when the model only produced
        // thought text: surface it as visible content and mark that the fallback was used.
        if (!thinkingEnabled && !emittedContent && hiddenThought.isNotBlank()) {
            emittedContent = true
            usedThoughtFallback = true
            return listOf(hiddenThought.toString().trim())
        }
        return emptyList()
    }
}

/**
 * Starts an async stream through [start] and suspends until `onDone()` or `onError(t)` fires. An
 * `onError` always completes exceptionally so callers can return HTTP 500 (or an SSE error)
 * instead of mistaking the failed turn for an empty successful completion.
 */
internal suspend fun runLiteRtStream(
    accumulator: LiteRtReplyAccumulator,
    emit: (String) -> Unit,
    cancel: (() -> Unit)? = null,
    start: (LiteRtStreamCallback) -> Unit,
): String? {
    val done = CompletableDeferred<Unit>()
    val finished = AtomicBoolean(false)
    var emitFailure: Throwable? = null

    fun emitChunks(chunks: List<String>) {
        if (emitFailure != null) return
        for (chunk in chunks) {
            if (chunk.isEmpty()) continue
            try {
                emit(chunk)
            } catch (t: Throwable) {
                emitFailure = t
                return
            }
        }
    }

    fun fail(error: Throwable) {
        if (finished.compareAndSet(false, true)) done.completeExceptionally(error)
    }

    val callback = object : LiteRtStreamCallback {
        override fun onMessage(chunk: LiteRtMessageChunk) {
            if (finished.get() || done.isCompleted) return
            emitChunks(accumulator.onMessage(chunk))
            emitFailure?.let { error ->
                emitFailure = null
                fail(error)
            }
        }

        override fun onDone() {
            if (!finished.compareAndSet(false, true)) return
            emitChunks(accumulator.finish())
            val failure = emitFailure
            if (failure != null) {
                done.completeExceptionally(failure)
            } else {
                done.complete(Unit)
            }
        }

        override fun onError(throwable: Throwable) {
            if (!finished.compareAndSet(false, true)) return
            done.completeExceptionally(throwable)
        }
    }

    try {
        start(callback)
    } catch (t: Throwable) {
        if (finished.compareAndSet(false, true)) {
            done.completeExceptionally(t)
        } else if (t is CancellationException) {
            throw t
        }
    }
    try {
        done.await()
    } catch (cancelled: CancellationException) {
        // The conversation must not be closed until the native callback acknowledges the cancel.
        // Let cancelProcess fire and wait briefly for onDone/onError; never mask cancellation.
        withContext(NonCancellable) {
            runCatching { cancel?.invoke() }
            withTimeoutOrNull(2_000) { done.join() }
        }
        throw cancelled
    }
    return accumulator.finishReason
}

/** Generation failure carrying the exact Throwable/logcat tail for Details and API logs. */
internal class LiteRtGenerationException(
    message: String,
    cause: Throwable,
    override val diagnostics: String,
) : IllegalStateException(message, cause), DiagnosticThrowable

internal object LiteRtGenerationDiagnostics {
    private const val MAX_TRACE_CHARS = 8_000

    /** Formats the exact Throwable (class, message, stack trace) plus the native logcat tail. */
    fun format(error: Throwable, logcat: String? = null): String {
        val captured = logcat ?: LiteRtLogcat.capture()
        return buildString {
            append(error.javaClass.name).append(": ").append(error.message ?: "(no message)")
            val trace = error.stackTraceToString().trimEnd()
            if (trace.isNotBlank()) {
                append('\n').append(trace.take(MAX_TRACE_CHARS))
            }
            if (captured.isNotBlank()) {
                append('\n').append(LiteRtLogcat.HEADER).append('\n').append(captured)
            }
        }
    }

    fun failure(error: Throwable, logcat: String? = null): LiteRtGenerationException {
        val details = format(error, logcat)
        return LiteRtGenerationException(
            message = "LiteRT-LM generation failed.",
            cause = error,
            diagnostics = details,
        )
    }
}

package com.termfold.app.chat

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One incremental piece produced by [ChatSseParser] while streaming a completion. */
sealed interface ChatStreamEvent {
    data class Content(val text: String) : ChatStreamEvent
    data class Reasoning(val text: String) : ChatStreamEvent
    data class Usage(val promptTokens: Int, val completionTokens: Int) : ChatStreamEvent
    data class Done(val finishReason: String? = null) : ChatStreamEvent
    /**
     * Typed failure emitted instead of a silent/opaque exception. [statusCode] is set for HTTP
     * errors; [retryable] marks provider exhaustion/timeouts eligible for Auto-Failover; [beforeStream]
     * is true while no content/reasoning has been delivered yet.
     */
    data class Failure(
        val message: String,
        val statusCode: Int? = null,
        val retryable: Boolean = false,
        val beforeStream: Boolean = true,
    ) : ChatStreamEvent
}

/**
 * Splits model output into visible content and chain-of-thought. Handles both the tag style
 * (`<think>…</think>`, `[think]…[/think]`, `<thinking>…</thinking>`) and markers that are split
 * across streaming chunks by holding back a trailing partial tag.
 */
class ThinkTagSplitter(initialThinking: Boolean = false) {
    private var inThinking = initialThinking
    private var pending = ""

    fun feed(text: String): List<ChatStreamEvent> {
        if (text.isEmpty()) return emptyList()
        pending += text
        val out = ArrayList<ChatStreamEvent>()
        while (pending.isNotEmpty()) {
            val lower = pending.lowercase(Locale.ROOT)
            var bestIndex = -1
            var bestTag: String? = null
            var bestOpen = false
            for ((tag, open) in TAGS) {
                val idx = lower.indexOf(tag)
                if (idx >= 0 && (bestIndex < 0 || idx < bestIndex || (idx == bestIndex && tag.length > (bestTag?.length ?: 0)))) {
                    bestIndex = idx
                    bestTag = tag
                    bestOpen = open
                }
            }
            if (bestIndex >= 0 && bestTag != null) {
                if (bestIndex > 0) emit(out, pending.substring(0, bestIndex))
                inThinking = bestOpen
                pending = pending.substring(bestIndex + bestTag.length)
                continue
            }
            var hold = 0
            for ((tag, _) in TAGS) {
                val max = minOf(tag.length - 1, pending.length)
                for (len in max downTo 1) {
                    if (lower.endsWith(tag.substring(0, len))) {
                        if (len > hold) hold = len
                        break
                    }
                }
            }
            val safeLength = pending.length - hold
            if (safeLength > 0) {
                emit(out, pending.substring(0, safeLength))
                pending = pending.substring(safeLength)
            }
            break
        }
        return out
    }

    fun finish(): List<ChatStreamEvent> {
        if (pending.isEmpty()) return emptyList()
        val out = ArrayList<ChatStreamEvent>()
        emit(out, pending)
        pending = ""
        return out
    }

    private fun emit(out: MutableList<ChatStreamEvent>, text: String) {
        if (text.isEmpty()) return
        if (inThinking) out += ChatStreamEvent.Reasoning(text) else out += ChatStreamEvent.Content(text)
    }

    companion object {
        private val TAGS = listOf(
            "<think>" to true,
            "</think>" to false,
            "<thinking>" to true,
            "</thinking>" to false,
            "[think]" to true,
            "[/think]" to false,
            "<|think|>" to true,
            "<|/think|>" to false,
        )
    }
}

/**
 * Incremental OpenAI-compatible SSE parser. Feed complete lines with [feedLine]; call [finish]
 * at EOF. Recognises `delta.content`, `delta.reasoning_content` (and `delta.reasoning`), `[think]`
 * markers in content, usage chunks, finish reasons and error objects. Pure JVM code so the wire
 * format can be unit-tested without Android.
 */
class ChatSseParser {
    private val splitter = ThinkTagSplitter()
    private val dataBuffer = StringBuilder()
    private var sawFinishReason: String? = null
    private var doneEmitted = false
    private var failureEmitted = false

    fun feedLine(line: String): List<ChatStreamEvent> {
        val clean = line.trimEnd('\r')
        if (clean.isEmpty()) {
            val data = dataBuffer.toString()
            dataBuffer.clear()
            if (data.isBlank()) return emptyList()
            return handleData(data)
        }
        if (clean.startsWith(":")) return emptyList()
        if (clean.startsWith("data:")) {
            var value = clean.removePrefix("data:")
            if (value.startsWith(" ")) value = value.substring(1)
            if (dataBuffer.isNotEmpty()) {
                // Standard SSE separates events with a blank line, but some compatible servers
                // emit one JSON payload per `data:` line without it. If the buffered payload is
                // already complete, flush it before starting the next one.
                val buffered = dataBuffer.toString().trim()
                val complete = buffered == "[DONE]" ||
                    (buffered.startsWith("{") && runCatching { JSONObject(buffered) }.isSuccess)
                if (complete) {
                    val flushed = handleData(buffered)
                    dataBuffer.clear()
                    dataBuffer.append(value)
                    return flushed
                }
                dataBuffer.append('\n')
            }
            dataBuffer.append(value)
            return emptyList()
        }
        // event/id/retry fields are not needed for chat completions.
        return emptyList()
    }

    fun finish(): List<ChatStreamEvent> {
        val out = ArrayList<ChatStreamEvent>()
        val remaining = dataBuffer.toString()
        dataBuffer.clear()
        if (remaining.isNotBlank()) out += handleData(remaining)
        out += splitter.finish()
        if (sawFinishReason != null && !doneEmitted) {
            out += ChatStreamEvent.Done(sawFinishReason)
            doneEmitted = true
        }
        return out
    }

    private fun handleData(raw: String): List<ChatStreamEvent> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed == "[DONE]") {
            val out = splitter.finish().toMutableList()
            if (!doneEmitted) {
                out += ChatStreamEvent.Done(sawFinishReason)
                doneEmitted = true
            }
            return out
        }
        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return listOf(ChatStreamEvent.Failure("Malformed stream payload"))
        return parseJsonObject(json)
    }

    private fun parseJsonObject(json: JSONObject): List<ChatStreamEvent> {
        val out = ArrayList<ChatStreamEvent>()
        if (json.has("error")) {
            val message = extractErrorMessage(json.opt("error")) ?: "Provider returned an error"
            if (!failureEmitted) {
                failureEmitted = true
                out += ChatStreamEvent.Failure(message)
            }
            return out
        }
        val usage = json.optJSONObject("usage")
        if (usage != null) {
            val prompt = usage.optInt("prompt_tokens", usage.optInt("input_tokens", 0))
            val completion = usage.optInt("completion_tokens", usage.optInt("output_tokens", 0))
            if (prompt > 0 || completion > 0) out += ChatStreamEvent.Usage(prompt, completion)
        }
        val choices = json.optJSONArray("choices")
        if (choices != null) {
            for (i in 0 until choices.length()) {
                val choice = choices.optJSONObject(i) ?: continue
                val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                if (delta != null) {
                    val reasoning = firstString(delta, "reasoning_content", "reasoning")
                    if (!reasoning.isNullOrEmpty()) out += ChatStreamEvent.Reasoning(reasoning)
                    val content = extractContent(delta.opt("content"))
                    if (!content.isNullOrEmpty()) out += splitter.feed(content)
                }
                val finish = choice.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }
                if (finish != null) {
                    out += splitter.finish()
                    sawFinishReason = finish
                    if (!doneEmitted) {
                        out += ChatStreamEvent.Done(finish)
                        doneEmitted = true
                    }
                }
            }
        }
        return out
    }

    companion object {
        fun extractErrorMessage(value: Any?): String? = when (value) {
            is String -> value.takeIf { it.isNotBlank() }
            is JSONObject -> value.optString("message").takeIf { it.isNotBlank() }
                ?: value.optString("detail").takeIf { it.isNotBlank() }
                ?: value.toString().takeIf { it.isNotBlank() }
            is JSONArray -> value.optJSONObject(0)?.let { extractErrorMessage(it) }
            else -> null
        }

        fun firstString(obj: JSONObject, vararg keys: String): String? {
            for (key in keys) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val value = obj.opt(key)
                    if (value is String) return value
                }
            }
            return null
        }

        /** Content may be a plain string or an array of `{type:"text", text:"…"}` parts. */
        fun extractContent(value: Any?): String? = when (value) {
            is String -> value
            is JSONArray -> {
                val builder = StringBuilder()
                for (i in 0 until value.length()) {
                    when (val item = value.opt(i)) {
                        is String -> builder.append(item)
                        is JSONObject -> builder.append(item.optString("text"))
                    }
                }
                builder.toString()
            }
            else -> null
        }

        /** Parses a non-streaming OpenAI completion response into the same event stream. */
        fun parseCompletionResponse(body: String): List<ChatStreamEvent> {
            val json = runCatching { JSONObject(body.trim()) }.getOrNull()
                ?: return listOf(ChatStreamEvent.Failure("Malformed response from provider"))
            if (json.has("error")) {
                return listOf(ChatStreamEvent.Failure(extractErrorMessage(json.opt("error")) ?: "Provider returned an error"))
            }
            val out = ArrayList<ChatStreamEvent>()
            val usage = json.optJSONObject("usage")
            if (usage != null) {
                val p = usage.optInt("prompt_tokens", usage.optInt("input_tokens", 0))
                val c = usage.optInt("completion_tokens", usage.optInt("output_tokens", 0))
                if (p > 0 || c > 0) out += ChatStreamEvent.Usage(p, c)
            }
            val splitter = ThinkTagSplitter()
            val choices = json.optJSONArray("choices")
            var finish: String? = null
            if (choices != null) {
                for (i in 0 until choices.length()) {
                    val choice = choices.optJSONObject(i) ?: continue
                    val message = choice.optJSONObject("message") ?: choice.optJSONObject("delta")
                    if (message != null) {
                        val reasoning = firstString(message, "reasoning_content", "reasoning")
                        if (!reasoning.isNullOrEmpty()) out += ChatStreamEvent.Reasoning(reasoning)
                        val content = extractContent(message.opt("content"))
                        if (!content.isNullOrEmpty()) out += splitter.feed(content)
                    }
                    choice.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }?.let {
                        finish = it
                    }
                }
            }
            out += splitter.finish()
            out += ChatStreamEvent.Done(finish ?: "stop")
            return out
        }
    }
}

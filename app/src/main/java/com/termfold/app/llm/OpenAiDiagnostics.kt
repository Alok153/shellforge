package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject

/** One /v1/chat/completions request summary for the rolling 3-turn diagnostics ring. */
data class OpenAiDiagnosticsEntry(
    val timestamp: Long = 0L,
    val model: String = "",
    val toolsCount: Int = 0,
    val thoughtChars: Int = 0,
    val rawOutputChars: Int = 0,
    val parsedToolCallsCount: Int = 0,
    val finishReason: String = "",
    val rawHead: String = "",
    val rawTail: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp", timestamp)
        .put("model", model)
        .put("tools_count", toolsCount)
        .put("thought_chars", thoughtChars)
        .put("raw_output_chars", rawOutputChars)
        .put("parsed_tool_calls_count", parsedToolCallsCount)
        .put("finish_reason", finishReason)
        .put("raw_head", rawHead)
        .put("raw_tail", rawTail)

    /** Human-readable diagnostic block used in Local Models -> Details. */
    fun format(): String = buildString {
        append("Model: ").append(model.ifBlank { "local-model" }).append('\n')
        append("tools_count: ").append(toolsCount).append('\n')
        append("thought_chars: ").append(thoughtChars).append('\n')
        append("raw_output_chars: ").append(rawOutputChars).append('\n')
        append("parsed_tool_calls_count: ").append(parsedToolCallsCount).append('\n')
        append("finish_reason: ").append(finishReason).append('\n')
        append("raw_head: ").append(rawHead).append('\n')
        append("raw_tail: ").append(rawTail)
    }

    companion object {
        fun fromJson(json: JSONObject): OpenAiDiagnosticsEntry = OpenAiDiagnosticsEntry(
            timestamp = json.optLong("timestamp", 0L),
            model = json.optString("model", ""),
            toolsCount = json.optInt("tools_count", 0),
            thoughtChars = json.optInt("thought_chars", 0),
            rawOutputChars = json.optInt("raw_output_chars", 0),
            parsedToolCallsCount = json.optInt("parsed_tool_calls_count", 0),
            finishReason = json.optString("finish_reason", ""),
            rawHead = json.optString("raw_head", ""),
            rawTail = json.optString("raw_tail", ""),
        )
    }
}

/** Fixed-capacity FIFO ring of the last [capacity] finished requests (default 3 turns). */
class OpenAiDiagnosticsRing(val capacity: Int = 3) {
    private val entries = ArrayDeque<OpenAiDiagnosticsEntry>()

    @Synchronized
    fun add(entry: OpenAiDiagnosticsEntry): List<OpenAiDiagnosticsEntry> {
        entries.addLast(entry)
        while (entries.size > capacity.coerceAtLeast(1)) entries.removeFirst()
        return snapshot()
    }

    @Synchronized
    fun snapshot(): List<OpenAiDiagnosticsEntry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()
}

object OpenAiDiagnosticsCodec {
    fun encode(entries: List<OpenAiDiagnosticsEntry>): JSONArray =
        JSONArray().apply { entries.forEach { put(it.toJson()) } }

    fun decode(array: JSONArray?): List<OpenAiDiagnosticsEntry> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { runCatching { OpenAiDiagnosticsEntry.fromJson(it) }.getOrNull() }
        }.takeLast(3)
    }
}

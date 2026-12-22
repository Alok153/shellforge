package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject

data class PromptMessage(
    val role: String,
    val content: String,
)

data class RoutedCompletion(
    val content: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String,
)

/**
 * Pure OpenAI-compatible request parsing, prompt/tool adaptation and response/SSE encoding.
 * Shared by the loopback server in `:local_llm` and JVM unit tests.
 */
object OpenAiProtocol {

    const val SSE_DONE = "data: [DONE]\n\n"

    fun parseRequest(body: JSONObject): GenerationRequest {
        val rawMessages = body.optJSONArray("messages")
            ?: throw IllegalArgumentException("messages must be an array")
        if (rawMessages.length() == 0) throw IllegalArgumentException("messages must not be empty")
        val messages = ArrayList<ChatMessage>(rawMessages.length())
        val allImages = ArrayList<String>()
        for (i in 0 until rawMessages.length()) {
            val msg = rawMessages.optJSONObject(i)
                ?: throw IllegalArgumentException("messages[$i] must be an object")
            val role = msg.optString("role").ifBlank { "user" }
            var text = ""
            val images = ArrayList<String>()
            val content = msg.opt("content")
            when (content) {
                is String -> text = content
                is JSONArray -> {
                    val parts = StringBuilder()
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j)
                        if (part != null) {
                            when (part.optString("type")) {
                                "text", "input_text" -> {
                                    if (parts.isNotEmpty()) parts.append('\n')
                                    parts.append(part.optString("text"))
                                }
                                "image_url", "input_image" -> {
                                    val rawUrl = when (val image = part.opt("image_url")) {
                                        is JSONObject -> image.optString("url")
                                        is String -> image
                                        else -> part.optString("image_url")
                                    }
                                    extractImageBase64(rawUrl)?.let {
                                        images += it
                                        allImages += it
                                    }
                                }
                            }
                        } else if (content.opt(j) is String) {
                            if (parts.isNotEmpty()) parts.append('\n')
                            parts.append(content.optString(j))
                        }
                    }
                    text = parts.toString()
                }
                else -> text = ""
            }
            val toolCalls = ArrayList<ToolCall>()
            msg.optJSONArray("tool_calls")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val call = arr.optJSONObject(j) ?: continue
                    val fn = call.optJSONObject("function") ?: call
                    val name = fn.optString("name")
                    if (name.isBlank()) continue
                    toolCalls += ToolCall(
                        id = call.optString("id").ifBlank { "call_${i}_$j" },
                        name = name,
                        arguments = stringifyArguments(fn.opt("arguments")),
                        type = call.optString("type").ifBlank { "function" },
                    )
                }
            }
            messages += ChatMessage(
                role = role,
                content = text,
                name = msg.optStringOrNull("name"),
                toolCallId = msg.optStringOrNull("tool_call_id"),
                toolCalls = toolCalls,
                imagesBase64 = images,
            )
        }
        val maxTokens = when {
            body.has("max_completion_tokens") && !body.isNull("max_completion_tokens") ->
                body.optInt("max_completion_tokens", 512)
            body.has("max_tokens") && !body.isNull("max_tokens") -> body.optInt("max_tokens", 512)
            else -> 512
        }.coerceIn(1, 32_768)
        val temperature = if (body.has("temperature") && !body.isNull("temperature")) {
            body.optDouble("temperature", 0.7).toFloat().coerceIn(0f, 2f)
        } else 0.7f
        val topP = if (body.has("top_p") && !body.isNull("top_p")) {
            body.optDouble("top_p", 0.95).toFloat().coerceIn(0.01f, 1f)
        } else 0.95f
        val stop = when (val rawStop = body.opt("stop")) {
            is String -> listOf(rawStop)
            is JSONArray -> (0 until rawStop.length()).mapNotNull { rawStop.optString(it).takeIf(String::isNotBlank) }
            else -> emptyList()
        }
        val toolsJson = if (body.has("tools") && !body.isNull("tools")) {
            val tools = body.optJSONArray("tools")
            if (tools != null && tools.length() > 0) tools.toString() else null
        } else null
        val toolChoiceJson = if (body.has("tool_choice") && !body.isNull("tool_choice")) {
            when (val choice = body.opt("tool_choice")) {
                null, JSONObject.NULL -> null
                is String -> JSONObject.quote(choice)
                else -> choice.toString()
            }
        } else null
        return GenerationRequest(
            model = body.optString("model"),
            messages = messages,
            stream = body.optBoolean("stream", false),
            maxTokens = maxTokens,
            temperature = temperature,
            topP = topP,
            topK = body.optInt("top_k", 40).coerceIn(0, 500),
            repeatPenalty = body.optDouble("repeat_penalty", 1.1).toFloat().coerceIn(1f, 2f),
            seed = body.optInt("seed", -1),
            toolsJson = toolsJson,
            toolChoiceJson = toolChoiceJson,
            stop = stop,
            imagesBase64 = allImages,
        )
    }

    fun extractImageBase64(url: String): String? {
        val trimmed = url.trim()
        val comma = trimmed.indexOf(',')
        if (trimmed.startsWith("data:", ignoreCase = true) && comma > 0) {
            val meta = trimmed.substring(0, comma).lowercase()
            if (meta.contains(";base64")) {
                return trimmed.substring(comma + 1).trim().takeIf { it.isNotEmpty() }
            }
            return null
        }
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return null
        return null
    }

    private fun stringifyArguments(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> "{}"
        is String -> raw.ifBlank { "{}" }
        is JSONObject, is JSONArray -> raw.toString()
        else -> raw.toString()
    }

    /** System instruction appended whenever the request carries OpenAI `tools` / `tool_choice`. */
    fun toolInstructions(toolsJson: String?, toolChoiceJson: String?): String? {
        if (toolsJson.isNullOrBlank() && toolChoiceJson.isNullOrBlank()) return null
        return buildString {
            append("You are a coding assistant running locally. You can call the following tools.\n")
            if (!toolsJson.isNullOrBlank()) {
                append("Available tools (OpenAI JSON Schema):\n")
                append(toolsJson).append('\n')
            }
            if (!toolChoiceJson.isNullOrBlank()) {
                append("Tool choice: ").append(toolChoiceJson).append('\n')
            }
            append("When a tool is needed, reply ONLY with JSON in this shape:\n")
            append("{\"tool_calls\":[{\"name\":\"<tool name>\",\"arguments\":{...}}]}\n")
            append("Use exact parameter names from the schema. Do not wrap a normal answer in that JSON.")
        }
    }

    /** Converts OpenAI messages to role/content pairs and adapts tool schemas for local models. */
    fun adaptMessages(request: GenerationRequest): List<PromptMessage> {
        val adapted = ArrayList<PromptMessage>(request.messages.size + 1)
        val instruction = toolInstructions(request.toolsJson, request.toolChoiceJson)
        for (msg in request.messages) {
            val role = when (msg.role.lowercase()) {
                "developer" -> "system"
                "tool", "function" -> "tool"
                "assistant" -> "assistant"
                "system" -> "system"
                else -> "user"
            }
            val body = when {
                role == "tool" -> {
                    val id = msg.toolCallId?.takeIf { it.isNotBlank() }
                    val label = if (id != null) "Tool result ($id):\n" else "Tool result:\n"
                    label + msg.content.ifBlank { "(empty)" }
                }
                msg.toolCalls.isNotEmpty() -> {
                    val calls = JSONArray()
                    msg.toolCalls.forEach { call ->
                        calls.put(JSONObject().put("name", call.name).put("arguments", call.arguments))
                    }
                    val callText = JSONObject().put("tool_calls", calls).toString()
                    if (msg.content.isBlank()) callText else msg.content + "\n" + callText
                }
                else -> msg.content.ifBlank { if (msg.imagesBase64.isNotEmpty()) "Describe the attached image." else "" }
            }
            adapted += PromptMessage(role, body)
        }
        if (instruction != null) {
            val system = adapted.indexOfFirst { it.role == "system" }
            if (system >= 0) {
                val old = adapted[system]
                adapted[system] = old.copy(content = (old.content.trimEnd() + "\n\n" + instruction).trim())
            } else {
                adapted.add(0, PromptMessage("system", instruction))
            }
        }
        return adapted
    }

    /** Renders adapted messages into a single prompt for engines that take raw text input. */
    fun toSinglePrompt(messages: List<PromptMessage>, modelHint: String = ""): String {
        val gemma = modelHint.contains("gemma", ignoreCase = true)
        return if (gemma) {
            val out = StringBuilder()
            for (message in messages) {
                val role = if (message.role == "assistant") "model" else "user"
                val content = if (message.role == "system") "System: ${message.content}" else message.content
                out.append("<start_of_turn>").append(role).append('\n')
                out.append(content.trim()).append("<end_of_turn>\n")
            }
            out.append("<start_of_turn>model\n")
            out.toString()
        } else {
            val out = StringBuilder()
            for (message in messages) {
                val role = when (message.role) {
                    "assistant" -> "assistant"
                    "tool" -> "user"
                    "system" -> "system"
                    else -> "user"
                }
                out.append("<|im_start|>").append(role).append('\n')
                out.append(message.content).append("<|im_end|>\n")
            }
            out.append("<|im_start|>assistant\n")
            out.toString()
        }
    }

    /**
     * Extracts function calls from model text. Supports Qwen/Hermes `<tool_call>` blocks,
     * `{"tool_calls":[...]}` envelopes, single `{"name":..,"arguments":..}` objects and fenced JSON.
     */
    fun parseToolCalls(text: String): List<ToolCall> {
        val cleaned = text.replace(Regex("(?is)<think>.*?</think>"), "").trim()
        if (cleaned.isEmpty()) return emptyList()
        val out = ArrayList<ToolCall>()
        val tagRegex = Regex("(?is)<tool_call>(.*?)</tool_call>")
        val matches = tagRegex.findAll(cleaned).toList()
        if (matches.isNotEmpty()) {
            for (match in matches) {
                parseToolJson(match.groupValues[1].trim(), out)
            }
            return out
        }
        parseToolJson(stripCodeFence(cleaned), out)
        return out
    }

    private fun stripCodeFence(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) return trimmed.removePrefix("```").removeSuffix("```").trim()
        val lastFence = trimmed.lastIndexOf("```")
        val body = if (lastFence > firstNewline) trimmed.substring(firstNewline + 1, lastFence) else trimmed.substring(firstNewline + 1)
        return body.trim()
    }

    private fun parseToolJson(raw: String, out: MutableList<ToolCall>) {
        val candidate = extractJsonObject(raw) ?: return
        val parsed = runCatching { JSONObject(candidate) }.getOrNull()
        if (parsed != null) {
            val calls = parsed.optJSONArray("tool_calls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    calls.optJSONObject(i)?.let { addCall(it, out) }
                }
                return
            }
            addCall(parsed, out)
            return
        }
        val array = runCatching { JSONArray(candidate) }.getOrNull() ?: return
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { addCall(it, out) }
        }
    }

    private fun extractJsonObject(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val start = text.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) return null
        val end = text.lastIndexOfAny(charArrayOf('}', ']'))
        if (end <= start) return null
        return text.substring(start, end + 1)
    }

    private fun addCall(obj: JSONObject, out: MutableList<ToolCall>) {
        val fn = obj.optJSONObject("function")
        val name = (fn?.optString("name") ?: obj.optString("name")).trim()
        if (name.isEmpty()) return
        val rawArgs = fn?.opt("arguments") ?: obj.opt("arguments") ?: obj.opt("parameters")
        val args = stringifyArguments(rawArgs)
        val id = obj.optString("id").ifBlank {
            val safe = name.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24)
            "call_${out.size}_${safe.ifBlank { "tool" }}"
        }
        out += ToolCall(id = id, name = name, arguments = args, type = obj.optString("type").ifBlank { "function" })
    }

    fun route(
        request: GenerationRequest,
        generatedText: String,
        hitTokenLimit: Boolean = false,
    ): RoutedCompletion {
        val calls = if (!request.toolsJson.isNullOrBlank()) parseToolCalls(generatedText) else emptyList()
        if (calls.isNotEmpty()) {
            return RoutedCompletion(content = "", toolCalls = calls, finishReason = "tool_calls")
        }
        return RoutedCompletion(
            content = generatedText,
            toolCalls = emptyList(),
            finishReason = if (hitTokenLimit) "length" else "stop",
        )
    }

    fun completionJson(
        id: String,
        created: Long,
        model: String,
        routed: RoutedCompletion,
        promptTokens: Int = 0,
        completionTokens: Int = 0,
    ): String {
        val message = JSONObject().put("role", "assistant")
        if (routed.toolCalls.isNotEmpty()) {
            message.put("content", JSONObject.NULL)
            val calls = JSONArray()
            routed.toolCalls.forEach { calls.put(it.toOpenAiJson()) }
            message.put("tool_calls", calls)
        } else {
            message.put("content", routed.content)
        }
        val choice = JSONObject()
            .put("index", 0)
            .put("message", message)
            .put("finish_reason", routed.finishReason)
        return JSONObject()
            .put("id", id)
            .put("object", "chat.completion")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", promptTokens)
                    .put("completion_tokens", completionTokens)
                    .put("total_tokens", promptTokens + completionTokens),
            )
            .toString()
    }

    fun contentChunkJson(
        id: String,
        created: Long,
        model: String,
        content: String,
        first: Boolean,
    ): String {
        val delta = JSONObject()
        if (first) delta.put("role", "assistant")
        delta.put("content", content)
        return chunkJson(id, created, model, delta, null)
    }

    fun toolChunkJson(
        id: String,
        created: Long,
        model: String,
        calls: List<ToolCall>,
        first: Boolean,
    ): String {
        val delta = JSONObject()
        if (first) {
            delta.put("role", "assistant")
            delta.put("content", JSONObject.NULL)
        }
        val arr = JSONArray()
        calls.forEachIndexed { index, call ->
            arr.put(
                JSONObject()
                    .put("index", index)
                    .put("id", call.id)
                    .put("type", call.type)
                    .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)),
            )
        }
        delta.put("tool_calls", arr)
        return chunkJson(id, created, model, delta, null)
    }

    fun finishChunkJson(id: String, created: Long, model: String, finishReason: String): String {
        return chunkJson(id, created, model, JSONObject(), finishReason)
    }

    private fun chunkJson(
        id: String,
        created: Long,
        model: String,
        delta: JSONObject,
        finishReason: String?,
    ): String {
        val choice = JSONObject()
            .put("index", 0)
            .put("delta", delta)
            .put("finish_reason", finishReason ?: JSONObject.NULL)
        return JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)
            .put("choices", JSONArray().put(choice))
            .toString()
    }

    /** Complete SSE stream for an already-routed completion (used for buffered tool calls). */
    fun streamEventsForRouted(
        id: String,
        created: Long,
        model: String,
        routed: RoutedCompletion,
    ): List<String> {
        val events = ArrayList<String>()
        if (routed.toolCalls.isNotEmpty()) {
            events += sseFrame(toolChunkJson(id, created, model, routed.toolCalls, first = true))
        } else {
            events += sseFrame(contentChunkJson(id, created, model, routed.content, first = true))
        }
        events += sseFrame(finishChunkJson(id, created, model, routed.finishReason))
        events += SSE_DONE
        return events
    }

    fun sseFrame(json: String): String = "data: $json\n\n"

    fun errorJson(message: String, type: String = "invalid_request_error"): String =
        JSONObject()
            .put("error", JSONObject().put("message", message).put("type", type).put("param", JSONObject.NULL).put("code", JSONObject.NULL))
            .toString()

    fun modelsJson(modelIds: List<String>, created: Long = System.currentTimeMillis() / 1000): String {
        val data = JSONArray()
        modelIds.filter { it.isNotBlank() }.distinct().forEach { modelId ->
            data.put(
                JSONObject()
                    .put("id", modelId)
                    .put("object", "model")
                    .put("created", created)
                    .put("owned_by", "shellforge-local"),
            )
        }
        return JSONObject().put("object", "list").put("data", data).toString()
    }

    fun argumentsObject(arguments: String): JSONObject? =
        runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrNull()
}

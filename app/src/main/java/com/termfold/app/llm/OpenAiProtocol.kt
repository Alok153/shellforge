package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

data class PromptMessage(
    val role: String,
    val content: String,
)

data class RoutedCompletion(
    val content: String,
    val toolCalls: List<ToolCall>,
    val finishReason: String,
    /** Thinking text separated from content when Thinking mode is enabled. */
    val reasoningContent: String = "",
)

/** One ordered slice of streamed model text, separated into reasoning or visible content. */
data class StreamTextPart(
    val text: String,
    val reasoning: Boolean,
)

/** Result of splitting thinking tags from visible model output. */
data class ThinkingSplit(
    val reasoningContent: String,
    val content: String,
)

/** Incremental streaming output event emitted by [OpenAiProtocol.ToolCallStreamParser]. */
sealed interface ToolStreamEvent {
    data class Content(val text: String) : ToolStreamEvent
    data class Calls(val calls: List<ToolCall>) : ToolStreamEvent
}

/**
 * Deterministic RFC-8259 serializer used for tool arguments and repaired tool-call JSON.
 * It never delegates to `JSONObject.toString()`, so escaping stays identical on Android and JVM.
 */
internal object StrictJson {
    fun quote(value: String): String = buildString(value.length + 16) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) appendUnicodeEscape(ch) else append(ch)
            }
        }
        append('"')
    }

    fun serialize(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> quote(value)
        is Boolean -> value.toString()
        is Float -> if (value.isFinite()) value.toString() else "null"
        is Double -> if (value.isFinite()) value.toString() else "null"
        is Number -> value.toString()
        is JSONObject -> {
            val out = StringBuilder("{")
            val keys = value.keys()
            var first = true
            while (keys.hasNext()) {
                val key = keys.next()
                if (!first) out.append(',')
                first = false
                out.append(quote(key)).append(':').append(serialize(value.opt(key)))
            }
            out.append('}').toString()
        }
        is JSONArray -> {
            val out = StringBuilder("[")
            for (i in 0 until value.length()) {
                if (i > 0) out.append(',')
                out.append(serialize(value.opt(i)))
            }
            out.append(']').toString()
        }
        is Map<*, *> -> {
            val out = StringBuilder("{")
            var first = true
            for ((key, item) in value) {
                if (!first) out.append(',')
                first = false
                out.append(quote(key?.toString() ?: "null")).append(':').append(serialize(item))
            }
            out.append('}').toString()
        }
        is Collection<*> -> value.joinToString(prefix = "[", postfix = "]", separator = ",") { serialize(it) }
        is Array<*> -> value.joinToString(prefix = "[", postfix = "]", separator = ",") { serialize(it) }
        else -> quote(value.toString())
    }

    private fun StringBuilder.appendUnicodeEscape(ch: Char) {
        val digits = "0123456789abcdef"
        val code = ch.code
        append("\\u")
        append(digits[(code shr 12) and 0xF])
        append(digits[(code shr 8) and 0xF])
        append(digits[(code shr 4) and 0xF])
        append(digits[code and 0xF])
    }
}

/**
 * Fallback repair for tool-call JSON from local models that forget to escape double quotes or
 * raw control characters inside multi-line string values (`content`, `command`, `oldString`,
 * ...). Repair runs only after strict JSON parsing fails and produces strict RFC-8259 JSON.
 */
internal object LenientToolJson {
    private val LONG_TEXT_KEYS = setOf(
        "content", "contents", "oldString", "newString", "old_string", "new_string",
        "oldText", "newText", "command", "cmd", "filePath", "file_path", "path",
        "text", "patch", "diff", "code", "source", "target", "script", "html", "css",
        "body", "data", "template", "message", "description", "prompt", "input", "output",
        "query", "search", "replace", "replacement", "pattern", "glob", "include", "exclude",
        "directory", "dir", "filename", "fileName", "destination", "dest", "cwd", "workdir",
        "encoding", "newContent", "fileContent", "selection", "snippet",
    )
    private val OTHER_KEYS = setOf(
        "name", "id", "type", "arguments", "parameters", "function", "tool_call", "tool_calls",
        "overwrite", "overwrite_all", "append", "create", "force", "recursive", "recursive_flag",
        "mode", "timeout", "timeout_ms", "url", "uri", "method", "headers", "env", "args",
        "options", "settings", "config", "value", "key", "keys", "values", "items", "entries",
        "tags", "label", "title", "summary", "details", "reason", "comment", "comments",
        "limit", "offset", "line", "lines", "lineNumber", "startLine", "endLine", "start", "end",
        "count", "depth", "max", "min", "maxResults", "max_results", "paths", "files",
        "filePaths", "directories", "ignore", "edits", "matches", "replacements", "changes",
        "hunks", "range", "from", "to", "src", "dst", "origin", "original", "updated",
        "language", "format", "indent", "replace_all", "replaceAll", "verbose", "encoding",
    )
    private val KNOWN_KEYS = LONG_TEXT_KEYS + OTHER_KEYS
    private val NUMBER_REGEX = Regex("""-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")

    private fun allowsFollowingKey(initial: String?, next: String): Boolean {
        if (initial == null || initial !in LONG_TEXT_KEYS) return true
        return next in KNOWN_KEYS
    }

    private fun decodeKeyContent(raw: String): String = buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '\\' || i + 1 >= raw.length) {
                append(ch)
                i++
                continue
            }
            when (val next = raw[i + 1]) {
                '"' -> { append('"'); i += 2 }
                '\\' -> { append('\\'); i += 2 }
                '/' -> { append('/'); i += 2 }
                'b' -> { append('\b'); i += 2 }
                'f' -> { append('\u000C'); i += 2 }
                'n' -> { append('\n'); i += 2 }
                'r' -> { append('\r'); i += 2 }
                't' -> { append('\t'); i += 2 }
                'u' -> {
                    val hex = if (i + 6 <= raw.length) raw.substring(i + 2, i + 6) else ""
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        append(code.toChar())
                        i += 6
                    } else {
                        append(next)
                        i += 2
                    }
                }
                else -> { append(next); i += 2 }
            }
        }
    }

    private fun isValueStringBoundary(
        src: CharSequence,
        quoteIndex: Int,
        key: String?,
        inObject: Boolean,
    ): Boolean {
        var i = quoteIndex + 1
        val len = src.length
        while (i < len && src[i].isWhitespace()) i++
        if (i >= len) return false
        return when (src[i]) {
            '}' -> inObject
            ']' -> !inObject
            ',' -> {
                i++
                while (i < len && src[i].isWhitespace()) i++
                if (i >= len) return false
                if (src[i] == '}' || src[i] == ']') return true
                if (inObject) {
                    if (src[i] != '"') return false
                    val keyStart = i + 1
                    var j = keyStart
                    var escaped = false
                    var closed = -1
                    while (j < len) {
                        val ch = src[j]
                        if (escaped) {
                            escaped = false
                        } else if (ch == '\\') {
                            escaped = true
                        } else if (ch == '"') {
                            closed = j
                            break
                        }
                        j++
                    }
                    if (closed < 0) return false
                    var k = closed + 1
                    while (k < len && src[k].isWhitespace()) k++
                    if (k >= len || src[k] != ':') return false
                    allowsFollowingKey(key, decodeKeyContent(src.subSequence(keyStart, closed).toString()))
                } else {
                    val ch = src[i]
                    ch == '{' || ch == '[' || ch == '"' || ch == '-' || ch.isDigit() ||
                        ch == 't' || ch == 'f' || ch == 'n'
                }
            }
            else -> false
        }
    }

    /**
     * Lenient recursive parser for one complete JSON value starting at [start]. Returns strict
     * RFC-8259 JSON text and records the exclusive end offset in [endExclusive].
     */
    class Parser(private val src: String, start: Int = 0) {
        var index: Int = start
            private set
        var endExclusive: Int = start
            private set

        fun parseRoot(): String? {
            skipWs()
            val value = parseValue(key = null, inObject = false) ?: return null
            endExclusive = index
            return value
        }

        private fun skipWs() {
            while (index < src.length && src[index].isWhitespace()) index++
        }

        private fun parseValue(key: String?, inObject: Boolean): String? {
            skipWs()
            if (index >= src.length) return null
            return when (src[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseStringValue(key, inObject)
                't' -> parseLiteral("true")
                'f' -> parseLiteral("false")
                'n' -> parseLiteral("null")
                else -> parseNumber()
            }
        }

        private fun parseLiteral(literal: String): String? {
            if (!src.startsWith(literal, index)) return null
            val end = index + literal.length
            if (end < src.length && (src[end].isLetterOrDigit() || src[end] == '_')) return null
            index = end
            return literal
        }

        private fun parseNumber(): String? {
            val start = index
            while (index < src.length) {
                val ch = src[index]
                if (ch.isWhitespace() || ch == ',' || ch == '}' || ch == ']') break
                index++
            }
            val token = src.substring(start, index)
            if (token.isEmpty() || !NUMBER_REGEX.matches(token)) return null
            return token
        }

        private fun parseObject(): String? {
            index++
            val out = StringBuilder("{")
            skipWs()
            if (index >= src.length) return null
            if (src[index] == '}') {
                index++
                out.append('}')
                return out.toString()
            }
            var first = true
            while (true) {
                skipWs()
                if (index >= src.length) return null
                if (src[index] == '}') {
                    index++
                    out.append('}')
                    return out.toString()
                }
                val key = parseKey() ?: return null
                skipWs()
                if (index >= src.length || src[index] != ':') return null
                index++
                val value = parseValue(key, inObject = true) ?: return null
                if (!first) out.append(',')
                first = false
                out.append(StrictJson.quote(key)).append(':').append(value)
                skipWs()
                if (index >= src.length) return null
                when (src[index]) {
                    ',' -> { index++; continue }
                    '}' -> {
                        index++
                        out.append('}')
                        return out.toString()
                    }
                    else -> return null
                }
            }
        }

        private fun parseArray(): String? {
            index++
            val out = StringBuilder("[")
            skipWs()
            if (index >= src.length) return null
            if (src[index] == ']') {
                index++
                out.append(']')
                return out.toString()
            }
            var first = true
            while (true) {
                skipWs()
                if (index >= src.length) return null
                if (src[index] == ']') {
                    index++
                    out.append(']')
                    return out.toString()
                }
                val value = parseValue(key = null, inObject = false) ?: return null
                if (!first) out.append(',')
                first = false
                out.append(value)
                skipWs()
                if (index >= src.length) return null
                when (src[index]) {
                    ',' -> { index++; continue }
                    ']' -> {
                        index++
                        out.append(']')
                        return out.toString()
                    }
                    else -> return null
                }
            }
        }

        private fun parseKey(): String? {
            skipWs()
            if (index >= src.length) return null
            if (src[index] == '"') {
                val key = parseStrictQuotedString() ?: return null
                if (key.isEmpty()) return null
                return key
            }
            val start = index
            while (index < src.length && src[index] != ':' && !src[index].isWhitespace() &&
                src[index] != ',' && src[index] != '}'
            ) {
                index++
            }
            val raw = src.substring(start, index).trim()
            return raw.takeIf { it.isNotEmpty() }
        }

        private fun parseStrictQuotedString(): String? {
            if (index >= src.length || src[index] != '"') return null
            index++
            val out = StringBuilder()
            while (index < src.length) {
                val ch = src[index]
                if (ch == '"') {
                    index++
                    return out.toString()
                }
                if (ch == '\\') {
                    if (index + 1 >= src.length) return null
                    when (val next = src[index + 1]) {
                        '"' -> { out.append('"'); index += 2 }
                        '\\' -> { out.append('\\'); index += 2 }
                        '/' -> { out.append('/'); index += 2 }
                        'b' -> { out.append('\b'); index += 2 }
                        'f' -> { out.append('\u000C'); index += 2 }
                        'n' -> { out.append('\n'); index += 2 }
                        'r' -> { out.append('\r'); index += 2 }
                        't' -> { out.append('\t'); index += 2 }
                        'u' -> {
                            if (index + 6 > src.length) return null
                            val code = src.substring(index + 2, index + 6).toIntOrNull(16) ?: return null
                            out.append(code.toChar())
                            index += 6
                        }
                        else -> { out.append(next); index += 2 }
                    }
                    continue
                }
                out.append(ch)
                index++
            }
            return null
        }

        private fun parseStringValue(key: String?, inObject: Boolean): String? {
            index++ // opening quote
            val content = StringBuilder()
            while (index < src.length) {
                val ch = src[index]
                when {
                    ch == '\\' -> {
                        if (index + 1 >= src.length) return null
                        val next = src[index + 1]
                        when {
                            next == '"' || next == '\\' || next == '/' || next == 'b' ||
                                next == 'f' || next == 'n' || next == 'r' || next == 't' -> {
                                content.append('\\').append(next)
                                index += 2
                            }
                            next == 'u' -> {
                                val end = index + 6
                                val validHex = end <= src.length &&
                                    (index + 2 until end).all { src[it].isDigit() || src[it].lowercaseChar() in 'a'..'f' }
                                if (validHex) {
                                    content.append(src, index, end)
                                    index = end
                                } else {
                                    content.append("\\\\")
                                    index++
                                }
                            }
                            else -> {
                                content.append("\\\\")
                                index++
                            }
                        }
                    }
                    ch == '"' -> {
                        if (isValueStringBoundary(src, index, key, inObject)) {
                            index++
                            return "\"" + content + "\""
                        }
                        content.append("\\\"")
                        index++
                    }
                    ch == '\n' -> { content.append("\\n"); index++ }
                    ch == '\r' -> { content.append("\\r"); index++ }
                    ch == '\t' -> { content.append("\\t"); index++ }
                    ch == '\b' -> { content.append("\\b"); index++ }
                    ch == '\u000C' -> { content.append("\\f"); index++ }
                    ch.code < 0x20 -> {
                        val digits = "0123456789abcdef"
                        val code = ch.code
                        content.append("\\u")
                            .append(digits[(code shr 12) and 0xF])
                            .append(digits[(code shr 8) and 0xF])
                            .append(digits[(code shr 4) and 0xF])
                            .append(digits[code and 0xF])
                        index++
                    }
                    else -> { content.append(ch); index++ }
                }
            }
            return null
        }
    }

    /**
     * Incremental structural scanner for a streamed JSON tool-call envelope. It understands
     * known multi-line string keys so unescaped quotes and braces inside `content` do not end
     * the JSON block early. It stores no output; [Parser] repairs the complete block later.
     */
    class StreamEndScanner {
        private class Frame(val isObject: Boolean) {
            var expectKey: Boolean = isObject
            var expectValue: Boolean = !isObject
            var key: String? = null
        }

        private val stack = ArrayList<Frame>()
        private var pos = 0
        private var started = false
        private var failed = false
        private var inString = false
        private var stringIsKey = false
        private var stringKey: String? = null
        private val keyBuilder = StringBuilder()

        /** Returns the exclusive end offset once the root value closes, or null when incomplete. */
        fun findEnd(buffer: CharSequence): Int? {
            if (failed) return null
            val len = buffer.length
            while (pos < len) {
                if (inString) {
                    if (stringIsKey) {
                        val consumed = scanKeyStringChar(buffer, len)
                        if (!consumed) return null
                    } else {
                        val consumed = scanValueStringChar(buffer, len)
                        if (!consumed) return null
                    }
                    continue
                }
                val ch = buffer[pos]
                if (ch.isWhitespace()) {
                    pos++
                    continue
                }
                if (ch == '"') {
                    val frame = stack.lastOrNull()
                    if (frame == null) {
                        failed = true
                        return null
                    }
                    when {
                        frame.isObject && frame.expectKey -> {
                            inString = true
                            stringIsKey = true
                            keyBuilder.setLength(0)
                            pos++
                        }
                        frame.expectValue -> {
                            inString = true
                            stringIsKey = false
                            stringKey = frame.key
                            pos++
                        }
                        else -> {
                            failed = true
                            return null
                        }
                    }
                    continue
                }
                when (ch) {
                    '{', '[' -> {
                        val isObject = ch == '{'
                        if (stack.isNotEmpty()) {
                            val parent = stack.last()
                            if (!parent.expectValue) {
                                failed = true
                                return null
                            }
                            parent.expectValue = false
                        } else if (started) {
                            failed = true
                            return null
                        }
                        stack += Frame(isObject)
                        started = true
                        pos++
                    }
                    '}' -> {
                        val top = stack.lastOrNull()
                        if (top == null || !top.isObject) {
                            failed = true
                            return null
                        }
                        stack.removeAt(stack.lastIndex)
                        pos++
                        if (stack.isEmpty()) return pos
                    }
                    ']' -> {
                        val top = stack.lastOrNull()
                        if (top == null || top.isObject) {
                            failed = true
                            return null
                        }
                        stack.removeAt(stack.lastIndex)
                        pos++
                        if (stack.isEmpty()) return pos
                    }
                    ':' -> {
                        val top = stack.lastOrNull()
                        if (top == null || !top.isObject || top.expectKey) {
                            failed = true
                            return null
                        }
                        top.expectValue = true
                        pos++
                    }
                    ',' -> {
                        val top = stack.lastOrNull()
                        if (top == null || top.expectValue) {
                            failed = true
                            return null
                        }
                        if (top.isObject) {
                            top.expectKey = true
                            top.expectValue = false
                            top.key = null
                        } else {
                            top.expectValue = true
                        }
                        pos++
                    }
                    else -> {
                        val top = stack.lastOrNull()
                        if (top == null) {
                            failed = true
                            return null
                        }
                        if (top.expectValue) top.expectValue = false
                        pos++
                    }
                }
            }
            return null
        }

        /** Returns false when more lookahead is needed (cursor stays at the current char). */
        private fun scanKeyStringChar(buffer: CharSequence, len: Int): Boolean {
            val ch = buffer[pos]
            if (ch == '\\') {
                if (pos + 1 >= len) return false
                if (buffer[pos + 1] == 'u') {
                    if (pos + 6 > len) return false
                    appendKeyEscape(buffer.subSequence(pos, pos + 6).toString())
                    pos += 6
                } else {
                    appendKeyEscape(buffer.subSequence(pos, pos + 2).toString())
                    pos += 2
                }
                return true
            }
            if (ch == '"') {
                val frame = stack.lastOrNull()
                if (frame == null) {
                    failed = true
                    return true
                }
                frame.key = keyBuilder.toString()
                frame.expectKey = false
                frame.expectValue = false
                inString = false
                stringIsKey = false
                keyBuilder.setLength(0)
                pos++
                return true
            }
            keyBuilder.append(ch)
            pos++
            return true
        }

        private fun appendKeyEscape(escaped: String) {
            if (escaped.length >= 2 && escaped[0] == '\\') {
                when (val code = escaped[1]) {
                    'u' -> {
                        val value = escaped.substring(2).toIntOrNull(16)
                        if (value != null) keyBuilder.append(value.toChar()) else keyBuilder.append(code)
                    }
                    'n' -> keyBuilder.append('\n')
                    'r' -> keyBuilder.append('\r')
                    't' -> keyBuilder.append('\t')
                    'b' -> keyBuilder.append('\b')
                    'f' -> keyBuilder.append('\u000C')
                    else -> keyBuilder.append(code)
                }
            } else {
                keyBuilder.append(escaped)
            }
        }

        /** Returns false when more lookahead is needed (cursor stays at the current char). */
        private fun scanValueStringChar(buffer: CharSequence, len: Int): Boolean {
            val ch = buffer[pos]
            if (ch == '\\') {
                if (pos + 1 >= len) return false
                if (buffer[pos + 1] == 'u' && pos + 6 > len) return false
                pos += if (buffer[pos + 1] == 'u') 6 else 2
                return true
            }
            if (ch == '"') {
                val inObject = stack.lastOrNull()?.isObject == true
                when (lookaheadBoundary(buffer, len, pos, stringKey, inObject)) {
                    false -> {
                        pos++
                        return true
                    }
                    true -> {
                        val frame = stack.lastOrNull()
                        if (frame != null) {
                            frame.expectValue = false
                            frame.key = null
                        }
                        inString = false
                        stringKey = null
                        pos++
                        return true
                    }
                    null -> return false
                }
            }
            pos++
            return true
        }

        /** Returns true/false for a decided boundary, null when more buffered chars are needed. */
        private fun lookaheadBoundary(
            buffer: CharSequence,
            len: Int,
            quoteIndex: Int,
            key: String?,
            inObject: Boolean,
        ): Boolean? {
            var i = quoteIndex + 1
            while (i < len && buffer[i].isWhitespace()) i++
            if (i >= len) return null
            return when (buffer[i]) {
                '}' -> if (inObject) true else false
                ']' -> if (!inObject) true else false
                ',' -> {
                    i++
                    while (i < len && buffer[i].isWhitespace()) i++
                    if (i >= len) return null
                    if (buffer[i] == '}' || buffer[i] == ']') {
                        return true
                    }
                    if (inObject) {
                        if (buffer[i] != '"') return false
                        val keyStart = i + 1
                        var j = keyStart
                        var escaped = false
                        var closed = -1
                        while (j < len) {
                            val c = buffer[j]
                            if (escaped) {
                                escaped = false
                            } else if (c == '\\') {
                                escaped = true
                            } else if (c == '"') {
                                closed = j
                                break
                            }
                            j++
                        }
                        if (closed < 0) return null
                        var k = closed + 1
                        while (k < len && buffer[k].isWhitespace()) k++
                        if (k >= len) return null
                        if (buffer[k] != ':') return false
                        val nextKey = decodeKeyContent(buffer.subSequence(keyStart, closed).toString())
                        allowsFollowingKey(key, nextKey)
                    } else {
                        val c = buffer[i]
                        c == '{' || c == '[' || c == '"' || c == '-' || c.isDigit() ||
                            c == 't' || c == 'f' || c == 'n'
                    }
                }
                else -> false
            }
        }
    }
}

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
        val topLevelThinking = if (body.has("enable_thinking") && !body.isNull("enable_thinking")) {
            parseOptionalBoolean(body.opt("enable_thinking"))
        } else {
            null
        }
        val templateThinking = body.optJSONObject("chat_template_kwargs")?.let { kwargs ->
            if (kwargs.has("enable_thinking") && !kwargs.isNull("enable_thinking")) {
                parseOptionalBoolean(kwargs.opt("enable_thinking"))
            } else {
                null
            }
        }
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
            enableThinking = topLevelThinking ?: templateThinking,
        )
    }

    private fun parseOptionalBoolean(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> when (raw.trim().lowercase(Locale.US)) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
        else -> null
    }

    /** True for Qwen3 / Qwen3.5 model names and families that support Thinking mode. */
    fun supportsThinkingMode(vararg hints: String?): Boolean {
        val text = hints.filterNotNull().joinToString(" ").lowercase(Locale.US)
        if (text.isBlank()) return false
        return Regex("""qwen[-_ ]?3(?:\D|$)""").containsMatchIn(text)
    }

    /** Adds the Qwen3 no-think prefill (empty think block) after the chat template when OFF. */
    fun adaptThinkingPrompt(
        prompt: String,
        enableThinking: Boolean,
        modelHint: String,
    ): String {
        if (enableThinking || !supportsThinkingMode(modelHint)) return prompt
        val trimmed = prompt.trimEnd()
        val lower = trimmed.lowercase(Locale.US)
        val closeTag = "</think>"
        if (lower.endsWith(closeTag)) {
            return if (prompt.endsWith("\n\n")) prompt else "$trimmed\n\n"
        }
        val openTag = "<think>"
        val base = if (lower.endsWith(openTag)) {
            trimmed.dropLast(openTag.length).trimEnd()
        } else {
            trimmed
        }
        // Empty think block prefill: assistant line break, open tag, blank body, close tag.
        return base + "\n" + openTag + "\n\n" + closeTag + "\n\n"
    }

    /** True when a prompt already ends inside an unclosed think block (Qwen3.5 ON prefill). */
    fun promptEndsInOpenThink(prompt: String): Boolean {
        val trimmed = prompt.trimEnd()
        val lower = trimmed.lowercase(Locale.US)
        if (lower.endsWith("</think>") || lower.endsWith("</thinking>")) return false
        return lower.endsWith("<think>") || lower.endsWith("<thinking>")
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

    /** Serializes tool arguments as a valid JSON document string for OpenAI `function.arguments`. */
    private fun stringifyArguments(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> "{}"
        is JSONObject, is JSONArray -> StrictJson.serialize(raw)
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                "{}"
            } else {
                val parsed = runCatching { JSONTokener(trimmed).nextValue() }.getOrNull()
                when (parsed) {
                    is JSONObject, is JSONArray -> StrictJson.serialize(parsed)
                    is String -> StrictJson.quote(parsed)
                    is Number, is Boolean -> parsed.toString()
                    else -> StrictJson.quote(trimmed)
                }
            }
        }
        is Number, is Boolean -> raw.toString()
        is Map<*, *>, is Collection<*> -> StrictJson.serialize(raw)
        else -> StrictJson.quote(raw.toString())
    }

    private fun isGemma4Model(hint: String?): Boolean {
        if (hint.isNullOrBlank()) return false
        return Regex("""(?i)gemma[-_ ]?4(?:\D|$)""").containsMatchIn(hint)
    }

    /** System instruction appended whenever the request carries OpenAI `tools` / `tool_choice`. */
    fun toolInstructions(
        toolsJson: String?,
        toolChoiceJson: String?,
        modelHint: String? = null,
    ): String? {
        if (toolsJson.isNullOrBlank() && toolChoiceJson.isNullOrBlank()) return null
        val gemma4 = isGemma4Model(modelHint)
        return buildString {
            append("You are a coding assistant running locally. You can call the following tools.\n")
            if (!toolsJson.isNullOrBlank()) {
                append("Available tools (OpenAI JSON Schema):\n")
                append(toolsJson).append('\n')
            }
            if (!toolChoiceJson.isNullOrBlank()) {
                append("Tool choice: ").append(toolChoiceJson).append('\n')
            }
            if (gemma4) {
                append("When a tool is needed, reply ONLY with a Gemma tool call in this shape:\n")
                append("<|tool_call>call:<tool name>{key:<|\"|>value<|\"|>,...}<tool_call|>\n")
                append("Use the exact parameter names and types from the schema. Wrap every string ")
                append("value in <|\"|>...<|\"|> so HTML/CSS/JS quotes, braces and newlines stay ")
                append("literal without JSON escaping; leave numbers, booleans and null unquoted. ")
                append("Do not wrap a normal answer in a tool call.\n")
            } else {
                append("When a tool is needed, reply ONLY with JSON in this shape:\n")
                append("<tool_call>{\"name\":\"<tool name>\",\"arguments\":{...}}</tool_call>\n")
                append("You may also emit {\"tool_calls\":[{\"name\":\"<tool name>\",\"arguments\":{...}}]}.\n")
                append("Use exact parameter names and types from the schema. Arguments must be valid JSON ")
                append("(escape quotes in multi-line HTML or code as \\n and \\\"). Do not wrap a normal answer in that JSON.")
            }
        }
    }

    /** Converts OpenAI messages to role/content pairs and adapts tool schemas for local models. */
    fun adaptMessages(
        request: GenerationRequest,
        modelHint: String? = null,
    ): List<PromptMessage> {
        val adapted = ArrayList<PromptMessage>(request.messages.size + 1)
        val instruction = toolInstructions(
            request.toolsJson,
            request.toolChoiceJson,
            modelHint ?: request.model,
        )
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
                        val args = argumentsObject(call.arguments)?.let { it as Any } ?: call.arguments
                        calls.put(
                            JSONObject()
                                .put("id", call.id)
                                .put("name", call.name)
                                .put("arguments", args),
                        )
                    }
                    val callText = StrictJson.serialize(JSONObject().put("tool_calls", calls))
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
     * `{"tool_calls":[...]}` envelopes, singular `{"tool_call":{...}}` wrappers, single
     * `{"name":..,"arguments":..}` objects and fenced JSON blocks. When [declaredTools] is
     * provided, calls are validated against those names (a standalone object must match one).
     */
    fun parseToolCalls(
        text: String,
        declaredTools: Set<String> = emptySet(),
    ): List<ToolCall> {
        val cleaned = splitThinking(text, separateReasoning = false).content.trim()
        if (cleaned.isEmpty()) return emptyList()
        val out = ArrayList<ToolCall>()

        val openRegex = Regex("(?:<\\|tool_call>|<tool_call>)")
        val closeRegex = Regex("(?:<tool_call\\|>|<\\|tool_call\\|>|</tool_call>)")
        val tagRegex = Regex("(?is)(?:<\\|tool_call>|<tool_call>)(.*?)(?:<tool_call\\|>|<\\|tool_call\\|>|</tool_call>)")
        val matches = tagRegex.findAll(cleaned).toList()
        if (matches.isNotEmpty()) {
            for (match in matches) {
                parseToolCallBlock(match.groupValues[1], declaredTools, out)
            }
        }
        // Recover truncated/unclosed tag blocks (missing <tool_call|> or closing brace) that the
        // paired regex above cannot match. Never fall back to raw prose when tool markup exists.
        var sawUnclosedTag = false
        var cursor = 0
        while (true) {
            val open = openRegex.find(cleaned, cursor) ?: break
            val openStart = open.range.first
            val covered = matches.any { openStart in it.range }
            if (covered) {
                cursor = open.range.last + 1
                continue
            }
            val after = open.range.last + 1
            val nextOpen = openRegex.find(cleaned, after)
            val close = closeRegex.find(cleaned, after)
            val end = when {
                close != null && (nextOpen == null || close.range.first < nextOpen.range.first) ->
                    close.range.first
                nextOpen != null -> nextOpen.range.first
                else -> cleaned.length
            }
            val block = cleaned.substring(after, end)
            val before = out.size
            parseToolCallBlock(block, declaredTools, out)
            if (out.size == before) sawUnclosedTag = true
            cursor = maxOf(end + 1, after)
        }
        if (matches.isNotEmpty() || sawUnclosedTag) return out
        if (declaredTools.isNotEmpty() && cleaned.contains("call:")) {
            val start = cleaned.indexOf("call:")
            val gemma = GemmaToolCallParser.parse(cleaned.substring(start), declaredTools)
            if (gemma.isNotEmpty()) {
                out += gemma
                return out
            }
        }

        val fenceRegex = Regex("(?is)```(?:json)?\\s*(.*?)```")
        val fences = fenceRegex.findAll(cleaned).toList()
        for (fence in fences) {
            parseToolCallBlock(fence.groupValues[1], declaredTools, out)
        }
        if (out.isEmpty() && fences.isEmpty()) {
            parseToolJson(stripCodeFence(cleaned), out, declaredTools, allowStandalone = true)
        }
        if (out.isEmpty() && fences.isNotEmpty()) {
            parseToolJson(stripCodeFence(cleaned), out, declaredTools, allowStandalone = true)
        }
        return out
    }

    /** Parses one tool-call body from a Gemma native tag, JSON tag or fused response. */
    internal fun parseToolCallBlock(
        raw: String,
        declaredTools: Set<String>,
        out: MutableList<ToolCall> = ArrayList(),
    ): List<ToolCall> {
        val text = raw.trim()
        if (text.isEmpty()) return out
        val gemma = GemmaToolCallParser.parse(text, declaredTools)
        if (gemma.isNotEmpty()) {
            out += gemma
            return out
        }
        parseToolJson(text, out, declaredTools, allowStandalone = true)
        return out
    }

    /**
     * Stream-safe OpenAI tool-call state machine. It buffers partial tag prefixes while streaming
     * prose, captures `<|tool_call>...<tool_call|>`, `<tool_call>...</tool_call>` and `{"tool_call"`
     * envelopes, then emits parsed [ToolCall]s as standard SSE deltas.
     */
    class ToolCallStreamParser(
        private val declaredTools: Set<String> = emptySet(),
        private val enabled: Boolean = true,
        /** Reports truncated/malformed buffered tool calls instead of dropping them silently. */
        private val onParseFailure: ((reason: String, raw: String) -> Unit)? = null,
    ) {
        private enum class Mode { TEXT, TAG, JSON }

        private val pending = StringBuilder()
        private val toolBuffer = StringBuilder()
        private var mode = Mode.TEXT
        private var openedToken = ""
        private var jsonScanner: LenientToolJson.StreamEndScanner? = null

        var sawToolCalls: Boolean = false
            private set

        fun feed(chunk: String): List<ToolStreamEvent> {
            if (!enabled) {
                return if (chunk.isEmpty()) emptyList() else listOf(ToolStreamEvent.Content(chunk))
            }
            if (chunk.isNotEmpty()) pending.append(chunk)
            return drain(final = false)
        }

        fun finish(): List<ToolStreamEvent> {
            if (!enabled) return emptyList()
            val out = drain(final = true)
            pending.setLength(0)
            toolBuffer.setLength(0)
            openedToken = ""
            jsonScanner = null
            mode = Mode.TEXT
            return out
        }

        private fun drain(final: Boolean): List<ToolStreamEvent> {
            val out = ArrayList<ToolStreamEvent>()
            while (true) {
                when (mode) {
                    Mode.TEXT -> {
                        if (pending.isEmpty()) break
                        val text = pending.toString()
                        var bestIndex = -1
                        var bestToken = ""
                        for (token in STREAM_START_TOKENS) {
                            val index = text.indexOf(token)
                            if (index >= 0 && (bestIndex < 0 || index < bestIndex)) {
                                bestIndex = index
                                bestToken = token
                            }
                        }
                        if (bestIndex >= 0) {
                            if (bestIndex > 0) {
                                out += ToolStreamEvent.Content(text.substring(0, bestIndex))
                            }
                            pending.delete(0, bestIndex + bestToken.length)
                            openedToken = bestToken
                            if (bestToken.startsWith("{")) {
                                mode = Mode.JSON
                                toolBuffer.setLength(0)
                                toolBuffer.append(bestToken)
                                jsonScanner = LenientToolJson.StreamEndScanner()
                            } else {
                                mode = Mode.TAG
                                toolBuffer.setLength(0)
                            }
                            continue
                        }
                        val keep = partialStartSuffixLength(text)
                        if (final) {
                            if (keep == 0) {
                                out += ToolStreamEvent.Content(text)
                            } else if (keep < text.length) {
                                out += ToolStreamEvent.Content(text.substring(0, text.length - keep))
                            }
                            pending.setLength(0)
                            break
                        }
                        val safeLength = text.length - keep
                        if (safeLength > 0) {
                            out += ToolStreamEvent.Content(text.substring(0, safeLength))
                            pending.delete(0, safeLength)
                        }
                        break
                    }
                    Mode.TAG -> {
                        val text = pending.toString()
                        var closeIndex = -1
                        var closeToken = ""
                        for (token in STREAM_END_TAGS) {
                            val index = text.indexOf(token)
                            if (index >= 0 && (closeIndex < 0 || index < closeIndex)) {
                                closeIndex = index
                                closeToken = token
                            }
                        }
                        if (closeIndex >= 0) {
                            toolBuffer.append(text, 0, closeIndex)
                            pending.delete(0, closeIndex + closeToken.length)
                            val raw = openedToken + toolBuffer.toString().trim()
                            if (!emitBlock(out)) {
                                // Never leak a malformed Gemma/tool-call body into content.
                                reportFailure("Malformed tool call body", raw)
                            }
                            mode = Mode.TEXT
                            openedToken = ""
                            continue
                        }
                        if (final) {
                            toolBuffer.append(text)
                            pending.setLength(0)
                            finishTagBlock(out)
                            mode = Mode.TEXT
                            openedToken = ""
                            break
                        }
                        // Keep a partial closing tag in pending so a tag split across chunks is
                        // still recognized instead of being swallowed into the tool buffer.
                        val keep = partialEndSuffixLength(text)
                        val safeLength = text.length - keep
                        if (safeLength > 0) {
                            toolBuffer.append(text, 0, safeLength)
                            pending.delete(0, safeLength)
                        }
                        break
                    }
                    Mode.JSON -> {
                        if (pending.isNotEmpty()) {
                            toolBuffer.append(pending)
                            pending.setLength(0)
                        }
                        val scanner = jsonScanner ?: LenientToolJson.StreamEndScanner().also {
                            jsonScanner = it
                        }
                        val end = scanner.findEnd(toolBuffer)
                        if (end != null && end > 0) {
                            val block = toolBuffer.substring(0, end)
                            val leftover = toolBuffer.substring(end)
                            toolBuffer.setLength(0)
                            jsonScanner = null
                            if (leftover.isNotEmpty()) pending.insert(0, leftover)
                            if (!emitBlock(out, block)) {
                                reportFailure("Malformed JSON tool call arguments", block)
                            }
                            mode = Mode.TEXT
                            openedToken = ""
                            continue
                        }
                        if (final) {
                            val raw = toolBuffer.toString()
                            toolBuffer.setLength(0)
                            jsonScanner = null
                            if (raw.isNotEmpty() && !emitBlock(out, raw)) {
                                reportFailure("Incomplete JSON tool call buffer", raw)
                            }
                            mode = Mode.TEXT
                            openedToken = ""
                            break
                        }
                        break
                    }
                }
            }
            return out
        }

        /** Handles a TAG block at onDone: lenient close tag, complete call without close tag, or raw flush. */
        private data class BlockParse(
            val calls: List<ToolCall>,
            val failureReason: String? = null,
            val recovered: Boolean = false,
        )

        private fun finishTagBlock(out: MutableList<ToolStreamEvent>) {
            var raw = toolBuffer.toString()
            toolBuffer.setLength(0)
            if (raw.isEmpty()) return
            var trailing = ""
            val closeIndex = LENIENT_END_TAGS
                .map { raw.indexOf(it) }
                .filter { it >= 0 }
                .minOrNull()
            if (closeIndex != null) {
                val closeToken = LENIENT_END_TAGS.first { raw.startsWith(it, closeIndex) }
                trailing = raw.substring(closeIndex + closeToken.length)
                raw = raw.substring(0, closeIndex)
            }
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                val strict = parseStrictBlock(trimmed)
                if (strict.calls.isNotEmpty()) {
                    // A recovered truncated call still emits valid tool_calls, and its raw parse
                    // failure is recorded for Local Models Details.
                    strict.failureReason?.let { reportFailure(it, openedToken + raw) }
                    sawToolCalls = true
                    out += ToolStreamEvent.Calls(strict.calls)
                } else {
                    val reason = strict.failureReason ?: "Incomplete or malformed tool call at end of stream"
                    // Suppress the malformed tool-call body entirely; it must never leak into
                    // delta.content. The exact raw buffer is logged for Local Models Details.
                    reportFailure(reason, openedToken + raw)
                }
            } else if (openedToken.isNotEmpty() && raw.isNotEmpty()) {
                reportFailure("Empty tool call body at end of stream", openedToken + raw)
            }
            if (trailing.isNotEmpty()) out += ToolStreamEvent.Content(trailing)
        }

        /** Strict structural parse used at onDone so a complete call works without a close tag. */
        private fun parseStrictBlock(block: String): BlockParse {
            val trimmed = block.trim()
            if (trimmed.startsWith("call:")) {
                val result = GemmaToolCallParser.parseStrict(trimmed, declaredTools)
                if (result.calls.isNotEmpty()) {
                    return BlockParse(
                        calls = result.calls,
                        failureReason = result.failureReason.takeIf { result.recovered || !result.complete },
                        recovered = result.recovered,
                    )
                }
                return BlockParse(
                    emptyList(),
                    result.failureReason
                        ?: if (!result.complete) "Incomplete Gemma tool call (missing closing brace or quote)"
                        else "No declared tool call found",
                )
            }
            val calls = parseToolCallBlock(trimmed, declaredTools)
            if (calls.isNotEmpty()) return BlockParse(calls)
            return BlockParse(emptyList(), "Malformed tool call arguments")
        }

        private fun reportFailure(reason: String, raw: String) {
            // Hand the exact buffer to the handler so it can record raw length, stop reason
            // and the exact last 120 characters in Local Models -> Details.
            onParseFailure?.invoke(reason, raw)
        }

        private fun emitBlock(out: MutableList<ToolStreamEvent>, explicitBlock: String? = null): Boolean {
            val block = (explicitBlock ?: toolBuffer.toString()).trim()
            if (explicitBlock == null) toolBuffer.setLength(0)
            if (block.isEmpty()) return false
            val parsed = parseStrictBlock(block)
            if (parsed.calls.isNotEmpty()) {
                parsed.failureReason?.let { reportFailure(it, openedToken + block) }
                sawToolCalls = true
                out += ToolStreamEvent.Calls(parsed.calls)
                return true
            }
            return false
        }

        private fun partialStartSuffixLength(text: String): Int {
            var best = 0
            for (token in STREAM_START_TOKENS) {
                val max = minOf(token.length - 1, text.length)
                for (len in max downTo 1) {
                    if (text.regionMatches(text.length - len, token, 0, len)) {
                        if (len > best) best = len
                        break
                    }
                }
            }
            return best
        }

        private fun partialEndSuffixLength(text: String): Int {
            var best = 0
            for (token in STREAM_END_TAGS) {
                val max = minOf(token.length - 1, text.length)
                for (len in max downTo 1) {
                    if (text.regionMatches(text.length - len, token, 0, len)) {
                        if (len > best) best = len
                        break
                    }
                }
            }
            return best
        }

        private companion object {
            val STREAM_START_TOKENS = listOf(
                "<|tool_call>",
                "<tool_call>",
                "{\"tool_call\"",
                "{\"tool_calls\"",
            )
            val STREAM_END_TAGS = listOf("<tool_call|>", "<|tool_call|>", "</tool_call>")
            val LENIENT_END_TAGS = listOf("<tool_call|>", "<|tool_call|>", "</tool_call>")
        }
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

    /** Parses one or more balanced JSON objects/arrays contained in [raw]. */
    private fun parseToolJson(
        raw: String,
        out: MutableList<ToolCall>,
        declaredTools: Set<String>,
        allowStandalone: Boolean,
    ) {
        val text = raw.trim()
        if (text.isEmpty()) return
        // Strict RFC-8259 parsing always wins; lenient repair runs only as a fallback for
        // malformed model output with unescaped quotes/control characters in string values.
        val strictOut = ArrayList<ToolCall>()
        for (candidate in extractJsonCandidates(text)) {
            parseJsonCandidate(candidate, strictOut, declaredTools, allowStandalone)
        }
        if (strictOut.isNotEmpty()) {
            out += strictOut
            return
        }
        val repairedOut = ArrayList<ToolCall>()
        for (candidate in extractLenientJsonCandidates(text)) {
            parseJsonCandidate(candidate, repairedOut, declaredTools, allowStandalone)
        }
        out += repairedOut
    }

    private fun parseJsonCandidate(
        candidate: String,
        out: MutableList<ToolCall>,
        declaredTools: Set<String>,
        allowStandalone: Boolean,
    ) {
        val trimmed = candidate.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return
            handleToolObject(parsed, out, declaredTools, allowStandalone)
            return
        }
        if (trimmed.startsWith("[")) {
            val array = runCatching { JSONArray(trimmed) }.getOrNull() ?: return
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                handleToolObject(item, out, declaredTools, allowStandalone = true)
            }
        }
    }

    private fun isStrictJson(text: String): Boolean = if (text.startsWith("{")) {
        runCatching { JSONObject(text) }.isSuccess
    } else if (text.startsWith("[")) {
        runCatching { JSONArray(text) }.isSuccess
    } else {
        false
    }

    /** Lenient fallback candidate extraction; returns already-repaired RFC-8259 JSON text. */
    private fun extractLenientJsonCandidates(raw: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '{' && ch != '[') {
                i++
                continue
            }
            val parser = LenientToolJson.Parser(raw, i)
            val repaired = parser.parseRoot()
            if (repaired != null && parser.endExclusive > i && isStrictJson(repaired)) {
                out += repaired
                i = parser.endExclusive
            } else {
                i++
            }
        }
        return out
    }

    private fun handleToolObject(
        obj: JSONObject,
        out: MutableList<ToolCall>,
        declaredTools: Set<String>,
        allowStandalone: Boolean,
    ): Boolean {
        val calls = obj.optJSONArray("tool_calls")
        if (calls != null) {
            for (i in 0 until calls.length()) {
                calls.optJSONObject(i)?.let { addCall(it, out, declaredTools) }
            }
            return true
        }
        val singular = obj.opt("tool_call") ?: obj.opt("function_call")
        when (singular) {
            is JSONObject -> {
                addCall(singular, out, declaredTools)
                return true
            }
            is JSONArray -> {
                for (i in 0 until singular.length()) {
                    singular.optJSONObject(i)?.let { addCall(it, out, declaredTools) }
                }
                return true
            }
            is String -> {
                parseToolJson(singular, out, declaredTools, allowStandalone = true)
                return true
            }
        }
        if (!allowStandalone) return false
        val name = (obj.optJSONObject("function")?.optString("name") ?: obj.optString("name")).trim()
        if (name.isEmpty()) return false
        val looksLikeCall = obj.has("function") || obj.has("arguments") || obj.has("parameters")
        if (!looksLikeCall) return false
        if (declaredTools.isNotEmpty() && name !in declaredTools) return false
        return addCall(obj, out, declaredTools)
    }

    /** Walks top-level balanced JSON objects/arrays, respecting strings and escapes. */
    private fun extractJsonCandidates(raw: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch != '{' && ch != '[') {
                i++
                continue
            }
            val end = findBalancedEnd(raw, i)
            if (end < 0) {
                i++
                continue
            }
            val candidate = raw.substring(i, end + 1)
            val valid = runCatching { JSONObject(candidate) }.isSuccess ||
                runCatching { JSONArray(candidate) }.isSuccess
            if (valid) {
                out += candidate
                i = end + 1
            } else {
                i++
            }
        }
        return out
    }

    private fun findBalancedEnd(text: String, start: Int): Int {
        val stack = ArrayDeque<Char>()
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val ch = text[index]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> stack.addLast('}')
                '[' -> stack.addLast(']')
                '}', ']' -> {
                    if (stack.isEmpty() || stack.last() != ch) return -1
                    stack.removeLast()
                    if (stack.isEmpty()) return index
                }
            }
        }
        return -1
    }

    private fun addCall(
        obj: JSONObject,
        out: MutableList<ToolCall>,
        declaredTools: Set<String>,
    ): Boolean {
        val fn = obj.optJSONObject("function")
        val name = (fn?.optString("name") ?: obj.optString("name")).trim()
        if (name.isEmpty()) return false
        if (declaredTools.isNotEmpty() && name !in declaredTools) return false
        val rawArgs = fn?.opt("arguments") ?: obj.opt("arguments") ?: obj.opt("parameters")
        val args = stringifyArguments(rawArgs)
        val id = obj.optString("id").ifBlank {
            val safe = name.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24)
            "call_${out.size}_${safe.ifBlank { "tool" }}"
        }
        out += ToolCall(id = id, name = name, arguments = args, type = obj.optString("type").ifBlank { "function" })
        return true
    }

    /** Extracts declared tool function names from an OpenAI `tools` JSON array. */
    fun declaredToolNames(toolsJson: String?): Set<String> {
        if (toolsJson.isNullOrBlank()) return emptySet()
        val arr = runCatching { JSONArray(toolsJson) }.getOrNull() ?: return emptySet()
        val names = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val tool = arr.optJSONObject(i) ?: continue
            val fn = tool.optJSONObject("function") ?: tool
            val name = fn.optString("name").trim()
            if (name.isNotEmpty()) names += name
        }
        return names
    }

    private data class ThinkTag(val text: String, val open: Boolean)

    private val THINK_TAGS = listOf(
        ThinkTag("<think>", true),
        ThinkTag("<thinking>", true),
        ThinkTag("</think>", false),
        ThinkTag("</thinking>", false),
    )

    private fun matchThinkTagAt(text: String, index: Int): ThinkTag? =
        THINK_TAGS.firstOrNull { tag ->
            index + tag.text.length <= text.length &&
                text.regionMatches(index, tag.text, 0, tag.text.length, ignoreCase = true)
        }

    private fun findNextThinkTag(text: String): Pair<Int, ThinkTag>? {
        var bestIndex = Int.MAX_VALUE
        var bestTag: ThinkTag? = null
        for (tag in THINK_TAGS) {
            val index = text.indexOf(tag.text, ignoreCase = true)
            if (index < 0) continue
            if (index < bestIndex || (index == bestIndex && tag.text.length > (bestTag?.text?.length ?: 0))) {
                bestIndex = index
                bestTag = tag
            }
        }
        val tag = bestTag ?: return null
        return bestIndex to tag
    }

    private fun partialTagSuffixLength(text: String): Int {
        var best = 0
        for (tag in THINK_TAGS) {
            val max = minOf(tag.text.length - 1, text.length)
            for (len in max downTo 1) {
                if (text.regionMatches(text.length - len, tag.text, 0, len, ignoreCase = true)) {
                    if (len > best) best = len
                    break
                }
            }
        }
        return best
    }

    /**
     * Separates think-tag blocks from visible output. Handles both <think> and
     * <thinking> spellings, implicit leading closing tags, unclosed reasoning and multiple blocks.
     */
    fun splitThinking(text: String, separateReasoning: Boolean = true): ThinkingSplit {
        if (text.isEmpty()) return ThinkingSplit("", "")
        var firstOpen = Int.MAX_VALUE
        var firstClose = Int.MAX_VALUE
        for (tag in THINK_TAGS) {
            val index = text.indexOf(tag.text, ignoreCase = true)
            if (index < 0) continue
            if (tag.open) {
                if (index < firstOpen) firstOpen = index
            } else if (index < firstClose) {
                firstClose = index
            }
        }
        if (firstOpen == Int.MAX_VALUE && firstClose == Int.MAX_VALUE) {
            return ThinkingSplit("", text)
        }
        var inThinking = firstClose != Int.MAX_VALUE &&
            (firstOpen == Int.MAX_VALUE || firstClose < firstOpen)
        val content = StringBuilder()
        val reasoningBlocks = ArrayList<String>()
        val reasoning = StringBuilder()
        fun flushReasoning() {
            val block = reasoning.toString().trim()
            if (block.isNotEmpty()) reasoningBlocks += block
            reasoning.setLength(0)
        }
        var index = 0
        var sawTag = false
        while (index < text.length) {
            val tag = matchThinkTagAt(text, index)
            if (tag != null) {
                sawTag = true
                if (tag.open) {
                    inThinking = true
                } else if (inThinking) {
                    flushReasoning()
                    inThinking = false
                }
                index += tag.text.length
                continue
            }
            if (inThinking) reasoning.append(text[index]) else content.append(text[index])
            index++
        }
        if (inThinking) flushReasoning()
        val cleanContent = if (sawTag) content.toString().trim() else text
        val reasoningText = if (separateReasoning) reasoningBlocks.joinToString("\n\n") else ""
        return ThinkingSplit(reasoningText, cleanContent)
    }

    /**
     * Incremental splitter for SSE generation. Tags split across chunks are buffered; the
     * returned parts preserve an explicit order of reasoning_content and content deltas.
     */
    class ThinkingStreamSplitter(private val separateReasoning: Boolean) {
        private val pending = StringBuilder()
        private var inThinking = false
        private var trimContentStart = false
        private var trimReasoningStart = false
        private var sawTag = false
        private var emittedContent = false

        fun feed(chunk: String): List<StreamTextPart> {
            if (chunk.isEmpty()) return emptyList()
            pending.append(chunk)
            return drain(final = false)
        }

        fun finish(): List<StreamTextPart> {
            val out = drain(final = true)
            pending.setLength(0)
            return out
        }

        private fun drain(final: Boolean): List<StreamTextPart> {
            val out = ArrayList<StreamTextPart>()
            while (true) {
                val text = pending.toString()
                if (text.isEmpty()) break
                val found = findNextThinkTag(text)
                if (found != null) {
                    val (index, tag) = found
                    if (index > 0) {
                        val prefix = text.substring(0, index)
                        val implicitLeading = !sawTag && !tag.open && !emittedContent
                        when {
                            implicitLeading -> {
                                // Qwen-style output may omit the opening tag and start directly
                                // with reasoning followed by a closing tag.
                                trimReasoningStart = true
                                emitReasoning(prefix, out)
                            }
                            !sawTag && tag.open && prefix.isBlank() -> {
                                // Ignore leading whitespace before the first  tag.
                            }
                            else -> emit(prefix, out)
                        }
                    }
                    sawTag = true
                    pending.delete(0, index + tag.text.length)
                    if (tag.open) {
                        inThinking = true
                        trimReasoningStart = true
                    } else {
                        inThinking = false
                        trimContentStart = true
                    }
                    continue
                }
                if (final) {
                    emit(text, out)
                    pending.setLength(0)
                    break
                }
                val keep = partialTagSuffixLength(text)
                // While at the start of an untagged response, keep leading text together with a
                // partial tag suffix so an implicit leading `reasoning` block split across chunks
                // is still recognised as reasoning instead of leaking into content.
                if (keep > 0 && !sawTag && !inThinking && !emittedContent) break
                val safeLength = text.length - keep
                if (safeLength > 0) {
                    emit(text.substring(0, safeLength), out)
                    pending.delete(0, safeLength)
                }
                break
            }
            return out
        }

        private fun emit(raw: String, out: MutableList<StreamTextPart>) {
            if (raw.isEmpty()) return
            if (inThinking) {
                emitReasoning(raw, out)
            } else {
                var value = raw
                if (trimContentStart) {
                    value = value.trimStart()
                    if (value.isNotEmpty()) trimContentStart = false
                }
                if (value.isNotEmpty()) {
                    emittedContent = true
                    out += StreamTextPart(value, reasoning = false)
                }
            }
        }

        private fun emitReasoning(raw: String, out: MutableList<StreamTextPart>) {
            if (raw.isEmpty() || !separateReasoning) return
            var value = raw
            if (trimReasoningStart) {
                value = value.trimStart()
                if (value.isNotEmpty()) trimReasoningStart = false
            }
            if (value.isNotEmpty()) out += StreamTextPart(value, reasoning = true)
        }
    }

    fun route(
        request: GenerationRequest,
        generatedText: String,
        hitTokenLimit: Boolean = false,
        onParseFailure: ((reason: String, raw: String) -> Unit)? = null,
    ): RoutedCompletion {
        val split = splitThinking(
            generatedText,
            separateReasoning = request.enableThinking != false,
        )
        val hasTools = !request.toolsJson.isNullOrBlank()
        val declared = if (hasTools) declaredToolNames(request.toolsJson) else emptySet()
        val calls = if (hasTools) parseToolCalls(split.content, declared) else emptyList()
        if (calls.isNotEmpty()) {
            detectRecoveredToolCall(split.content, declared)?.let { (reason, raw) ->
                onParseFailure?.invoke(reason, raw)
            }
            return RoutedCompletion(
                content = "",
                toolCalls = calls,
                finishReason = "tool_calls",
                reasoningContent = split.reasoningContent,
            )
        }
        var content = split.content
        if (hasTools && looksLikeMalformedToolCall(content)) {
            val rawBlock = toolCallRawRegion(content)
            val reason = malformedToolCallReason(rawBlock, declared)
            onParseFailure?.invoke(reason, rawBlock)
            // Never return the raw tool-call body as visible assistant content.
            content = stripMalformedToolCallMarkup(content).trim()
        }
        return RoutedCompletion(
            content = content,
            toolCalls = emptyList(),
            finishReason = if (hitTokenLimit) "length" else "stop",
            reasoningContent = split.reasoningContent,
        )
    }

    /** Detects a truncated Gemma block that still produced one or more recovered calls. */
    private fun detectRecoveredToolCall(text: String, declared: Set<String>): Pair<String, String>? {
        val callStart = text.indexOf("call:").takeIf { it >= 0 } ?: return null
        val raw = text.substring(
            listOf("<|tool_call>", "<tool_call>").map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()
                ?: callStart,
        ).trim()
        val body = text.substring(callStart)
            .substringBefore("<tool_call|>")
            .substringBefore("<|tool_call|>")
            .substringBefore("</tool_call>")
            .trim()
        val parsed = GemmaToolCallParser.parseStrict(body, declared)
        if (parsed.calls.isNotEmpty() && (parsed.recovered || !parsed.complete)) {
            return (parsed.failureReason ?: "Recovered truncated tool call arguments") to raw
        }
        return null
    }

    private fun looksLikeMalformedToolCall(text: String): Boolean {
        if (text.contains("<|tool_call>") || text.contains("<tool_call>") ||
            text.contains("<tool_call|>") || text.contains("<|tool_call|>") ||
            text.contains("</tool_call>")
        ) {
            return true
        }
        return false
    }

    private fun toolCallRawRegion(text: String): String {
        val starts = listOf("<|tool_call>", "<tool_call>")
            .map { text.indexOf(it) }
            .filter { it >= 0 }
        val start = starts.minOrNull() ?: return text.trim()
        return text.substring(start).trim()
    }

    private fun malformedToolCallReason(raw: String, declaredTools: Set<String>): String {
        val trimmed = raw.trim()
        val body = trimmed
            .removePrefix("<|tool_call>")
            .removePrefix("<tool_call>")
            .substringBefore("<tool_call|>")
            .substringBefore("<|tool_call|>")
            .substringBefore("</tool_call>")
            .trim()
        if (body.startsWith("call:")) {
            val result = GemmaToolCallParser.parseStrict(body, declaredTools)
            result.failureReason?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return "Malformed or incomplete tool call"
    }

    private fun stripMalformedToolCallMarkup(text: String): String {
        val closed = Regex(
            "(?is)(?:<\\|tool_call>|<tool_call>).*?(?:<tool_call\\|>|<\\|tool_call\\|>|</tool_call>)",
        )
        var out = closed.replace(text, "")
        val marker = listOf("<|tool_call>", "<tool_call>")
            .map { out.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull()
        if (marker != null) out = out.substring(0, marker)
        // Also drop a standalone Gemma `call:name{...}` prefix that had no wrapper tags.
        val trimmed = out.trim()
        if (trimmed.startsWith("call:") && trimmed.contains('{')) {
            out = ""
        }
        return out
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
        if (routed.reasoningContent.isNotBlank()) {
            message.put("reasoning_content", routed.reasoningContent)
        }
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

    fun reasoningChunkJson(
        id: String,
        created: Long,
        model: String,
        reasoning: String,
        first: Boolean,
    ): String {
        val delta = JSONObject()
        if (first) delta.put("role", "assistant")
        delta.put("reasoning_content", reasoning)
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
        var first = true
        if (routed.reasoningContent.isNotBlank()) {
            events += sseFrame(reasoningChunkJson(id, created, model, routed.reasoningContent, first))
            first = false
        }
        if (routed.toolCalls.isNotEmpty()) {
            events += sseFrame(toolChunkJson(id, created, model, routed.toolCalls, first))
        } else {
            events += sseFrame(contentChunkJson(id, created, model, routed.content, first))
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

/** Result of structurally parsing one Gemma native tool-call block. */
data class GemmaParseResult(
    val calls: List<ToolCall>,
    val complete: Boolean,
    val failureReason: String? = null,
    /** True when at least one call was recovered from a truncated/malformed block. */
    val recovered: Boolean = false,
)

/** Parses Gemma 4 native `call:name{key:<|"|>value<|"|>,...}` tool-call bodies into RFC-8259 JSON. */
object GemmaToolCallParser {
    private const val GEMMA_QUOTE = "<|\"|>"

    fun parse(text: String, declaredTools: Set<String> = emptySet()): List<ToolCall> =
        parseStrict(text, declaredTools).calls

    /**
     * Character-by-character state-machine parser. `<|"|> ... <|"|>` strings are tracked as one
     * atomic value so CSS/JS braces, colons, commas, double quotes, backslashes and newlines never
     * terminate the object early. [complete] is false when a brace, quote or wrapper is missing.
     */
    fun parseStrict(text: String, declaredTools: Set<String> = emptySet()): GemmaParseResult {
        val out = ArrayList<ToolCall>()
        var index = 0
        while (index < text.length && text[index].isWhitespace()) index++
        if (!text.startsWith("call:", index)) {
            return GemmaParseResult(emptyList(), false, "Missing call:<name> prefix")
        }
        var rejectedName: String? = null
        while (index < text.length) {
            while (index < text.length && (text[index].isWhitespace() || text[index] == ',' || text[index] == ';')) {
                index++
            }
            if (index >= text.length) break
            if (!text.startsWith("call:", index)) {
                return GemmaParseResult(
                    out,
                    false,
                    "Unexpected trailing text after tool call at char $index",
                )
            }
            index += "call:".length
            val nameStart = index
            while (index < text.length && isNameChar(text[index])) index++
            val name = text.substring(nameStart, index).trim()
            if (name.isEmpty()) {
                return GemmaParseResult(out, false, "Missing tool name after call:")
            }
            while (index < text.length && text[index].isWhitespace()) index++
            var wrapped = false
            if (index < text.length && text[index] == '(') {
                wrapped = true
                index++
                while (index < text.length && text[index].isWhitespace()) index++
            }
            if (index >= text.length ||
                (text[index] != '{' && text[index] != '[' && text[index] != '<')
            ) {
                return GemmaParseResult(out, false, "Missing arguments for $name")
            }
            val parser = ArgumentsParser(text, index)
            val result = parser.parseValueResult()
            var recovered = !result.complete
            val parsedValue: Any? = if (result.complete) {
                result.value
            } else {
                // Truncated/malformed Gemma calls still recover every complete key:value pair
                // the parser committed before the missing brace/quote. The partial object is
                // auto-closed below and serialized as strict RFC-8259 JSON.
                recoverableValue(result.value)
            }
            if (!result.complete && parsedValue == null) {
                return GemmaParseResult(
                    out,
                    false,
                    result.error ?: "Incomplete arguments for $name",
                )
            }
            index = parser.index
            if (wrapped) {
                while (index < text.length && text[index].isWhitespace()) index++
                if (index >= text.length || text[index] != ')') {
                    // Truncated wrapper: auto-close instead of discarding recovered arguments.
                    if (index >= text.length) {
                        recovered = true
                    } else {
                        return GemmaParseResult(
                            out,
                            false,
                            parsedValue?.let { "Recovered arguments for $name; missing closing parenthesis" }
                                ?: "Missing closing parenthesis for $name",
                        )
                    }
                } else {
                    index++
                }
            }
            if (declaredTools.isNotEmpty() && name !in declaredTools) {
                rejectedName = name
                if (recovered) break
                continue
            }
            val arguments = when (val args = parsedValue) {
                is JSONObject -> StrictJson.serialize(args)
                is JSONArray -> StrictJson.serialize(args)
                null -> "{}"
                else -> StrictJson.serialize(JSONObject().put("value", args))
            }
            val safe = name.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24)
            out += ToolCall(
                id = "call_${out.size}_${safe.ifBlank { "tool" }}",
                name = name,
                arguments = arguments,
            )
            if (recovered) {
                return GemmaParseResult(
                    calls = out,
                    complete = false,
                    failureReason = "Recovered truncated arguments for $name",
                    recovered = true,
                )
            }
        }
        if (out.isEmpty()) {
            val reason = if (rejectedName != null) {
                "Tool not declared: $rejectedName"
            } else {
                "No complete call:<name>{...} found"
            }
            return GemmaParseResult(emptyList(), complete = rejectedName == null, failureReason = reason)
        }
        return GemmaParseResult(out, complete = true)
    }

    private fun recoverableValue(value: Any?): Any? = when (value) {
        is JSONObject -> value.takeIf { it.length() > 0 }
        is JSONArray -> value.takeIf { it.length() > 0 }
        else -> null
    }

    private fun isNameChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.'
    private data class ValueResult(
        val value: Any?,
        val complete: Boolean,
        val error: String? = null,
    )

    private class ArgumentsParser(private val src: String, var index: Int) {
        fun parseValueResult(): ValueResult {
            skipWs()
            if (index >= src.length) return ValueResult(null, false, "Missing value at end of input")
            return when {
                src.startsWith(GEMMA_QUOTE, index) -> parseGemmaString()
                src[index] == '"' -> parseQuotedString()
                src[index] == '{' -> parseObject()
                src[index] == '[' -> parseArray()
                src.startsWith("true", index) && boundaryAfter(4) -> {
                    index += 4
                    ValueResult(true, true)
                }
                src.startsWith("false", index) && boundaryAfter(5) -> {
                    index += 5
                    ValueResult(false, true)
                }
                src.startsWith("null", index) && boundaryAfter(4) -> {
                    index += 4
                    ValueResult(null, true)
                }
                else -> parseBare()
            }
        }

        private fun boundaryAfter(length: Int): Boolean {
            val next = index + length
            return next >= src.length || !src[next].isLetterOrDigit()
        }

        /** Reads a Gemma string char-by-char until the matching `<|"|>` delimiter. */
        private fun parseGemmaString(): ValueResult {
            index += GEMMA_QUOTE.length
            val out = StringBuilder()
            while (index < src.length) {
                if (src.startsWith(GEMMA_QUOTE, index)) {
                    index += GEMMA_QUOTE.length
                    return ValueResult(out.toString(), true)
                }
                out.append(src[index])
                index++
            }
            return ValueResult(out.toString(), false, "Unterminated Gemma string literal")
        }

        private fun parseQuotedString(): ValueResult {
            index++
            val out = StringBuilder()
            var escaped = false
            while (index < src.length) {
                val ch = src[index++]
                if (escaped) {
                    when (ch) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'u' -> {
                            if (index + 4 <= src.length) {
                                val hex = src.substring(index, index + 4)
                                val code = hex.toIntOrNull(16)
                                if (code != null) {
                                    out.append(code.toChar())
                                    index += 4
                                } else {
                                    out.append('u')
                                }
                            } else {
                                out.append('u')
                            }
                        }
                        else -> out.append(ch)
                    }
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    return ValueResult(out.toString(), true)
                } else {
                    out.append(ch)
                }
            }
            return ValueResult(out.toString(), false, "Unterminated quoted string literal")
        }

        private fun parseObject(): ValueResult {
            val obj = JSONObject()
            index++ // consume '{'
            skipWs()
            if (index >= src.length) return ValueResult(obj, false, "Unterminated object literal")
            if (src[index] == '}') {
                index++
                return ValueResult(obj, true)
            }
            while (index < src.length) {
                skipWs()
                if (index >= src.length) return ValueResult(obj, false, "Unterminated object literal")
                if (src[index] == '}') {
                    index++
                    return ValueResult(obj, true)
                }
                val keyResult = parseKey()
                if (!keyResult.complete) return ValueResult(obj, false, keyResult.error)
                val key = keyResult.value as? String ?: ""
                skipWs()
                if (index >= src.length) return ValueResult(obj, false, "Missing ':' after key $key")
                if (src[index] != ':') return ValueResult(obj, false, "Expected ':' after key $key")
                index++
                val valueResult = parseValueResult()
                if (!valueResult.complete) {
                    return ValueResult(obj, false, valueResult.error ?: "Incomplete value for $key")
                }
                if (key.isNotEmpty()) obj.put(key, valueResult.value ?: JSONObject.NULL)
                skipWs()
                if (index >= src.length) return ValueResult(obj, false, "Unterminated object literal")
                val ch = src[index]
                if (ch == ',' || ch == ';') {
                    index++
                    continue
                }
                if (ch == '}') {
                    index++
                    return ValueResult(obj, true)
                }
                return ValueResult(obj, false, "Expected ',' or '}' after value for $key")
            }
            return ValueResult(obj, false, "Unterminated object literal")
        }

        private fun parseKey(): ValueResult {
            skipWs()
            if (index >= src.length) return ValueResult(null, false, "Missing object key")
            return when {
                src.startsWith(GEMMA_QUOTE, index) -> parseGemmaString()
                src[index] == '"' -> parseQuotedString()
                else -> {
                    val start = index
                    while (index < src.length && src[index] != ':' && src[index] != '}' &&
                        src[index] != ',' && src[index] != ';'
                    ) {
                        index++
                    }
                    val key = src.substring(start, index).trim()
                    if (key.isEmpty()) {
                        ValueResult(null, false, "Empty object key at char $start")
                    } else {
                        ValueResult(key, true)
                    }
                }
            }
        }

        private fun parseArray(): ValueResult {
            val arr = JSONArray()
            index++ // consume '['
            skipWs()
            if (index >= src.length) return ValueResult(arr, false, "Unterminated array literal")
            if (src[index] == ']') {
                index++
                return ValueResult(arr, true)
            }
            while (index < src.length) {
                skipWs()
                if (index >= src.length) return ValueResult(arr, false, "Unterminated array literal")
                if (src[index] == ']') {
                    index++
                    return ValueResult(arr, true)
                }
                val item = parseValueResult()
                if (!item.complete) return ValueResult(arr, false, item.error)
                arr.put(item.value ?: JSONObject.NULL)
                skipWs()
                if (index >= src.length) return ValueResult(arr, false, "Unterminated array literal")
                val ch = src[index]
                if (ch == ',' || ch == ';') {
                    index++
                    continue
                }
                if (ch == ']') {
                    index++
                    return ValueResult(arr, true)
                }
                return ValueResult(arr, false, "Expected ',' or ']' in array")
            }
            return ValueResult(arr, false, "Unterminated array literal")
        }

        private fun parseBare(): ValueResult {
            val start = index
            while (index < src.length) {
                val ch = src[index]
                if (ch == ',' || ch == '}' || ch == ']' || ch.isWhitespace()) break
                index++
            }
            val raw = src.substring(start, index).trim()
            if (raw.isEmpty()) return ValueResult("", true)
            raw.toLongOrNull()?.let { return ValueResult(it, true) }
            raw.toDoubleOrNull()?.let { return ValueResult(it, true) }
            val value: Any? = when (raw.lowercase()) {
                "true" -> true
                "false" -> false
                "null" -> null
                else -> raw
            }
            return ValueResult(value, true)
        }

        private fun skipWs() {
            while (index < src.length && src[index].isWhitespace()) index++
        }
    }
}

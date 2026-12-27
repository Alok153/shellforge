package com.termfold.app.chat

import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil

/**
 * Pure context-window planning for Chat's rolling auto-compaction. All token counts are
 * conservative character-based estimates (roughly 4 characters per token) so they work for every
 * OpenAI-compatible backend, including local models whose exact tokenizer is not loaded here.
 */
object ChatContextBudget {
    const val COMPACT_TRIGGER = 0.75
    const val RECENT_BUDGET_SHARE = 0.25
    const val DEFAULT_CLOUD_CONTEXT = 32_768
    const val DEFAULT_LOCAL_CONTEXT = 4_096
    const val SUMMARY_SYSTEM_PROMPT = "You maintain a compact, factual memory of a long chat. " +
        "Preserve exact names, constraints, code/file state and next steps. Reply only with the summary."

    fun estimateTokens(text: String): Int {
        if (text.isBlank()) return 0
        return ceil(text.length / 4.0).toInt().coerceAtLeast(1)
    }

    fun estimateTokens(messages: List<ChatApiMessage>): Int =
        messages.sumOf { estimateTokens(it.text) + if (it.images.isNotEmpty()) 256 else 0 }

    /** Input tokens left for prompt/history after reserving the reply budget. */
    fun usableInputTokens(backendContext: Int, maxOutputTokens: Int): Int {
        val ctx = backendContext.coerceAtLeast(512)
        val reserve = maxOutputTokens.coerceIn(256, (ctx / 2).coerceAtLeast(256))
        return (ctx - reserve).coerceAtLeast(ctx / 2).coerceAtLeast(256)
    }

    /**
     * Dynamic default output budget: small local windows get `min(4096, max(512, ctx / 3))`
     * so a long history still fits; windows >= 16k open up to 16384 tokens.
     */
    fun defaultMaxOutputTokens(backendContext: Int): Int {
        val ctx = backendContext.coerceAtLeast(512)
        return if (ctx >= 16_384) {
            minOf(16_384, maxOf(4_096, ctx / 3))
        } else {
            minOf(4_096, maxOf(512, ctx / 3))
        }
    }

    fun backendContext(isLocal: Boolean, localContext: Int, modelId: String): Int {
        if (isLocal) return localContext.takeIf { it > 0 } ?: DEFAULT_LOCAL_CONTEXT
        val lower = modelId.lowercase(Locale.US)
        return when {
            lower.contains("gemini") -> 1_000_000
            lower.contains("claude") -> 200_000
            lower.contains("gpt-4.1") || lower.contains("gpt-4o") || lower.contains("o3") ||
                lower.contains("o4") -> 128_000
            lower.contains("deepseek") -> 64_000
            lower.contains("qwen") || lower.contains("llama") -> 32_768
            else -> DEFAULT_CLOUD_CONTEXT
        }
    }

    /** True when the estimated next request exceeds 75% of the usable input window. */
    fun shouldCompact(
        estimatedInputTokens: Int,
        backendContext: Int,
        maxOutputTokens: Int,
        threshold: Double = COMPACT_TRIGGER,
    ): Boolean {
        if (backendContext <= 0) return false
        val usable = usableInputTokens(backendContext, maxOutputTokens)
        return estimatedInputTokens > (usable * threshold).toInt()
    }

    fun formatCount(tokens: Int): String = when {
        tokens >= 1_000_000 -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
        tokens >= 10_000 -> String.format(Locale.US, "%.0fk", tokens / 1000.0)
        tokens >= 1000 -> String.format(Locale.US, "%.1fk", tokens / 1000.0)
        else -> tokens.toString()
    }

    fun formatMeter(usedTokens: Int, backendContext: Int, auto: Boolean = true): String =
        "${formatCount(usedTokens)} / ${formatCount(backendContext)} · ${if (auto) "Auto" else "Manual"}"
}

data class ChatHistoryMessage(
    val id: String,
    val role: String,
    val content: String,
    val imagesJson: String = "[]",
)

data class CompactionPlan(
    val shouldCompact: Boolean,
    val estimatedTokens: Int,
    val usableTokens: Int,
    /** Older messages that should be folded into the structured summary. */
    val toSummarize: List<ChatHistoryMessage>,
    /** Recent verbatim messages that stay in the request tail. */
    val tail: List<ChatHistoryMessage>,
)

object ChatCompactionPlanner {
    private fun messageText(message: ChatHistoryMessage): String =
        if (message.role == "user" && message.imagesJson.trim() !in listOf("", "[]")) {
            message.content + "\n[image]"
        } else message.content

    fun plan(
        history: List<ChatHistoryMessage>,
        systemPrompt: String,
        existingSummary: String,
        pendingUserText: String,
        backendContext: Int,
        maxOutputTokens: Int,
        recentTurns: Int = 6,
        force: Boolean = false,
    ): CompactionPlan {
        val usable = ChatContextBudget.usableInputTokens(backendContext, maxOutputTokens)
        val summaryTokens = ChatContextBudget.estimateTokens(existingSummary)
        val systemTokens = ChatContextBudget.estimateTokens(systemPrompt) + summaryTokens +
            ChatContextBudget.estimateTokens(pendingUserText)
        val total = systemTokens + history.sumOf { ChatContextBudget.estimateTokens(messageText(it)) }
        val should = force || ChatContextBudget.shouldCompact(total, backendContext, maxOutputTokens)
        if (!should) {
            return CompactionPlan(false, total, usable, emptyList(), history)
        }
        // Keep roughly the last 4-6 turns, but never more than ~25% of the usable budget.
        val tailBudget = maxOf(256, (usable * ChatContextBudget.RECENT_BUDGET_SHARE).toInt())
        val keep = ArrayList<ChatHistoryMessage>()
        var used = 0
        var turns = 0
        for (i in history.indices.reversed()) {
            // Stop cleanly at a turn boundary once enough recent turns are kept verbatim.
            if (keep.isNotEmpty() && turns >= recentTurns) break
            val msg = history[i]
            val tokens = ChatContextBudget.estimateTokens(messageText(msg))
            val isTurnStart = msg.role == "user"
            if (keep.isNotEmpty() && used + tokens > tailBudget) break
            if (used + tokens > tailBudget && keep.isEmpty()) {
                // Even the latest turn is huge; still keep its tail verbatim if at all possible.
                keep.add(msg)
                used += tokens
                break
            }
            keep.add(msg)
            used += tokens
            if (isTurnStart) turns++
        }
        keep.reverse()
        val split = (history.size - keep.size).coerceAtLeast(0)
        return CompactionPlan(
            shouldCompact = true,
            estimatedTokens = total,
            usableTokens = usable,
            toSummarize = history.take(split),
            tail = history.drop(split),
        )
    }

    /** Estimated tokens for the assembled `[System + Summary + Tail + pending user]` request. */
    fun estimateRequestTokens(
        systemPrompt: String,
        summary: String,
        history: List<ChatHistoryMessage>,
        pendingUserText: String = "",
    ): Int {
        val base = ChatContextBudget.estimateTokens(systemPrompt) +
            ChatContextBudget.estimateTokens(summary) +
            ChatContextBudget.estimateTokens(pendingUserText)
        return base + history.sumOf { msg ->
            ChatContextBudget.estimateTokens(messageText(msg)) +
                if (msg.role == "user" && msg.imagesJson.trim() !in listOf("", "[]")) 256 else 0
        }
    }

    /** Tighter pass used once when a provider rejects a request for overflowing n_ctx. */
    fun tighterPlan(plan: CompactionPlan, history: List<ChatHistoryMessage>): CompactionPlan {
        val keep = history.takeLast(2)
        return plan.copy(
            shouldCompact = true,
            toSummarize = history.dropLast(keep.size),
            tail = keep,
        )
    }
}

object ChatCompaction {
    /** Structured summary template required for the silent Compaction Pass. */
    val STRUCTURED_HEADINGS = listOf(
        "Goal / Task",
        "Key Decisions & Constraints",
        "Code / File State",
        "Completed Work",
        "Open Next Steps",
    )

    fun compactionMessages(
        systemPrompt: String,
        existingSummary: String,
        messages: List<ChatHistoryMessage>,
    ): List<ChatApiMessage> {
        val transcript = buildString {
            if (existingSummary.isNotBlank()) {
                append("Existing summary:\n").append(existingSummary.trim()).append("\n\n")
            }
            append("Conversation to fold into the summary:\n")
            messages.forEach { msg ->
                append(msg.role.uppercase(Locale.US)).append(": ")
                append(msg.content.trim()).append('\n')
                if (msg.role == "user" && msg.imagesJson.trim() !in listOf("", "[]")) {
                    append("[user attached image]\n")
                }
            }
        }
        val instruction = buildString {
            append("Update the running conversation summary using the transcript. Keep it concise and factual.\n")
            append("Use exactly these sections as Markdown headings:\n")
            STRUCTURED_HEADINGS.forEach { append("## ").append(it).append('\n') }
            append("Preserve file paths, code APIs, decisions, constraints and unfinished work.")
        }
        val out = ArrayList<ChatApiMessage>()
        if (systemPrompt.isNotBlank()) out += ChatApiMessage("system", systemPrompt.trim())
        out += ChatApiMessage("system", ChatContextBudget.SUMMARY_SYSTEM_PROMPT)
        out += ChatApiMessage("user", transcript + "\n\n" + instruction)
        return out
    }

    /** Cleans model output into the structured summary; fills missing headings deterministically. */
    fun normalizeSummary(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        val lower = text.lowercase(Locale.US)
        return if (STRUCTURED_HEADINGS.all { headingContains(lower, it) }) {
            text
        } else {
            buildString {
                STRUCTURED_HEADINGS.forEachIndexed { index, heading ->
                    if (index == 0) append("## $heading\n").append(text).append("\n\n")
                    else append("## $heading\n- (see summary above)\n\n")
                }
            }.trim()
        }
    }

    private fun headingContains(lowerText: String, heading: String): Boolean {
        val normalized = heading.lowercase(Locale.US)
        return lowerText.contains("## $normalized") || lowerText.contains("**$normalized**") ||
            lowerText.contains("$normalized:")
    }

    /**
     * Deterministic fallback used when the summary model call fails or is too large: extract
     * compact chunks per section rather than ever losing older context silently.
     */
    fun extractiveSummary(previousSummary: String, messages: List<ChatHistoryMessage>): String {
        val userLines = messages.filter { it.role == "user" }
            .mapNotNull { it.content.trim().lineSequence().firstOrNull { line -> line.isNotBlank() } }
        val assistantLines = messages.filter { it.role == "assistant" && it.content.isNotBlank() }
        val lastAssistant = messages.lastOrNull { it.role == "assistant" && it.content.isNotBlank() }
            ?.content?.trim()
        val codeFiles = Regex("""(?:^|[\s`/])([\w.-]+\.(?:kt|kts|java|py|js|ts|tsx|jsx|html|css|json|xml|md|sh|gradle))""")
            .findAll(messages.joinToString("\n") { it.content })
            .map { it.groupValues[1] }
            .distinct()
            .take(16)
            .toList()
        val goal = userLines.firstOrNull()?.take(240).orEmpty().ifBlank { "(not stated)" }
        val latest = userLines.lastOrNull()?.take(240).orEmpty().ifBlank { "(none)" }
        return buildString {
            append("## Goal / Task\n").append(goal).append('\n')
            append("\n## Key Decisions & Constraints\n")
            if (previousSummary.isNotBlank()) {
                previousSummary.trim().lineSequence()
                    .filter { it.isNotBlank() }
                    .take(12)
                    .forEach { append("- ").append(it.trim().take(200)).append('\n') }
            } else {
                append("- Preserve the conversation's stated constraints.\n")
            }
            append("\n## Code / File State\n")
            if (codeFiles.isEmpty()) append("- No specific files referenced.\n")
            else codeFiles.forEach { append("- ").append(it).append('\n') }
            append("\n## Completed Work\n")
            if (assistantLines.isEmpty()) append("- No assistant replies in summarized range.\n")
            else {
                append("- ").append(assistantLines.size).append(" assistant replies summarized.\n")
                lastAssistant?.takeLast(500)?.let { append("- Latest reply excerpt: ").append(it).append('\n') }
            }
            append("\n## Open Next Steps\n- ").append(latest).append('\n')
        }
    }

    /** Builds `[System + Summary + Tail]` preserving role order and image attachments. */
    fun buildRequestMessages(
        systemPrompt: String,
        summary: String,
        tail: List<ChatHistoryMessage>,
        includeHistory: Boolean = true,
    ): List<ChatApiMessage> {
        val out = ArrayList<ChatApiMessage>()
        if (systemPrompt.isNotBlank()) out += ChatApiMessage("system", systemPrompt.trim())
        if (includeHistory && summary.isNotBlank()) {
            out += ChatApiMessage(
                "system",
                "Summary of earlier conversation (the full transcript remains stored in the app):\n" +
                    summary.trim(),
            )
        }
        val source = if (includeHistory) tail else tail.takeLast(1)
        source.forEach { msg ->
            val role = if (msg.role == "user") "user" else "assistant"
            val images = if (role == "user") parseImages(msg.imagesJson) else emptyList()
            if (msg.content.isNotBlank() || images.isNotEmpty()) {
                out += ChatApiMessage(role, msg.content, images)
            }
        }
        return out
    }

    fun parseImages(json: String): List<String> = runCatching {
        val array = org.json.JSONArray(json)
        (0 until array.length()).mapNotNull { i -> array.optString(i).takeIf { it.isNotBlank() } }
    }.getOrDefault(emptyList())

    fun summaryForRequest(threadSummary: String, fallback: String): String =
        threadSummary.takeIf { it.isNotBlank() } ?: fallback

    /**
     * Messages that still need to be sent verbatim after a compacted range. Returns all history
     * if no compaction pointer is stored; never deletes/edits the Room transcript.
     */
    fun uncompactedAfter(
        history: List<ChatHistoryMessage>,
        compactedUpToMessageId: String?,
    ): List<ChatHistoryMessage> {
        if (compactedUpToMessageId.isNullOrBlank()) return history
        val index = history.indexOfLast { it.id == compactedUpToMessageId }
        return if (index >= 0) history.drop(index + 1) else history
    }

    fun shouldAutoContinue(finishReason: String?, enabled: Boolean, hopsUsed: Int, maxHops: Int = 3): Boolean =
        enabled && finishReason.equals("length", ignoreCase = true) && hopsUsed < maxHops

    fun continuationMessages(base: List<ChatApiMessage>, assistantSoFar: String): List<ChatApiMessage> =
        base + ChatApiMessage("assistant", assistantSoFar) +
            ChatApiMessage("user", "Continue exactly where you left off. Do not repeat earlier text.")
}

/** Error classification for auto-failover and context-overflow recovery. */
object ChatErrorClassifier {
    fun isFailoverStatus(code: Int?): Boolean =
        code in setOf(429, 402, 502, 503, 504)

    fun isContextOverflow(statusCode: Int?, message: String): Boolean {
        val lower = message.lowercase(Locale.US)
        val overflowText = lower.contains("context") || lower.contains("n_ctx") ||
            lower.contains("token limit") || lower.contains("too many tokens") ||
            lower.contains("maximum context") || lower.contains("exceeds") ||
            lower.contains("prompt is too long") || lower.contains("input is too long")
        // Auth/permission/rate-limit errors are never context-length failures. Local engines
        // wrap backend n_ctx errors in a 500, so 5xx is allowed when the text clearly says so.
        val statusAllows = statusCode == null || statusCode in setOf(400, 413, 422, 500, 502, 503, 504)
        return overflowText && statusAllows
    }
}

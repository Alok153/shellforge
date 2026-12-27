package com.termfold.app.llm

import kotlin.math.roundToInt

/** Prompt KV-cache accounting for one llama.cpp turn. */
data class PromptKvCachePlan(
    /** Tokens whose KV state is reused from the previous turn's longest common token prefix. */
    val cachedTokens: Int,
    /** Prompt tokens actually evaluated/prefilled this turn. */
    val prefilledTokens: Int,
    /** Total prompt tokens for this turn. */
    val promptTokens: Int,
    /** Longest common prefix length in characters. */
    val commonPrefixChars: Int = 0,
)

/**
 * Tracks prompt KV-cache reuse between consecutive llama.cpp turns.
 *
 * The native bridge already tokenizes both prompts, finds the longest common token prefix, trims
 * the suffix with `llama_memory_seq_rm`, and prefills only the remaining delta. This pure helper
 * mirrors that plan on the Kotlin side so `/health` and the in-app diagnostics can report how
 * many prompt tokens were cached versus prefilled. At least one prompt token is always evaluated
 * (the final token) to produce logits, matching the native bridge.
 */
object PromptKvCache {

    fun longestCommonPrefixLength(previous: String?, current: String): Int {
        if (previous.isNullOrEmpty() || current.isEmpty()) return 0
        val limit = minOf(previous.length, current.length)
        var index = 0
        while (index < limit && previous[index] == current[index]) index++
        return index
    }

    /** Rough token estimate used only when the native prompt-token count is unavailable. */
    fun estimateTokens(text: String): Int =
        if (text.isBlank()) 0 else ((text.length + 3) / 4).coerceAtLeast(1)

    fun plan(
        previousPrompt: String?,
        currentPrompt: String,
        previousPromptTokens: Int,
        currentPromptTokens: Int,
    ): PromptKvCachePlan {
        val promptTokens = if (currentPromptTokens > 0) {
            currentPromptTokens
        } else {
            if (currentPrompt.isNotEmpty()) estimateTokens(currentPrompt) else 0
        }
        if (previousPrompt.isNullOrEmpty() || previousPromptTokens <= 0 || promptTokens <= 1) {
            return PromptKvCachePlan(0, promptTokens, promptTokens, 0)
        }
        val lcpChars = longestCommonPrefixLength(previousPrompt, currentPrompt)
        if (lcpChars == 0) {
            return PromptKvCachePlan(0, promptTokens, promptTokens, 0)
        }
        val cached = when {
            lcpChars >= previousPrompt.length -> previousPromptTokens
            else -> {
                // Partial prefix: scale the previous token count by how much of the previous
                // prompt survived, never exceeding the previous turn's token count.
                val fraction = lcpChars.toDouble() / previousPrompt.length.coerceAtLeast(1)
                (previousPromptTokens * fraction).roundToInt()
            }
        }.coerceIn(0, maxOf(0, promptTokens - 1))
        return PromptKvCachePlan(
            cachedTokens = cached,
            prefilledTokens = (promptTokens - cached).coerceAtLeast(0),
            promptTokens = promptTokens,
            commonPrefixChars = lcpChars,
        )
    }
}

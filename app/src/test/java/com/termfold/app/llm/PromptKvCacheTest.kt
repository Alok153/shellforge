package com.termfold.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptKvCacheTest {

    @Test
    fun `longest common prefix counts matching leading characters`() {
        assertEquals(0, PromptKvCache.longestCommonPrefixLength(null, "abc"))
        assertEquals(0, PromptKvCache.longestCommonPrefixLength("", "abc"))
        assertEquals(0, PromptKvCache.longestCommonPrefixLength("abc", ""))
        assertEquals(0, PromptKvCache.longestCommonPrefixLength("abc", "xyz"))
        assertEquals(3, PromptKvCache.longestCommonPrefixLength("abc", "abcdef"))
        assertEquals(3, PromptKvCache.longestCommonPrefixLength("abcdef", "abcx"))
        assertEquals(4, PromptKvCache.longestCommonPrefixLength("same", "same"))
    }

    @Test
    fun `token estimate matches the prompt fallback heuristic`() {
        assertEquals(0, PromptKvCache.estimateTokens(""))
        assertEquals(0, PromptKvCache.estimateTokens("   \n"))
        assertEquals(1, PromptKvCache.estimateTokens("a"))
        assertEquals(1, PromptKvCache.estimateTokens("abcd"))
        assertEquals(2, PromptKvCache.estimateTokens("abcde"))
        assertEquals(3, PromptKvCache.estimateTokens("0123456789ab"))
    }

    @Test
    fun `first turn and zero token prompts evaluate the whole prompt`() {
        val first = PromptKvCache.plan(
            previousPrompt = null,
            currentPrompt = "Hello world",
            previousPromptTokens = 0,
            currentPromptTokens = 4,
        )
        assertEquals(0, first.cachedTokens)
        assertEquals(4, first.prefilledTokens)
        assertEquals(4, first.promptTokens)
        assertEquals(0, first.commonPrefixChars)

        val noPreviousTokens = PromptKvCache.plan(
            previousPrompt = "Hello world",
            currentPrompt = "Hello world again",
            previousPromptTokens = 0,
            currentPromptTokens = 5,
        )
        assertEquals(0, noPreviousTokens.cachedTokens)
        assertEquals(5, noPreviousTokens.prefilledTokens)

        val emptyCurrent = PromptKvCache.plan(
            previousPrompt = "Hello",
            currentPrompt = "",
            previousPromptTokens = 2,
            currentPromptTokens = 0,
        )
        assertEquals(0, emptyCurrent.cachedTokens)
        assertEquals(0, emptyCurrent.prefilledTokens)
        assertEquals(0, emptyCurrent.promptTokens)
    }

    @Test
    fun `full prefix reuse caches previous tokens and prefills only the suffix`() {
        val previous = "system: rules\nuser: fix bug\nassistant:"
        val current = "$previous\nfixed.\nuser: add test\nassistant:"
        val plan = PromptKvCache.plan(
            previousPrompt = previous,
            currentPrompt = current,
            previousPromptTokens = 12,
            currentPromptTokens = 18,
        )
        assertEquals(previous.length, plan.commonPrefixChars)
        assertEquals(12, plan.cachedTokens)
        assertEquals(6, plan.prefilledTokens)
        assertEquals(18, plan.promptTokens)
        assertEquals(plan.promptTokens, plan.cachedTokens + plan.prefilledTokens)

        // Identical prompt still evaluates the final token for logits.
        val identical = PromptKvCache.plan(
            previousPrompt = "same prompt",
            currentPrompt = "same prompt",
            previousPromptTokens = 3,
            currentPromptTokens = 3,
        )
        assertEquals(2, identical.cachedTokens)
        assertEquals(1, identical.prefilledTokens)
    }

    @Test
    fun `partial prefix scales cached tokens and never caches the last prompt token`() {
        val partial = PromptKvCache.plan(
            previousPrompt = "abcd",
            currentPrompt = "abxy",
            previousPromptTokens = 4,
            currentPromptTokens = 4,
        )
        assertEquals(2, partial.commonPrefixChars)
        assertEquals(2, partial.cachedTokens)
        assertEquals(2, partial.prefilledTokens)

        val clamped = PromptKvCache.plan(
            previousPrompt = "abcdefghij",
            currentPrompt = "abcdefghijK",
            previousPromptTokens = 10,
            currentPromptTokens = 3,
        )
        assertEquals(10, clamped.commonPrefixChars)
        assertEquals(2, clamped.cachedTokens)
        assertEquals(1, clamped.prefilledTokens)

        val singleToken = PromptKvCache.plan(
            previousPrompt = "abcdef",
            currentPrompt = "abcdef",
            previousPromptTokens = 8,
            currentPromptTokens = 1,
        )
        assertEquals(0, singleToken.cachedTokens)
        assertEquals(1, singleToken.prefilledTokens)
    }

    @Test
    fun `fallback token estimate is used when native prompt tokens are unavailable`() {
        val plan = PromptKvCache.plan(
            previousPrompt = "01234567",
            currentPrompt = "0123456789abcdef",
            previousPromptTokens = 2,
            currentPromptTokens = 0,
        )
        assertEquals(4, plan.promptTokens)
        assertEquals(8, plan.commonPrefixChars)
        assertEquals(2, plan.cachedTokens)
        assertEquals(2, plan.prefilledTokens)

        val divergent = PromptKvCache.plan(
            previousPrompt = "aaaa",
            currentPrompt = "bbbb",
            previousPromptTokens = 1,
            currentPromptTokens = 1,
        )
        assertEquals(0, divergent.cachedTokens)
        assertEquals(1, divergent.prefilledTokens)
        assertTrue(divergent.commonPrefixChars == 0)
    }

    @Test
    fun `llama backend tracks and reports KV reuse in health status`() {
        val backend = listOf(
            java.io.File("src/main/java/com/termfold/app/llm/LlamaCppBackend.kt"),
            java.io.File("app/src/main/java/com/termfold/app/llm/LlamaCppBackend.kt"),
        ).first { it.isFile }.readText()
        assertTrue(backend.contains("PromptKvCache.plan("))
        assertTrue(backend.contains("cachedPromptTokens = plan.cachedTokens"))
        assertTrue(backend.contains("prefilledTokens = plan.prefilledTokens"))
        assertTrue(backend.contains("cachedPromptTokens = synchronized(lock) { cachedPromptTokens }"))
        assertTrue(backend.contains("prefilledTokens = synchronized(lock) { prefilledTokens }"))

        val handler = listOf(
            java.io.File("src/main/java/com/termfold/app/llm/LocalOpenAiHandler.kt"),
            java.io.File("app/src/main/java/com/termfold/app/llm/LocalOpenAiHandler.kt"),
        ).first { it.isFile }.readText()
        assertTrue(handler.contains(".put(\"cached_prompt_tokens\", status.cachedPromptTokens)"))
        assertTrue(handler.contains(".put(\"prefilled_tokens\", status.prefilledTokens)"))
    }
}

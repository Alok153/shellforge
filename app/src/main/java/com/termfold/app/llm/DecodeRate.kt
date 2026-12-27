package com.termfold.app.llm

/**
 * Measures decode speed strictly from the first token timestamp to the last token timestamp.
 * Prefill time before the first token and idle time after the last token are never included.
 */
class DecodeRateMeter {
    var tokenCount: Long = 0L
        private set
    var firstTokenNs: Long = 0L
        private set
    var lastTokenNs: Long = 0L
        private set

    fun reset() {
        tokenCount = 0L
        firstTokenNs = 0L
        lastTokenNs = 0L
    }

    /** Records one emitted token at [timestampNs] and returns the current decode tokens/sec. */
    fun onToken(timestampNs: Long): Double {
        if (tokenCount == 0L) firstTokenNs = timestampNs
        lastTokenNs = timestampNs
        tokenCount++
        return decodeTokensPerSec
    }

    val decodeSeconds: Double
        get() = if (tokenCount >= 2L && lastTokenNs > firstTokenNs) {
            (lastTokenNs - firstTokenNs) / 1_000_000_000.0
        } else {
            0.0
        }

    val decodeTokensPerSec: Double
        get() {
            val seconds = decodeSeconds
            if (seconds <= 0.0) return 0.0
            return (tokenCount - 1L) / seconds
        }
}

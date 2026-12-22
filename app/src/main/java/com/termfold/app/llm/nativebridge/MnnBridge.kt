package com.termfold.app.llm.nativebridge

/**
 * JNI entry points into the bundled Apache-2.0 MNN-LLM runtime (`libllm.so`, `libMNN*.so`) through
 * `libshellforge_mnn_jni.so`. Every ARM64 library ships with 16 KB ELF segment alignment.
 */
internal object MnnBridge {

    init {
        System.loadLibrary("llm")
        System.loadLibrary("shellforge_mnn_jni")
    }

    external fun nativeLoad(configDir: String, configJson: String): Long

    external fun nativeUnload(handle: Long)

    external fun nativeStart(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
    ): Boolean

    /**
     * Polls the streaming output queue. Null means generation finished; an empty array means the
     * poll timed out or the bytes end in an incomplete UTF-8 sequence; non-empty bytes are text.
     */
    external fun nativeNext(handle: Long, timeoutMs: Long): ByteArray?

    external fun nativeCancel(handle: Long)

    external fun nativeIsRunning(handle: Long): Boolean

    external fun nativeLastError(handle: Long): String
}

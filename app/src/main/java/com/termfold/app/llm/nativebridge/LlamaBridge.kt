package com.termfold.app.llm.nativebridge

/**
 * JNI entry points into the bundled MIT-licensed llama.cpp (`libllama.so`) through
 * `libshellforge_llama_jni.so`. Both ARM64 libraries are linked with 16 KB ELF segment
 * alignment. The native symbols are tied to this exact package/class name, so R8 keeps it.
 */
internal object LlamaBridge {

    init {
        System.loadLibrary("llama")
        System.loadLibrary("shellforge_llama_jni")
    }

    external fun nativeLoad(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nUbatch: Int,
        nGpuLayers: Int,
        nCpuMoe: Int,
        useMmap: Boolean,
        kvTypeK: Int,
        kvTypeV: Int,
        flashAttn: Int,
    ): Long

    external fun nativeUnload(handle: Long)

    external fun nativeApplyChatTemplate(
        handle: Long,
        template: String,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
    ): String

    external fun nativeStart(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        seed: Int,
    ): Boolean

    /** Next UTF-8 byte chunk, null at end/cancel/error, empty array for a partial sequence. */
    external fun nativeNext(handle: Long): ByteArray?

    external fun nativeCancel(handle: Long)

    external fun nativeLastError(handle: Long): String

    external fun nativeContextSize(handle: Long): Int
}

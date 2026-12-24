package com.termfold.app.llm.nativebridge

/**
 * JNI entry points into the bundled MIT-licensed llama.cpp (`libllama.so`) through
 * `libshellforge_llama_jni.so`. Both ARM64 libraries are linked with 16 KB ELF segment
 * alignment, and libllama.so statically embeds the OpenCL backend with Adreno kernels plus
 * a patched Khronos ICD loader probing Android vendor OpenCL paths.
 *
 * The native symbols are tied to this exact package/class name, so R8 keeps it.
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
        nThreadsBatch: Int,
        nBatch: Int,
        nUbatch: Int,
        nGpuLayers: Int,
        nCpuMoe: Int,
        useMmap: Boolean,
        kvTypeK: Int,
        kvTypeV: Int,
        flashAttn: Int,
        moeStreaming: Boolean,
        moeCacheBytes: Long,
        moeCacheCpuShare: Float,
        openClRequested: Boolean,
        moeTensorPattern: String?,
        cacheReuse: Int,
        cacheRamMib: Int,
        nativeLibraryDir: String,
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

    /** Live resolved runtime backend, e.g. "Adreno OpenCL" or "CPU" after fallback. */
    external fun nativeBackendLabel(handle: Long): String

    /** Human-readable OpenCL/fallback details, blank when plain CPU was requested. */
    external fun nativeBackendNote(handle: Long): String

    external fun nativeResolvedGpuLayers(handle: Long): Int

    /** llama.cpp build/runtime features from `llama_print_system_info()`. */
    external fun nativeSystemInfo(): String

    /** Exact OpenCL probe/active/fallback diagnostics reported by the native bridge. */
    external fun nativeBackendReason(handle: Long): String

    /** Telemetry for the last/current turn. */
    external fun nativePromptTokens(handle: Long): Int

    external fun nativeGeneratedTokens(handle: Long): Int

    external fun nativePrefillSeconds(handle: Long): Double

    external fun nativeDecodeSeconds(handle: Long): Double
}

package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Pure config builders for all three native runtimes. They live outside the Android service so
 * JVM unit tests can assert the exact parameters each engine receives.
 */
data class LlamaNativeConfig(
    val modelPath: String,
    val contextSize: Int,
    val threads: Int,
    val threadsBatch: Int,
    val batch: Int,
    val ubatch: Int,
    val gpuLayers: Int,
    val nCpuMoeLayers: Int,
    val useMmap: Boolean,
    val kvTypeK: Int,
    val kvTypeV: Int,
    val flashAttention: Int,
    val moeTensorPattern: String?,
    /** True for GPU/Hybrid/Auto: the JNI bridge probes OpenCL at runtime and falls back to CPU. */
    val openClRequested: Boolean = false,
    val moeStreaming: Boolean = false,
    val moeCacheBytes: Long = 0L,
    val moeCacheCpuShare: Float = 0f,
    val cacheReuse: Int = LlamaConfigBuilder.DEFAULT_CACHE_REUSE,
    val cacheRamMib: Int = LlamaConfigBuilder.DEFAULT_CACHE_RAM_MIB,
) {
    /** Native environment exports required before llama.cpp initializes its backend. */
    val environment: Map<String, String>
        get() = if (openClRequested &&
            (gpuLayers != 0 || moeStreaming)
        ) {
            mapOf(LlamaConfigBuilder.OPENCL_ADRENO_XMEM_ENV to "1")
        } else {
            emptyMap()
        }

    /** Effective layer offload after the runtime OpenCL probe (CPU fallback when unavailable). */
    fun resolvedGpuLayers(openClAvailable: Boolean, adreno: Boolean = true): Int {
        @Suppress("UNUSED_VARIABLE")
        val adrenoHint = adreno
        return if (!openClRequested || !openClAvailable) 0
        else if (gpuLayers != 0) gpuLayers
        else LlamaConfigBuilder.DEFAULT_GPU_LAYERS
    }
}

object LlamaConfigBuilder {
    const val MIN_CONTEXT = 2048
    const val MAX_CONTEXT = 32768
    const val DEFAULT_CONTEXT = 4096
    const val GGML_TYPE_F16 = 1
    const val GGML_TYPE_Q4_0 = 2
    const val GGML_TYPE_Q8_0 = 8
    const val FLASH_ATTN_DISABLED = 0
    const val FLASH_ATTN_ENABLED = 1
    const val MOE_EXPERT_PATTERN = "\\.ffn_(up|down|gate|gate_up)_(ch|)exps"
    const val DEFAULT_GPU_THREADS = 4
    const val DEFAULT_GPU_LAYERS = 99
    const val DEFAULT_THREADS_BATCH = 6
    const val DEFAULT_BATCH = 512
    const val DEFAULT_UBATCH = 256
    const val DEFAULT_CACHE_REUSE = 256
    const val DEFAULT_CACHE_RAM_MIB = 1024
    const val DEFAULT_MOE_CACHE_MIB = 512
    const val OPENCL_ADRENO_XMEM_ENV = "GGML_OPENCL_ADRENO_XMEM_GEMM"
    /** Default safe context for large MoE streaming; higher values up to 16K can be chosen. */
    const val MOE_STREAMING_DEFAULT_CONTEXT = 4096

    fun kvType(name: String): Int = when (name.lowercase()) {
        "f16", "fp16" -> GGML_TYPE_F16
        "q4_0", "q4" -> GGML_TYPE_Q4_0
        "q8_0", "q8" -> GGML_TYPE_Q8_0
        else -> GGML_TYPE_Q8_0
    }

    /** Approximate KV cache bytes per token for common llama.cpp cache types. */
    fun kvBytesPerToken(name: String): Long = when (kvType(name)) {
        GGML_TYPE_F16 -> 131_072L
        GGML_TYPE_Q4_0 -> 36_864L
        else -> 69_632L
    }

    fun build(config: LoadConfig): LlamaNativeConfig {
        val rawCtx = if (config.moeStreaming && config.contextSize <= 0) {
            MOE_STREAMING_DEFAULT_CONTEXT
        } else {
            config.contextSize
        }
        val ctx = rawCtx.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
        val wantsGpu = config.backend.wantsGpu
        // Auto/GPU(OpenCL)/GPU+CPU share the Adreno OpenCL fast path: 99 offloaded layers,
        // f16 KV cache, 4/6 threads and flash attention when the runtime supports it. The JNI
        // bridge probes OpenCL at load time and falls back to SIMD CPU cleanly when unavailable.
        val gpuMode = wantsGpu
        val threads = if (gpuMode) DEFAULT_GPU_THREADS else config.threads.coerceIn(1, 16)
        // KV cache type is dictated by the active path: GPU/OpenCL always uses f16, CPU-only
        // always uses q8_0 so 8 GB devices never allocate an f16 CPU KV cache by accident.
        val kv = kvType(if (gpuMode) "f16" else "q8_0")
        val threadsBatch = if (gpuMode) DEFAULT_THREADS_BATCH else maxOf(threads, DEFAULT_THREADS_BATCH).coerceAtMost(16)
        val moe = config.nCpuMoe.coerceIn(0, 128)
        val streaming = config.moeStreaming
        val moeActive = moe > 0 || streaming || config.isMoe ||
            config.backend == BackendPreference.HYBRID
        val pattern = if (moeActive) MOE_EXPERT_PATTERN else null
        val useMmap = if (streaming) true else config.useMmap
        val moeCacheBytes = if (streaming && config.moeCacheMib > 0) {
            config.moeCacheMib.toLong() * 1024L * 1024L
        } else {
            0L
        }
        return LlamaNativeConfig(
            modelPath = config.modelPath,
            contextSize = ctx,
            threads = threads,
            threadsBatch = threadsBatch.coerceIn(1, 16),
            batch = minOf(DEFAULT_BATCH, ctx),
            ubatch = minOf(DEFAULT_UBATCH, ctx),
            // 99 layers = full GPU offload when OpenCL is active; the JNI bridge forces 0 (CPU)
            // when no OpenCL ICD/vendor library is present or model load fails on the GPU path.
            gpuLayers = if (wantsGpu) DEFAULT_GPU_LAYERS else 0,
            nCpuMoeLayers = moe,
            useMmap = useMmap,
            kvTypeK = kv,
            kvTypeV = kv,
            flashAttention = if (config.flashAttention) FLASH_ATTN_ENABLED else FLASH_ATTN_DISABLED,
            moeTensorPattern = pattern,
            openClRequested = wantsGpu,
            moeStreaming = streaming,
            moeCacheBytes = moeCacheBytes,
            moeCacheCpuShare = if (streaming && config.moeCacheMib > 0) 0.35f else 0f,
            cacheReuse = config.cacheReuse.coerceIn(0, 4096),
            cacheRamMib = config.cacheRamMib.coerceIn(0, 65_536),
        )
    }
}

data class LiteRtEngineSpec(
    val modelPath: String,
    /** Effective backend passed to LiteRT-LM; Auto prefers GPU and falls back to CPU. */
    val backend: BackendPreference,
    val threads: Int,
    val contextSize: Int,
    val maxNumTokens: Int,
    val cacheDir: String?,
    val supportsImages: Boolean,
    val speculativeDecoding: Boolean = false,
)

object LiteRtConfigBuilder {
    const val MIN_CONTEXT = 512
    const val MAX_CONTEXT = 32768
    const val DEFAULT_CONTEXT = 4096
    const val DEFAULT_MAX_NUM_TOKENS = 4096

    fun build(config: LoadConfig): LiteRtEngineSpec {
        val ctx = config.contextSize.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
        val effectiveBackend = when (config.backend) {
            BackendPreference.NPU -> BackendPreference.NPU
            BackendPreference.GPU, BackendPreference.HYBRID -> BackendPreference.GPU
            BackendPreference.AUTO -> BackendPreference.GPU
            BackendPreference.CPU -> BackendPreference.CPU
        }
        return LiteRtEngineSpec(
            modelPath = config.modelPath,
            backend = effectiveBackend,
            threads = config.threads.coerceIn(1, 16),
            contextSize = ctx,
            maxNumTokens = (config.maxNumTokens ?: DEFAULT_MAX_NUM_TOKENS)
                .coerceIn(MIN_CONTEXT, MAX_CONTEXT),
            cacheDir = config.cacheDir,
            // Vision is explicitly enabled by the Tune checkbox for .litertlm models.
            supportsImages = config.engine == EngineKind.LITERT_LM &&
                !config.mmprojPath.isNullOrBlank(),
            speculativeDecoding = config.speculativeDecoding,
        )
    }
}

object MnnConfigBuilder {
    const val MIN_CONTEXT = 512
    const val MAX_CONTEXT = 32768
    const val DEFAULT_CONTEXT = 4096

    /**
     * Overlays ShellForge's run-time choices on the model's own `llm_config.json`. Unknown keys
     * (tokenizer, tie_embeddings, jinja template, ...) are preserved verbatim.
     */
    fun build(config: LoadConfig, baseConfigJson: String? = null): JSONObject {
        val out = runCatching {
            if (baseConfigJson.isNullOrBlank()) JSONObject() else JSONObject(baseConfigJson)
        }.getOrElse { JSONObject() }
        val ctx = config.contextSize.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
        val threads = config.threads.coerceIn(1, 16)
        val precision = config.precision.lowercase().let {
            if (it == "medium" || it == "high") it else "low"
        }
        val backend = when (config.backend) {
            BackendPreference.GPU, BackendPreference.HYBRID -> "opencl"
            else -> "cpu"
        }
        out.put("thread_num", threads)
        out.put("precision", precision)
        out.put("backend_type", backend)
        out.put("use_mmap", config.useMmap)
        out.put("max_all_tokens", ctx)
        out.put("max_new_tokens", 512)
        out.put("reuse_kv", true)
        out.put("async", true)
        out.put("sampler_type", "mixed")
        out.put("mixed_samplers", JSONArray().put("topK").put("topP").put("temperature"))
        out.put("temperature", 0.7)
        out.put("topK", 40)
        out.put("topP", 0.95)
        out.put("repetition_penalty", 1.1)
        out.put("penalty_window", 64)
        return out
    }

    fun buildJson(config: LoadConfig, baseConfigJson: String? = null): String =
        build(config, baseConfigJson).toString(2)

    /**
     * Builds the self-contained runtime config written to
     * `cacheDir/mnn_runtime/<model_id>/config.json`. The original model `config.json` fields
     * (`llm_model`, `llm_weight`, `llm_config`, `tokenizer_file`, ...) are preserved verbatim;
     * only `tmp_path`, `backend_type`, `precision` and `use_mmap` are overridden. All sibling
     * model/tokenizer/llm_config files are symlinked into [runtimeDir] so relative paths work.
     */
    fun buildRuntime(
        config: LoadConfig,
        baseConfigJson: String? = null,
        validation: MnnBundleValidation? = null,
        runtimeDir: File,
        tmpDir: File,
    ): JSONObject {
        val out = runCatching {
            if (baseConfigJson.isNullOrBlank()) JSONObject() else JSONObject(baseConfigJson)
        }.getOrElse { JSONObject() }
        val precision = config.precision.lowercase().let {
            if (it == "medium" || it == "high") it else "low"
        }
        val backend = when (config.backend) {
            BackendPreference.GPU, BackendPreference.HYBRID -> "opencl"
            else -> "cpu"
        }
        out.put("tmp_path", tmpDir.absolutePath)
        out.put("backend_type", backend)
        out.put("precision", precision)
        out.put("use_mmap", config.useMmap)
        return out
    }

    fun runtimeConfigFile(runtimeDir: File): File = File(runtimeDir, "config.json")
}

package com.termfold.app.llm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure config builders for all three native runtimes. They live outside the Android service so
 * JVM unit tests can assert the exact parameters each engine receives.
 */
data class LlamaNativeConfig(
    val modelPath: String,
    val contextSize: Int,
    val threads: Int,
    val batch: Int,
    val ubatch: Int,
    val gpuLayers: Int,
    val nCpuMoeLayers: Int,
    val useMmap: Boolean,
    val kvTypeK: Int,
    val kvTypeV: Int,
    val flashAttention: Int,
    val moeTensorPattern: String?,
)

object LlamaConfigBuilder {
    const val MIN_CONTEXT = 2048
    const val MAX_CONTEXT = 16384
    const val DEFAULT_CONTEXT = 4096
    const val GGML_TYPE_F16 = 1
    const val GGML_TYPE_Q4_0 = 2
    const val GGML_TYPE_Q8_0 = 8
    const val FLASH_ATTN_DISABLED = 0
    const val FLASH_ATTN_ENABLED = 1
    const val MOE_EXPERT_PATTERN = "\\.ffn_(up|down|gate|gate_up)_(ch|)exps"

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
        val ctx = config.contextSize.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
        val threads = config.threads.coerceIn(1, 16)
        val kv = kvType(config.kvCacheType)
        val moe = config.nCpuMoe.coerceIn(0, 128)
        return LlamaNativeConfig(
            modelPath = config.modelPath,
            contextSize = ctx,
            threads = threads,
            batch = minOf(512, ctx),
            ubatch = minOf(512, ctx),
            // The bundled llama.cpp is CPU-only (no Vulkan/OpenCL backend compiled); GPU requests
            // are reported as unsupported by capabilities() and stay on CPU.
            gpuLayers = 0,
            nCpuMoeLayers = moe,
            useMmap = config.useMmap,
            kvTypeK = kv,
            kvTypeV = kv,
            flashAttention = if (config.flashAttention) FLASH_ATTN_ENABLED else FLASH_ATTN_DISABLED,
            moeTensorPattern = if (moe > 0) MOE_EXPERT_PATTERN else null,
        )
    }
}

data class LiteRtEngineSpec(
    val modelPath: String,
    /** Effective backend passed to LiteRT-LM; Auto resolves to CPU for a safe default. */
    val backend: BackendPreference,
    val threads: Int,
    val contextSize: Int,
    val maxNumTokens: Int,
    val cacheDir: String?,
    val supportsImages: Boolean,
)

object LiteRtConfigBuilder {
    const val MIN_CONTEXT = 512
    const val MAX_CONTEXT = 32768
    const val DEFAULT_CONTEXT = 4096

    fun build(config: LoadConfig): LiteRtEngineSpec {
        val ctx = config.contextSize.coerceIn(MIN_CONTEXT, MAX_CONTEXT)
        val effectiveBackend = when (config.backend) {
            BackendPreference.AUTO, BackendPreference.NPU, BackendPreference.GPU -> when (config.backend) {
                BackendPreference.NPU -> BackendPreference.NPU
                BackendPreference.GPU -> BackendPreference.GPU
                else -> BackendPreference.CPU
            }
            BackendPreference.CPU -> BackendPreference.CPU
        }
        return LiteRtEngineSpec(
            modelPath = config.modelPath,
            backend = effectiveBackend,
            threads = config.threads.coerceIn(1, 16),
            contextSize = ctx,
            maxNumTokens = (config.maxNumTokens ?: ctx).coerceIn(MIN_CONTEXT, MAX_CONTEXT),
            cacheDir = config.cacheDir,
            // Vision is enabled by the +mmproj choice (or "builtin" for imported .litertlm).
            supportsImages = config.engine == EngineKind.LITERT_LM &&
                !config.mmprojPath.isNullOrBlank(),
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
            BackendPreference.GPU -> "opencl"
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
}

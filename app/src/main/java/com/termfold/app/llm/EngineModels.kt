package com.termfold.app.llm

import kotlinx.coroutines.flow.Flow
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** The three local inference runtimes ShellForge can host behind one interface. */
enum class EngineKind(val displayName: String, val apiLabel: String) {
    LLAMA_CPP("llama.cpp", "llama.cpp"),
    LITERT_LM("LiteRT-LM", "LiteRT-LM"),
    MNN("MNN", "MNN");

    companion object {
        fun fromKey(value: String?): EngineKind? = entries.firstOrNull {
            it.name.equals(value, ignoreCase = true) || it.displayName.equals(value, ignoreCase = true)
        }
    }
}

/** Backend selection exposed in the Local Models picker. */
enum class BackendPreference(val label: String) {
    AUTO("Auto (Recommended)"),
    CPU("CPU only"),
    GPU("GPU (OpenCL)"),
    HYBRID("GPU + CPU (Hybrid / MoE)"),
    NPU("NPU / Accelerator");

    val wantsGpu: Boolean get() = this == GPU || this == HYBRID || this == AUTO

    companion object {
        fun fromKey(value: String?): BackendPreference {
            val raw = value?.trim().orEmpty()
            if (raw.equals("GPU_CPU", ignoreCase = true) ||
                raw.equals("GPU + CPU", ignoreCase = true) ||
                raw.equals("Hybrid", ignoreCase = true)
            ) {
                return HYBRID
            }
            return entries.firstOrNull {
                it.name.equals(raw, ignoreCase = true) ||
                    it.label.equals(raw, ignoreCase = true) ||
                    (raw.equals("Auto", ignoreCase = true) && it == AUTO) ||
                    (raw.equals("GPU", ignoreCase = true) && it == GPU) ||
                    (raw.equals("NPU", ignoreCase = true) && it == NPU) ||
                    (raw.equals("CPU", ignoreCase = true) && it == CPU)
            } ?: AUTO
        }
    }
}

/**
 * Everything needed to load one model. Stored as JSON between the main process UI and the
 * isolated `:local_llm` service, so no Android-specific types cross that boundary.
 */
data class LoadConfig(
    val modelPath: String,
    val modelId: String,
    val modelName: String = modelId,
    val engine: EngineKind,
    val modelBytes: Long = 0L,
    /** Context window in tokens. Clamped to 2048..32768 by the llama.cpp config builder. */
    val contextSize: Int = 4096,
    val threads: Int = 4,
    val backend: BackendPreference = BackendPreference.AUTO,
    /** llama.cpp KV cache type: f16 in GPU/OpenCL mode (default), q8_0/q4_0 on CPU. */
    val kvCacheType: String = "q8_0",
    val useMmap: Boolean = true,
    val flashAttention: Boolean = true,
    /** MoE CPU-expert layer cap. 0 disables the tensor override; >0 keeps expert tensors on CPU. */
    val nCpuMoe: Int = 0,
    /** MNN precision: low, medium or high. */
    val precision: String = "low",
    /** LiteRT-LM writable cache directory; null uses the engine's default. */
    val cacheDir: String? = null,
    /** Optional multimodal projector passed by the UI's "+mmproj" checkbox. */
    val mmprojPath: String? = null,
    /** Optional override for LiteRT-LM's maxNumTokens (defaults to 4096). */
    val maxNumTokens: Int? = null,
    /** LiteRT-LM GPU speculative decoding (MTP) toggle; off by default. */
    val speculativeDecoding: Boolean = false,
    /** Detected sparse/large MoE model: keep routed experts in mmap/CPU storage. */
    val moeStreaming: Boolean = false,
    /** Known MoE model (architecture/name/A3B/tag detection). */
    val isMoe: Boolean = false,
    /** Device-cache budget for GPU-resident MoE experts in MiB (0 disables). */
    val moeCacheMib: Int = 512,
    /** Prompt KV cache reuse window in tokens. */
    val cacheReuse: Int = 256,
    /** Host RAM budget for reusable prompt KV state in MiB. */
    val cacheRamMib: Int = 1024,
    /** Qwen3 / Qwen3.5 thinking mode toggle; defaults off, still toggleable per model/request. */
    val thinkingMode: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("modelPath", modelPath)
        .put("modelId", modelId)
        .put("modelName", modelName)
        .put("engine", engine.name)
        .put("modelBytes", modelBytes)
        .put("contextSize", contextSize)
        .put("threads", threads)
        .put("backend", backend.name)
        .put("kvCacheType", kvCacheType)
        .put("useMmap", useMmap)
        .put("flashAttention", flashAttention)
        .put("nCpuMoe", nCpuMoe)
        .put("precision", precision)
        .put("cacheDir", cacheDir ?: JSONObject.NULL)
        .put("mmprojPath", mmprojPath ?: JSONObject.NULL)
        .put("maxNumTokens", maxNumTokens ?: JSONObject.NULL)
        .put("speculativeDecoding", speculativeDecoding)
        .put("moeStreaming", moeStreaming)
        .put("isMoe", isMoe)
        .put("moeCacheMib", moeCacheMib)
        .put("cacheReuse", cacheReuse)
        .put("cacheRamMib", cacheRamMib)
        .put("thinkingMode", thinkingMode)

    companion object {
        fun fromJson(json: JSONObject): LoadConfig {
            val engine = EngineKind.fromKey(json.optString("engine")) ?: EngineKind.LLAMA_CPP
            return LoadConfig(
                modelPath = json.getString("modelPath"),
                modelId = json.optString("modelId").ifBlank { File(json.getString("modelPath")).name },
                modelName = json.optString("modelName"),
                engine = engine,
                modelBytes = json.optLong("modelBytes", 0L),
                contextSize = json.optInt("contextSize", 4096),
                threads = json.optInt("threads", 4),
                backend = BackendPreference.fromKey(json.optString("backend")),
                kvCacheType = json.optString("kvCacheType").ifBlank { "q8_0" },
                useMmap = json.optBoolean("useMmap", true),
                flashAttention = json.optBoolean("flashAttention", true),
                nCpuMoe = json.optInt("nCpuMoe", 0),
                precision = json.optString("precision").ifBlank { "low" },
                cacheDir = json.optStringOrNull("cacheDir"),
                mmprojPath = json.optStringOrNull("mmprojPath"),
                maxNumTokens = if (json.isNull("maxNumTokens")) null else json.optInt("maxNumTokens"),
                speculativeDecoding = json.optBoolean("speculativeDecoding", false),
                moeStreaming = json.optBoolean("moeStreaming", false),
                isMoe = json.optBoolean("isMoe", false),
                moeCacheMib = json.optInt("moeCacheMib", 512),
                cacheReuse = json.optInt("cacheReuse", 256),
                cacheRamMib = json.optInt("cacheRamMib", 1024),
                thinkingMode = json.optBoolean("thinkingMode", false),
            )
        }
    }
}

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

/** One OpenAI-style chat message, with optional tool-call fields and image data URLs. */
data class ChatMessage(
    val role: String,
    val content: String,
    val name: String? = null,
    val toolCallId: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val imagesBase64: List<String> = emptyList(),
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val type: String = "function",
) {
    fun toOpenAiJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type)
        .put("function", JSONObject().put("name", name).put("arguments", arguments))
}

/** A normalized /v1/chat/completions request passed to every backend. */
data class GenerationRequest(
    val model: String = "",
    val messages: List<ChatMessage>,
    val stream: Boolean = false,
    val maxTokens: Int = 512,
    val temperature: Float = 0.7f,
    val topP: Float = 0.95f,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.1f,
    val seed: Int = -1,
    /** Raw OpenAI `tools` array, or null when the request carries none. */
    val toolsJson: String? = null,
    /** Raw OpenAI `tool_choice` JSON value. */
    val toolChoiceJson: String? = null,
    val stop: List<String> = emptyList(),
    /** Base64 image payloads extracted from image_url content parts. */
    val imagesBase64: List<String> = emptyList(),
    /** Request-level `enable_thinking` override; null uses the loaded model's Thinking mode. */
    val enableThinking: Boolean? = null,
)

data class EngineCapabilities(
    val engine: EngineKind,
    val supportsVision: Boolean,
    val supportsGpu: Boolean,
    val supportsNpu: Boolean,
    val supportsOpenCl: Boolean,
    val supportsToolPromptAdapter: Boolean = true,
    val contextMin: Int = 2048,
    val contextMax: Int = 16384,
    val note: String = "",
)

/** Resolves the live backend reason for `/health`, notifications and the ACTIVE MODEL card. */
object BackendReason {
    const val ADRENO_OPENCL_ACTIVE = "Adreno 830 OpenCL active · n_gpu_layers=99 · f16 KV"
    const val OPENCL_ACTIVE = "GPU (OpenCL) active · n_gpu_layers=99 · f16 KV"

    private val ADRENO_MODEL_REGEX = Regex("(?i)Adreno\\s*(?:\\(TM\\)|\\(tm\\))?\\s*(\\d{3,4})")

    /** Extracts a compact device label such as "Adreno 830" from native diagnostics. */
    fun adrenoModel(text: String?): String? {
        val match = ADRENO_MODEL_REGEX.find(text?.trim().orEmpty()) ?: return null
        return "Adreno ${match.groupValues[1]}"
    }

    fun from(
        engine: EngineKind? = null,
        label: String?,
        note: String?,
        requested: BackendPreference? = null,
    ): String? {
        val cleanLabel = label?.trim().orEmpty()
        val cleanNote = note?.trim().orEmpty().replace(Regex("\\s+"), " ")
        val lowerLabel = cleanLabel.lowercase(Locale.US)
        val lowerNote = cleanNote.lowercase(Locale.US)
        if (cleanNote.isNotBlank() &&
            (lowerNote.contains("cpu fallback") ||
                (lowerNote.contains("fallback") &&
                    (lowerLabel.contains("cpu") || lowerLabel.isBlank() ||
                        lowerNote.contains("failed") || lowerNote.contains("unavailable"))))
        ) {
            return cleanNote
        }
        if (lowerLabel.startsWith("litert-lm")) {
            // Exact LiteRT-LM labels: "LiteRT-LM · CPU" / "LiteRT-LM · GPU" / "LiteRT-LM · NPU".
            if (lowerLabel.contains("cpu") && cleanNote.isNotBlank()) return cleanNote
            return cleanLabel
        }
        if (lowerLabel.contains("opencl") && !lowerLabel.contains("cpu") &&
            !lowerNote.contains("failed") && !lowerNote.contains("unavailable")
        ) {
            if (lowerLabel.contains("mnn") || lowerLabel.contains("litert")) {
                return "$cleanLabel active"
            }
            val adreno = adrenoModel(cleanNote) ?: adrenoModel(cleanLabel)
            if (adreno != null) return "$adreno OpenCL active · n_gpu_layers=99 · f16 KV"
            if (engine == EngineKind.LLAMA_CPP) return OPENCL_ACTIVE
            return if (lowerLabel.contains("adreno") || lowerNote.contains("adreno")) {
                ADRENO_OPENCL_ACTIVE
            } else {
                "$cleanLabel active"
            }
        }
        if (lowerLabel.contains("cpu") || cleanLabel.isBlank()) {
            if (cleanNote.isNotBlank()) return cleanNote
            if (requested == BackendPreference.CPU) return "CPU only selected"
            return null
        }
        if (cleanLabel.contains("gpu", ignoreCase = true) ||
            cleanLabel.contains("npu", ignoreCase = true) ||
            cleanLabel.contains("adreno", ignoreCase = true)
        ) {
            return "$cleanLabel active"
        }
        return cleanNote.takeIf { it.isNotBlank() } ?: "$cleanLabel active"
    }
}

/** Resolves the live backend reason from an EngineStatus (never empty when a backend is known). */
fun EngineStatus.resolvedBackendReason(): String? =
    backendReason?.takeIf { it.isNotBlank() }
        ?: BackendReason.from(null, backend, backendNote)

data class EngineMemoryStats(
    val rssMb: Double,
    val modelBytes: Long = 0L,
    val kvCacheBytes: Long = 0L,
    val contextTokens: Int = 0,
    val availableRamMb: Long? = null,
    /** Most recent generation (decode) speed in tokens per second; 0 until a turn completes or ticks. */
    val tokensPerSec: Double = 0.0,
    val prefillTokensPerSec: Double = 0.0,
    val decodeTokensPerSec: Double = 0.0,
    /** Live resolved backend label, e.g. "GPU (OpenCL)", "CPU (SIMD)", "LiteRT GPU". */
    val backendLabel: String? = null,
    val backendNote: String? = null,
    /** "Adreno 830 OpenCL active · n_gpu_layers=99 · f16 KV" or the CPU fallback reason. */
    val backendReason: String? = null,
    /** llama.cpp runtime/CPU/OpenCL feature report from `llama_print_system_info()`. */
    val systemInfo: String? = null,
    /** "loaded (<file>)" or "deferred (vision off · ~644 MB saved)". */
    val mmprojStatus: String? = null,
    /** OpenCL program cache status, e.g. "hit · 12 files · 3.4 MB". */
    val openClCache: String? = null,
    /** Prompt KV-cache tokens reused from the previous turn's LCP prefix. */
    val cachedPromptTokens: Int = 0,
    /** Prompt tokens actually prefilled this turn (`prompt_tokens - cached_prompt_tokens`). */
    val prefilledTokens: Int = 0,
)

/**
 * The single contract every local runtime implements. `load` and `unload` are serialized by the
 * engine manager; `generateStream` emits UTF-8 text fragments and completes when generation ends.
 */
interface LocalEngineBackend {
    val engine: EngineKind

    suspend fun load(config: LoadConfig)

    suspend fun unload()

    fun generateStream(request: GenerationRequest): Flow<String>

    fun capabilities(): EngineCapabilities

    fun memoryStats(): EngineMemoryStats

    /** Best-effort cooperative stop of an in-flight stream; safe when idle. */
    fun cancel() {}
}

/** Serializable status of the isolated engine process, read by the UI and /health. */
data class EngineStatus(
    /** idle | loading | loaded | unloading | error */
    val phase: String = "idle",
    val engine: String? = null,
    val modelId: String? = null,
    val modelName: String? = null,
    val modelPath: String? = null,
    val backend: String? = null,
    val contextSize: Int = 0,
    val modelBytes: Long = 0L,
    val tokensPerSec: Double = 0.0,
    val prefillTokensPerSec: Double = 0.0,
    val decodeTokensPerSec: Double = 0.0,
    val rssMb: Double = 0.0,
    val availableRamMb: Long? = null,
    val backendNote: String? = null,
    /** Live backend resolution reason: "Adreno 830 OpenCL active · n_gpu_layers=99 · f16 KV" or CPU fallback. */
    val backendReason: String? = null,
    /** llama.cpp runtime/CPU/OpenCL feature report from `llama_print_system_info()`. */
    val systemInfo: String? = null,
    /** Whether the optional vision projector is loaded or deferred/skipped. */
    val mmprojStatus: String? = null,
    /** Persistent OpenCL program cache hit/file-count diagnostic. */
    val openClCache: String? = null,
    /** Prompt KV-cache tokens reused from the previous turn's LCP prefix. */
    val cachedPromptTokens: Int = 0,
    /** Prompt tokens actually prefilled this turn (`prompt_tokens - cached_prompt_tokens`). */
    val prefilledTokens: Int = 0,
    val moeStreaming: Boolean = false,
    val error: String? = null,
    /** Sanitized technical log behind the friendly model error; never shown inline. */
    val errorDetails: String? = null,
    /** Last local generation/request failure (does not mark a loaded model as errored). */
    val generationError: String? = null,
    val generationErrorDetails: String? = null,
    /** Loopback HTTP bind/configuration problem, independent of the model load state. */
    val serverError: String? = null,
    /** Sanitized technical log behind the friendly server error. */
    val serverErrorDetails: String? = null,
    /** True for an explicit user Unload/Stop so the UI/monitor never reports a false LMKD kill. */
    val userRequestedUnload: Boolean = false,
    /** Rolling last 3 /v1/chat/completions request diagnostics for Local Models -> Details. */
    val openAiDiagnostics: List<OpenAiDiagnosticsEntry> = emptyList(),
    val updatedAt: Long = 0L,
) {
    val isLoaded: Boolean get() = phase == "loaded" && !userRequestedUnload
    val isBusy: Boolean get() = phase == "loading" || phase == "unloading"

    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase)
        .put("engine", engine ?: JSONObject.NULL)
        .put("modelId", modelId ?: JSONObject.NULL)
        .put("modelName", modelName ?: JSONObject.NULL)
        .put("modelPath", modelPath ?: JSONObject.NULL)
        .put("backend", backend ?: JSONObject.NULL)
        .put("contextSize", contextSize)
        .put("modelBytes", modelBytes)
        .put("tokensPerSec", tokensPerSec)
        .put("prefillTokensPerSec", prefillTokensPerSec)
        .put("decodeTokensPerSec", decodeTokensPerSec)
        .put("rssMb", rssMb)
        .put("availableRamMb", availableRamMb ?: JSONObject.NULL)
        .put("backendNote", backendNote ?: JSONObject.NULL)
        .put("backendReason", backendReason ?: JSONObject.NULL)
        .put("systemInfo", systemInfo ?: JSONObject.NULL)
        .put("mmprojStatus", mmprojStatus ?: JSONObject.NULL)
        .put("openClCache", openClCache ?: JSONObject.NULL)
        .put("cachedPromptTokens", cachedPromptTokens)
        .put("prefilledTokens", prefilledTokens)
        .put("moeStreaming", moeStreaming)
        .put("error", error ?: JSONObject.NULL)
        .put("errorDetails", errorDetails ?: JSONObject.NULL)
        .put("generationError", generationError ?: JSONObject.NULL)
        .put("generationErrorDetails", generationErrorDetails ?: JSONObject.NULL)
        .put("serverError", serverError ?: JSONObject.NULL)
        .put("serverErrorDetails", serverErrorDetails ?: JSONObject.NULL)
        .put("userRequestedUnload", userRequestedUnload)
        .put("openAiDiagnostics", OpenAiDiagnosticsCodec.encode(openAiDiagnostics))
        .put("updatedAt", updatedAt)

    companion object {
        fun fromJson(json: JSONObject): EngineStatus = EngineStatus(
            phase = json.optString("phase", "idle"),
            engine = json.optStringOrNull("engine"),
            modelId = json.optStringOrNull("modelId"),
            modelName = json.optStringOrNull("modelName"),
            modelPath = json.optStringOrNull("modelPath"),
            backend = json.optStringOrNull("backend"),
            contextSize = json.optInt("contextSize", 0),
            modelBytes = json.optLong("modelBytes", 0L),
            tokensPerSec = json.optDouble("tokensPerSec", 0.0).let { if (it.isFinite()) it else 0.0 },
            prefillTokensPerSec = json.optDouble("prefillTokensPerSec", 0.0).let { if (it.isFinite()) it else 0.0 },
            decodeTokensPerSec = json.optDouble("decodeTokensPerSec", 0.0).let { if (it.isFinite()) it else 0.0 },
            rssMb = json.optDouble("rssMb", 0.0).let { if (it.isFinite()) it else 0.0 },
            availableRamMb = if (json.isNull("availableRamMb")) null else json.optLong("availableRamMb"),
            backendNote = json.optStringOrNull("backendNote"),
            backendReason = json.optStringOrNull("backendReason"),
            systemInfo = json.optStringOrNull("systemInfo"),
            mmprojStatus = json.optStringOrNull("mmprojStatus"),
            openClCache = json.optStringOrNull("openClCache"),
            cachedPromptTokens = json.optInt("cachedPromptTokens", 0).coerceAtLeast(0),
            prefilledTokens = json.optInt("prefilledTokens", 0).coerceAtLeast(0),
            moeStreaming = json.optBoolean("moeStreaming", false),
            error = json.optStringOrNull("error"),
            errorDetails = json.optStringOrNull("errorDetails"),
            generationError = json.optStringOrNull("generationError"),
            generationErrorDetails = json.optStringOrNull("generationErrorDetails"),
            serverError = json.optStringOrNull("serverError"),
            serverErrorDetails = json.optStringOrNull("serverErrorDetails"),
            userRequestedUnload = json.optBoolean("userRequestedUnload", false),
            openAiDiagnostics = OpenAiDiagnosticsCodec.decode(json.optJSONArray("openAiDiagnostics")),
            updatedAt = json.optLong("updatedAt", 0L),
        )
    }
}

/**
 * Builds the immediate stopped snapshot for an explicit manual unload. Model/server error fields
 * are cleared, active model identity is released and `userRequestedUnload` prevents both the UI
 * and lifecycle monitor from ever misreporting it as an Android/LMKD kill.
 */
fun EngineStatus.asManualUnloadStopped(now: Long = System.currentTimeMillis()): EngineStatus =
    copy(
        phase = "stopped",
        engine = null,
        modelId = null,
        modelName = null,
        modelPath = null,
        backend = null,
        backendNote = null,
        backendReason = null,
        systemInfo = null,
        mmprojStatus = null,
        openClCache = null,
        cachedPromptTokens = 0,
        prefilledTokens = 0,
        contextSize = 0,
        modelBytes = 0L,
        tokensPerSec = 0.0,
        prefillTokensPerSec = 0.0,
        decodeTokensPerSec = 0.0,
        rssMb = 0.0,
        moeStreaming = false,
        error = null,
        errorDetails = null,
        generationError = null,
        generationErrorDetails = null,
        serverError = null,
        serverErrorDetails = null,
        userRequestedUnload = true,
        updatedAt = now,
    )

/**
 * One crisp backend summary for the ACTIVE MODEL card, e.g.
 * `GPU (OpenCL) · Adreno 830 · RSS 2.8 GB` or `CPU (SIMD) · tap Details`.
 * Verbose native notes/reasons stay in the Details dialog only.
 */
fun EngineStatus.activeModelBackendLine(hasDetails: Boolean = true): String {
    val rawLabel = backend?.trim().takeIf { !it.isNullOrBlank() } ?: "CPU (SIMD)"
    val label = if (rawLabel.equals("CPU", ignoreCase = true)) "CPU (SIMD)" else rawLabel
    val lower = label.lowercase(Locale.US)
    val parts = ArrayList<String>()
    parts += label
    if (lower.contains("opencl") || lower.contains("gpu")) {
        val device = BackendReason.adrenoModel(backendNote) ?: BackendReason.adrenoModel(backendReason)
        if (!device.isNullOrBlank()) parts += device
        if (rssMb.isFinite() && rssMb > 0.0) {
            parts += "RSS ${PreflightGuard.formatRssShort(rssMb)}"
        }
    } else if (hasDetails) {
        parts += "tap Details"
    } else if (rssMb.isFinite() && rssMb > 0.0) {
        parts += "RSS ${PreflightGuard.formatRssShort(rssMb)}"
    }
    return parts.joinToString(" · ")
}

/** Localhost OpenAI-compatible server settings. */
data class ServerConfig(
    val port: Int = DEFAULT_PORT,
    val token: String = "",
) {
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"
    val endpoint: String get() = "http://127.0.0.1:$port"

    fun toJson(): JSONObject = JSONObject().put("port", port).put("token", token)

    companion object {
        const val DEFAULT_PORT = 11435
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535

        fun fromJson(json: JSONObject?): ServerConfig {
            val port = json?.optInt("port", DEFAULT_PORT) ?: DEFAULT_PORT
            val safePort = if (port in MIN_PORT..MAX_PORT) port else DEFAULT_PORT
            return ServerConfig(
                port = safePort,
                token = json?.optStringOrNull("token")?.trim().orEmpty(),
            )
        }
    }
}

package com.termfold.app.llm

import com.termfold.app.llm.nativebridge.LlamaBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Exact argument set passed from Kotlin to `LlamaBridge.nativeLoad` (pure, JVM-testable). */
internal data class LlamaCppNativeCall(
    val modelPath: String,
    val nCtx: Int,
    val nThreads: Int,
    val nThreadsBatch: Int,
    val nBatch: Int,
    val nUbatch: Int,
    val nGpuLayers: Int,
    val nCpuMoe: Int,
    val useMmap: Boolean,
    val kvTypeK: Int,
    val kvTypeV: Int,
    val flashAttn: Int,
    val moeStreaming: Boolean,
    val moeCacheBytes: Long,
    val moeCacheCpuShare: Float,
    val openClRequested: Boolean,
    val moeTensorPattern: String?,
    val cacheReuse: Int,
    val cacheRamMib: Int,
    val nativeLibraryDir: String,
)

/**
 * llama.cpp backend using the bundled ARM64 runtime (`libllama.so`) and its JNI bridge.
 *
 * Defaults follow the Local Models contract: 4096 context (clamped 2048..16384), q8_0 KV cache
 * on CPU, mmap on, OpenCL Adreno kernels compiled in. Auto/GPU/Hybrid request full GPU offload
 * with f16 KV and `GGML_OPENCL_ADRENO_XMEM_GEMM=1`; the native bridge probes the patched ICD
 * loader at runtime and transparently falls back to CPU when OpenCL is unavailable or fails.
 * MoE disk streaming keeps routed experts in mmap/CPU storage, and prompt KV prefix reuse is
 * enabled by default (`cacheReuse = 256`, `cacheRamMib = 1024`).
 */
class LlamaCppBackend(
    private val nativeLibraryDir: String = "",
) : LocalEngineBackend {

    override val engine: EngineKind = EngineKind.LLAMA_CPP

    private val lock = Any()

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loaded: LoadConfig? = null

    @Volatile
    private var tokensPerSec: Double = 0.0

    @Volatile
    private var prefillTokensPerSec: Double = 0.0

    @Volatile
    private var decodeTokensPerSec: Double = 0.0

    @Volatile
    private var backendLabel: String = "CPU (SIMD)"

    @Volatile
    private var backendNote: String = ""

    @Volatile
    private var resolvedGpuLayers: Int = 0

    @Volatile
    private var backendReason: String = ""

    @Volatile
    private var systemInfo: String = ""

    @Volatile
    private var mmprojStatus: String = ""

    @Volatile
    private var openClCache: String = ""

    @Volatile
    private var cachedPromptTokens: Int = 0

    @Volatile
    private var prefilledTokens: Int = 0

    @Volatile
    private var previousPrompt: String? = null

    @Volatile
    private var previousPromptTokens: Int = 0

    override suspend fun load(config: LoadConfig) {
        withContext(Dispatchers.IO) {
            unload()
            // Boost n_threads_batch for the repack phase before the OpenCL GPU upload; the
            // normal runtime contract returned by nativeCall() stays at 6 for generation.
            val native = repackCall(config, nativeLibraryDir)
            val h = try {
                LlamaBridge.nativeLoad(
                    modelPath = native.modelPath,
                    nCtx = native.nCtx,
                    nThreads = native.nThreads,
                    nThreadsBatch = native.nThreadsBatch,
                    nBatch = native.nBatch,
                    nUbatch = native.nUbatch,
                    nGpuLayers = native.nGpuLayers,
                    nCpuMoe = native.nCpuMoe,
                    useMmap = native.useMmap,
                    kvTypeK = native.kvTypeK,
                    kvTypeV = native.kvTypeV,
                    flashAttn = native.flashAttn,
                    moeStreaming = native.moeStreaming,
                    moeCacheBytes = native.moeCacheBytes,
                    moeCacheCpuShare = native.moeCacheCpuShare,
                    openClRequested = native.openClRequested,
                    moeTensorPattern = native.moeTensorPattern,
                    cacheReuse = native.cacheReuse,
                    cacheRamMib = native.cacheRamMib,
                    nativeLibraryDir = native.nativeLibraryDir,
                )
            } catch (t: Throwable) {
                throw IllegalStateException(
                    LocalLlmErrors.fromThrowable(t, "llama.cpp could not load the model.").message,
                    t,
                )
            }
            if (h == 0L) throw IllegalStateException("llama.cpp returned an empty model handle")
            val label = runCatching { LlamaBridge.nativeBackendLabel(h) }.getOrDefault("CPU (SIMD)")
                .ifBlank { "CPU (SIMD)" }
                .let { if (it.equals("CPU", ignoreCase = true)) "CPU (SIMD)" else it }
            val note = runCatching { LlamaBridge.nativeBackendNote(h) }.getOrDefault("")
            val gpuLayers = runCatching { LlamaBridge.nativeResolvedGpuLayers(h) }.getOrDefault(0)
            val reason = runCatching { LlamaBridge.nativeBackendReason(h) }.getOrDefault("")
            val info = runCatching { LlamaBridge.nativeSystemInfo() }.getOrDefault("")
            val mmproj = LocalRuntimeDiagnostics.mmprojStatus(config).orEmpty()
            val cache = OpenClProgramCache.diagnosticLine().orEmpty()
            synchronized(lock) {
                handle = h
                loaded = config
                tokensPerSec = 0.0
                prefillTokensPerSec = 0.0
                decodeTokensPerSec = 0.0
                backendLabel = label
                backendNote = note
                resolvedGpuLayers = gpuLayers
                backendReason = reason
                systemInfo = info
                mmprojStatus = mmproj
                openClCache = cache
                cachedPromptTokens = 0
                prefilledTokens = 0
                previousPrompt = null
                previousPromptTokens = 0
            }
        }
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            val h = synchronized(lock) {
                val old = handle
                handle = 0L
                loaded = null
                old
            }
            if (h != 0L) {
                runCatching { LlamaBridge.nativeCancel(h) }
                runCatching { LlamaBridge.nativeUnload(h) }
            }
            tokensPerSec = 0.0
            prefillTokensPerSec = 0.0
            decodeTokensPerSec = 0.0
            backendLabel = "CPU (SIMD)"
            backendNote = ""
            resolvedGpuLayers = 0
            backendReason = ""
            systemInfo = ""
            mmprojStatus = ""
            openClCache = ""
            cachedPromptTokens = 0
            prefilledTokens = 0
            synchronized(lock) {
                previousPrompt = null
                previousPromptTokens = 0
            }
        }
    }

    override fun cancel() {
        val h = handle
        if (h != 0L) runCatching { LlamaBridge.nativeCancel(h) }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = flow {
        val h = handle
        check(h != 0L) { "No local llama.cpp model is loaded" }
        if (request.imagesBase64.isNotEmpty()) {
            throw IllegalArgumentException(
                "llama.cpp Local Models accepts text/code only; use LiteRT-LM for screenshot vision",
            )
        }
        val modelHint = listOfNotNull(
            request.model,
            loaded?.modelName,
            loaded?.modelId,
            loaded?.modelPath,
        ).joinToString(" ")
        val adapted = OpenAiProtocol.adaptMessages(request, modelHint)
        val roles = adapted.map { it.role }.toTypedArray()
        val contents = adapted.map { it.content }.toTypedArray()
        val templated = LlamaBridge.nativeApplyChatTemplate(h, "", roles, contents, true)
        val enableThinking = request.enableThinking ?: loaded?.thinkingMode ?: false
        val prompt = OpenAiProtocol.adaptThinkingPrompt(
            prompt = templated,
            enableThinking = enableThinking,
            modelHint = modelHint,
        )
        if (prompt.isBlank()) throw IllegalStateException("llama.cpp produced an empty prompt")
        val startsInsideThink = enableThinking && OpenAiProtocol.promptEndsInOpenThink(prompt)

        val started = LlamaBridge.nativeStart(
            handle = h,
            prompt = prompt,
            maxTokens = request.maxTokens.coerceIn(1, 32_768),
            temperature = request.temperature,
            topP = request.topP,
            topK = request.topK,
            repeatPenalty = request.repeatPenalty,
            seed = request.seed,
        )
        if (!started) {
            throw IllegalStateException(
                LlamaBridge.nativeLastError(h).ifBlank { "llama.cpp failed to start generation" },
            )
        }
        val nativePromptTokens = runCatching { LlamaBridge.nativePromptTokens(h) }.getOrDefault(0)
        val promptTokens = nativePromptTokens.takeIf { it > 0 } ?: PromptKvCache.estimateTokens(prompt)
        val plan = PromptKvCache.plan(
            previousPrompt = previousPrompt,
            currentPrompt = prompt,
            previousPromptTokens = previousPromptTokens,
            currentPromptTokens = promptTokens,
        )
        synchronized(lock) {
            cachedPromptTokens = plan.cachedTokens
            prefilledTokens = plan.prefilledTokens
            previousPrompt = prompt
            previousPromptTokens = plan.promptTokens
        }
        updatePrefillRate(h, plan.cachedTokens)
        // Qwen3.5's ON template ends with an open think tag, so the model's first tokens are
        // already reasoning. Re-emit the opener so the protocol splitter can route them cleanly.
        if (startsInsideThink) emit("<think>")
        val decodeMeter = DecodeRateMeter()
        var cancelled = false
        try {
            while (true) {
                val bytes = LlamaBridge.nativeNext(h) ?: break
                if (bytes.isEmpty()) continue
                val text = String(bytes, Charsets.UTF_8)
                val now = System.nanoTime()
                decodeMeter.onToken(now)
                val elapsedSec = LlamaBridge.nativeDecodeSeconds(h)
                val decoded = LlamaBridge.nativeGeneratedTokens(h)
                val rate = when {
                    elapsedSec > 0.0 && decoded > 0 -> decoded / elapsedSec
                    decodeMeter.decodeTokensPerSec > 0.0 -> decodeMeter.decodeTokensPerSec
                    else -> 0.0
                }
                if (rate > 0.0) {
                    decodeTokensPerSec = rate
                    tokensPerSec = rate
                }
                emit(text)
            }
            updatePrefillRate(h, cachedPromptTokens = currentCachedPromptTokens())
            val elapsedSec = LlamaBridge.nativeDecodeSeconds(h)
            val decoded = LlamaBridge.nativeGeneratedTokens(h)
            if (elapsedSec > 0.0 && decoded > 0) {
                decodeTokensPerSec = decoded / elapsedSec
                tokensPerSec = decodeTokensPerSec
            }
            val error = LlamaBridge.nativeLastError(h)
            if (error.isNotBlank() && !error.contains("cancel", ignoreCase = true)) {
                throw IllegalStateException(error)
            }
        } catch (e: CancellationException) {
            cancelled = true
            runCatching { LlamaBridge.nativeCancel(h) }
            throw e
        } finally {
            if (!cancelled) runCatching { LlamaBridge.nativeCancel(h) }
        }
    }.flowOn(Dispatchers.IO)

    private fun currentCachedPromptTokens(): Int = synchronized(lock) { cachedPromptTokens }

    private fun updatePrefillRate(h: Long, cachedPromptTokens: Int = 0) {
        val totalTokens = runCatching { LlamaBridge.nativePromptTokens(h) }.getOrDefault(0)
        val prefilled = (totalTokens - cachedPromptTokens).coerceAtLeast(1)
        val seconds = runCatching { LlamaBridge.nativePrefillSeconds(h) }.getOrDefault(0.0)
        if (seconds > 0.0) {
            prefillTokensPerSec = prefilled / seconds
        }
    }

    override fun capabilities(): EngineCapabilities {
        val cfg = loaded
        val label = backendLabel
        return EngineCapabilities(
            engine = EngineKind.LLAMA_CPP,
            supportsVision = false,
            supportsGpu = true,
            supportsNpu = false,
            supportsOpenCl = true,
            supportsToolPromptAdapter = true,
            contextMin = LlamaConfigBuilder.MIN_CONTEXT,
            contextMax = LlamaConfigBuilder.MAX_CONTEXT,
            note = buildString {
                append("ARMv8.2 dotprod/i8mm CPU · OpenCL/Adreno kernels")
                append(" · live backend: $label")
                if (resolvedGpuLayers != 0) append(" (${if (resolvedGpuLayers < 0) "all" else resolvedGpuLayers} layers)")
                append(" · f16/q8_0 KV · prompt cache reuse")
                if (cfg?.moeStreaming == true || cfg?.isMoe == true) append(" · MoE Disk Streaming (mmap/CPU experts)")
                if (cfg?.nCpuMoe?.let { it > 0 } == true) append(" · ${cfg.nCpuMoe} CPU MoE layers")
                mmprojStatus.takeIf { it.isNotBlank() }?.let { append(" · mmproj: $it") }
                if (backendNote.isNotBlank()) append(" · $backendNote")
            },
        )
    }

    override fun memoryStats(): EngineMemoryStats {
        val cfg = loaded
        val ctx = synchronized(lock) { handle }.takeIf { it != 0L }?.let {
            runCatching { LlamaBridge.nativeContextSize(it) }.getOrDefault(cfg?.contextSize ?: 0)
        } ?: 0
        val modelBytes = cfg?.modelBytes ?: 0L
        val effectiveKv = if (resolvedGpuLayers != 0) "f16" else "q8_0"
        val kvPerToken = LlamaConfigBuilder.kvBytesPerToken(effectiveKv)
        val kvBytes = kvPerToken * ctx
        return EngineMemoryStats(
            rssMb = PreflightGuard.currentRssMb(),
            modelBytes = modelBytes,
            kvCacheBytes = kvBytes,
            contextTokens = ctx,
            availableRamMb = PreflightGuard.availableRamMb(),
            tokensPerSec = if (decodeTokensPerSec > 0.0) decodeTokensPerSec else tokensPerSec,
            prefillTokensPerSec = prefillTokensPerSec,
            decodeTokensPerSec = decodeTokensPerSec,
            backendLabel = backendLabel,
            backendNote = backendNote.ifBlank { null },
            backendReason = backendReason.ifBlank {
                BackendReason.from(
                    engine = EngineKind.LLAMA_CPP,
                    label = backendLabel,
                    note = backendNote.ifBlank { null },
                    requested = cfg?.backend,
                ).orEmpty()
            }.ifBlank { null },
            systemInfo = systemInfo.ifBlank { null },
            mmprojStatus = (LocalRuntimeDiagnostics.mmprojStatus(cfg) ?: mmprojStatus)
                .takeIf { it.isNotBlank() },
            openClCache = (OpenClProgramCache.diagnosticLine() ?: openClCache)
                .takeIf { it.isNotBlank() },
            cachedPromptTokens = synchronized(lock) { cachedPromptTokens },
            prefilledTokens = synchronized(lock) { prefilledTokens },
        )
    }

    companion object {
        const val REPACK_MIN_THREADS_BATCH = 8
        const val REPACK_MAX_THREADS_BATCH = 16

        /**
         * Loading call used by [load]: keeps `n_threads_batch` high while native weight
         * loading/repacking runs before the OpenCL GPU upload. Pure [nativeCall] remains the
         * steady-state runtime contract (4/6 threads) for tests and generation configuration.
         */
        internal fun repackCall(
            config: LoadConfig,
            nativeLibraryDir: String,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): LlamaCppNativeCall {
            val base = nativeCall(config, nativeLibraryDir)
            if (!base.openClRequested) return base
            val target = availableProcessors.coerceIn(
                REPACK_MIN_THREADS_BATCH,
                REPACK_MAX_THREADS_BATCH,
            )
            val boosted = maxOf(base.nThreadsBatch, target).coerceAtMost(REPACK_MAX_THREADS_BATCH)
            return if (boosted > base.nThreadsBatch) base.copy(nThreadsBatch = boosted) else base
        }

        /** Builds the exact native runtime contract (threads/batches/KV/OpenCL/library dir). */
        internal fun nativeCall(config: LoadConfig, nativeLibraryDir: String): LlamaCppNativeCall {
            val native = LlamaConfigBuilder.build(config)
            return LlamaCppNativeCall(
                modelPath = native.modelPath,
                nCtx = native.contextSize,
                nThreads = native.threads,
                nThreadsBatch = native.threadsBatch,
                nBatch = native.batch,
                nUbatch = native.ubatch,
                nGpuLayers = native.gpuLayers,
                nCpuMoe = native.nCpuMoeLayers,
                useMmap = native.useMmap,
                kvTypeK = native.kvTypeK,
                kvTypeV = native.kvTypeV,
                flashAttn = native.flashAttention,
                moeStreaming = native.moeStreaming,
                moeCacheBytes = native.moeCacheBytes,
                moeCacheCpuShare = native.moeCacheCpuShare,
                openClRequested = native.openClRequested,
                moeTensorPattern = native.moeTensorPattern,
                cacheReuse = native.cacheReuse,
                cacheRamMib = native.cacheRamMib,
                nativeLibraryDir = nativeLibraryDir,
            )
        }
    }
}

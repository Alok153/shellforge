package com.termfold.app.llm

import com.termfold.app.llm.nativebridge.LlamaBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * llama.cpp backend using the bundled CPU-only ARM64 runtime (`libllama.so`) and its JNI bridge.
 *
 * Defaults follow the Local Models contract: 4096 context (clamped 2048..16384), q8_0 KV cache,
 * mmap on, optional CPU expert offload for MoE models. This build has no Vulkan/OpenCL backend
 * linked, so GPU requests stay on CPU and `capabilities()` reports that honestly. Vision
 * (`+mmproj`) is accepted in config but not available in this CPU build.
 */
class LlamaCppBackend : LocalEngineBackend {

    override val engine: EngineKind = EngineKind.LLAMA_CPP

    private val lock = Any()

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loaded: LoadConfig? = null

    @Volatile
    private var tokensPerSec: Double = 0.0

    override suspend fun load(config: LoadConfig) {
        withContext(Dispatchers.IO) {
            unload()
            val native = LlamaConfigBuilder.build(config)
            val h = try {
                LlamaBridge.nativeLoad(
                    modelPath = native.modelPath,
                    nCtx = native.contextSize,
                    nThreads = native.threads,
                    nBatch = native.batch,
                    nUbatch = native.ubatch,
                    nGpuLayers = native.gpuLayers,
                    nCpuMoe = native.nCpuMoeLayers,
                    useMmap = native.useMmap,
                    kvTypeK = native.kvTypeK,
                    kvTypeV = native.kvTypeV,
                    flashAttn = native.flashAttention,
                )
            } catch (t: Throwable) {
                throw IllegalStateException(
                    t.message ?: "llama.cpp could not load ${config.modelPath}",
                    t,
                )
            }
            if (h == 0L) throw IllegalStateException("llama.cpp returned an empty model handle")
            synchronized(lock) {
                handle = h
                loaded = config
                tokensPerSec = 0.0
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
        val adapted = OpenAiProtocol.adaptMessages(request)
        val roles = adapted.map { it.role }.toTypedArray()
        val contents = adapted.map { it.content }.toTypedArray()
        val prompt = LlamaBridge.nativeApplyChatTemplate(h, "", roles, contents, true)
        if (prompt.isBlank()) throw IllegalStateException("llama.cpp produced an empty prompt")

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

        val turnStartNs = System.nanoTime()
        var emittedTokens = 0L
        var cancelled = false
        try {
            while (true) {
                val bytes = LlamaBridge.nativeNext(h) ?: break
                if (bytes.isEmpty()) continue
                val text = String(bytes, Charsets.UTF_8)
                emittedTokens++
                val elapsedSec = (System.nanoTime() - turnStartNs) / 1_000_000_000.0
                if (elapsedSec > 0.05) tokensPerSec = emittedTokens / elapsedSec
                emit(text)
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

    override fun capabilities(): EngineCapabilities {
        val cfg = loaded
        return EngineCapabilities(
            engine = EngineKind.LLAMA_CPP,
            supportsVision = false,
            supportsGpu = false,
            supportsNpu = false,
            supportsOpenCl = false,
            supportsToolPromptAdapter = true,
            contextMin = LlamaConfigBuilder.MIN_CONTEXT,
            contextMax = LlamaConfigBuilder.MAX_CONTEXT,
            note = buildString {
                append("CPU ARMv8.2 dotprod/i8mm · q8_0 KV · mmap")
                if ((cfg?.nCpuMoe ?: 0) > 0) append(" · CPU MoE experts")
                append(" · GPU/Vulkan/OpenCL not compiled into this build")
            },
        )
    }

    override fun memoryStats(): EngineMemoryStats {
        val cfg = loaded
        val ctx = synchronized(lock) { handle }.takeIf { it != 0L }?.let {
            runCatching { LlamaBridge.nativeContextSize(it) }.getOrDefault(cfg?.contextSize ?: 0)
        } ?: 0
        val modelBytes = cfg?.modelBytes ?: 0L
        val kvPerToken = LlamaConfigBuilder.kvBytesPerToken(cfg?.kvCacheType ?: "q8_0")
        val kvBytes = kvPerToken * ctx
        return EngineMemoryStats(
            rssMb = PreflightGuard.currentRssMb(),
            modelBytes = modelBytes,
            kvCacheBytes = kvBytes,
            contextTokens = ctx,
            availableRamMb = PreflightGuard.availableRamMb(),
            tokensPerSec = tokensPerSec,
        )
    }
}

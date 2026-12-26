package com.termfold.app.llm

import com.termfold.app.llm.nativebridge.MnnBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Alibaba MNN-LLM backend for `.mnn` model directories carrying `llm_config.json`.
 *
 * The JNI bridge overlays request-time settings (thread count, precision, CPU/OpenCL backend,
 * context size, sampler) on the model's own config, runs `Llm::response` on a worker thread and
 * drains its streamed UTF-8 output through the shared native queue. GPU/Hybrid choices request
 * the OpenCL backend and fall back to CPU with an honest note when no OpenCL runtime exists.
 */
class MnnLlmBackend : LocalEngineBackend {

    override val engine: EngineKind = EngineKind.MNN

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
    private var backendNote: String? = null

    override suspend fun load(config: LoadConfig) {
        withContext(Dispatchers.IO) {
            unload()
            val dir = File(config.modelPath)
            if (!dir.isDirectory) {
                throw IllegalStateException("MNN model directory not found: ${config.modelPath}")
            }
            val baseConfigFile = File(dir, "llm_config.json")
            if (!baseConfigFile.isFile) {
                throw IllegalStateException("MNN model folder is missing llm_config.json: ${config.modelPath}")
            }
            val wantsOpenCl = config.backend == BackendPreference.GPU ||
                config.backend == BackendPreference.HYBRID
            val openCl = if (wantsOpenCl) OpenClRuntime.detectDevice() else null
            val effective = if (wantsOpenCl && openCl?.openClAvailable != true) {
                config.copy(backend = BackendPreference.CPU)
            } else {
                config
            }
            val baseJson = runCatching { baseConfigFile.readText() }.getOrNull()
            val mergedJson = MnnConfigBuilder.buildJson(effective, baseJson)
            val h = try {
                MnnBridge.nativeLoad(dir.absolutePath, mergedJson)
            } catch (t: Throwable) {
                throw IllegalStateException(
                    LocalLlmErrors.fromThrowable(t, "MNN could not load the model.").message,
                    t,
                )
            }
            if (h == 0L) throw IllegalStateException("MNN returned an empty model handle")
            synchronized(lock) {
                handle = h
                loaded = effective
                tokensPerSec = 0.0
                prefillTokensPerSec = 0.0
                decodeTokensPerSec = 0.0
                val usingOpenCl = effective.backend == BackendPreference.GPU ||
                    effective.backend == BackendPreference.HYBRID
                backendLabel = if (usingOpenCl) "MNN OpenCL" else "CPU (SIMD)"
                backendNote = when {
                    wantsOpenCl && openCl?.openClAvailable != true ->
                        (openCl?.note ?: "OpenCL runtime unavailable") + "; CPU fallback"
                    usingOpenCl -> "MNN OpenCL backend"
                    else -> null
                }
            }
        }
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            val old = synchronized(lock) {
                val h = handle
                handle = 0L
                loaded = null
                h
            }
            if (old != 0L) {
                runCatching { MnnBridge.nativeCancel(old) }
                runCatching { MnnBridge.nativeUnload(old) }
            }
            tokensPerSec = 0.0
            prefillTokensPerSec = 0.0
            decodeTokensPerSec = 0.0
            backendLabel = "CPU (SIMD)"
            backendNote = null
        }
    }

    override fun cancel() {
        val h = handle
        if (h != 0L) runCatching { MnnBridge.nativeCancel(h) }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = flow {
        val h = handle
        check(h != 0L) { "No local MNN model is loaded" }
        if (request.imagesBase64.isNotEmpty()) {
            throw IllegalArgumentException("MNN Local Models accepts text/code input only")
        }
        val adapted = OpenAiProtocol.adaptMessages(request)
        val roles = adapted.map {
            when (it.role) {
                "assistant" -> "assistant"
                "system" -> "system"
                else -> "user"
            }
        }.toTypedArray()
        val contents = adapted.map { it.content }.toTypedArray()
        val promptChars = contents.sumOf { it.length }.coerceAtLeast(1)
        val estimatedPromptTokens = (promptChars / 4).coerceAtLeast(1)

        val turnStartNs = System.nanoTime()
        val started = MnnBridge.nativeStart(
            handle = h,
            roles = roles,
            contents = contents,
            maxTokens = request.maxTokens.coerceIn(1, 32_768),
            temperature = request.temperature,
            topP = request.topP,
            topK = request.topK,
            repeatPenalty = request.repeatPenalty,
        )
        if (!started) {
            throw IllegalStateException(
                MnnBridge.nativeLastError(h).ifBlank { "MNN failed to start generation" },
            )
        }

        var firstChunkNs = 0L
        var emitted = 0L
        var cancelledByFlow = false
        try {
            while (true) {
                if (!currentCoroutineContext().isActive) {
                    cancelledByFlow = true
                    runCatching { MnnBridge.nativeCancel(h) }
                    break
                }
                val bytes = MnnBridge.nativeNext(h, 200L) ?: break
                if (bytes.isEmpty()) continue
                val now = System.nanoTime()
                if (firstChunkNs == 0L) {
                    firstChunkNs = now
                    val prefillSec = (firstChunkNs - turnStartNs) / 1_000_000_000.0
                    if (prefillSec > 0.01) {
                        prefillTokensPerSec = estimatedPromptTokens / prefillSec
                    }
                }
                val text = String(bytes, Charsets.UTF_8)
                emitted++
                val decodeSec = (now - firstChunkNs) / 1_000_000_000.0
                if (decodeSec > 0.05 && emitted > 1) {
                    decodeTokensPerSec = (emitted - 1) / decodeSec
                    tokensPerSec = decodeTokensPerSec
                } else if (emitted > 0) {
                    val totalSec = (now - turnStartNs) / 1_000_000_000.0
                    if (totalSec > 0.05) tokensPerSec = emitted / totalSec
                }
                emit(text)
            }
            val error = MnnBridge.nativeLastError(h)
            if (!cancelledByFlow && error.isNotBlank() &&
                !error.contains("cancel", ignoreCase = true)
            ) {
                throw IllegalStateException(error)
            }
        } catch (e: CancellationException) {
            runCatching { MnnBridge.nativeCancel(h) }
            throw e
        }
    }.flowOn(Dispatchers.IO)

    override fun capabilities(): EngineCapabilities {
        val cfg = loaded
        return EngineCapabilities(
            engine = EngineKind.MNN,
            supportsVision = false,
            supportsGpu = true,
            supportsNpu = false,
            supportsOpenCl = true,
            supportsToolPromptAdapter = true,
            contextMin = MnnConfigBuilder.MIN_CONTEXT,
            contextMax = MnnConfigBuilder.MAX_CONTEXT,
            note = buildString {
                append("MNN-LLM .mnn folders · CPU/OpenCL · live backend: $backendLabel")
                append(" · configurable threads/precision · NPU is only available for LiteRT-LM")
                if (!backendNote.isNullOrBlank()) append(" · $backendNote")
                if (cfg?.moeStreaming == true) append(" · MoE disk streaming (mmap)")
            },
        )
    }

    override fun memoryStats(): EngineMemoryStats {
        val cfg = loaded
        val ctx = cfg?.contextSize ?: 0
        val kv = PreflightGuard.defaultKvBytesPerToken(EngineKind.MNN) * ctx
        return EngineMemoryStats(
            rssMb = PreflightGuard.currentRssMb(),
            modelBytes = cfg?.modelBytes ?: 0L,
            kvCacheBytes = kv,
            contextTokens = ctx,
            availableRamMb = PreflightGuard.availableRamMb(),
            tokensPerSec = if (decodeTokensPerSec > 0.0) decodeTokensPerSec else tokensPerSec,
            prefillTokensPerSec = prefillTokensPerSec,
            decodeTokensPerSec = decodeTokensPerSec,
            backendLabel = backendLabel,
            backendNote = backendNote,
            backendReason = BackendReason.from(
                engine = EngineKind.MNN,
                label = backendLabel,
                note = backendNote,
                requested = cfg?.backend,
            ),
            mmprojStatus = LocalRuntimeDiagnostics.mmprojStatus(cfg)?.takeIf { it.isNotBlank() },
        )
    }
}

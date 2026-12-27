package com.termfold.app.llm

import android.util.Base64
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ResponseCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SessionConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Google AI Edge LiteRT-LM backend (`com.google.ai.edge.litertlm:litertlm-android`) for Gemma
 * `.litertlm` packages. Auto/CPU/GPU/NPU backend selection maps to the library's
 * `Backend.CPU`, `Backend.GPU` and `Backend.NPU` implementations; optional image attachments are
 * forwarded as `InputData.Image` for screenshot debugging with vision-capable models.
 */
class LiteRtLmBackend(
    private val nativeLibraryDir: String? = null,
) : LocalEngineBackend {

    override val engine: EngineKind = EngineKind.LITERT_LM

    private val lock = Any()

    @Volatile
    private var engineHandle: Engine? = null

    @Volatile
    private var loaded: LoadConfig? = null

    @Volatile
    private var loadedBackend: BackendPreference = BackendPreference.CPU

    @Volatile
    private var activeSession: com.google.ai.edge.litertlm.Session? = null

    @Volatile
    private var tokensPerSec: Double = 0.0

    @Volatile
    private var prefillTokensPerSec: Double = 0.0

    @Volatile
    private var decodeTokensPerSec: Double = 0.0

    @Volatile
    private var backendLabel: String = LiteRtFallback.CPU_LABEL

    @Volatile
    private var backendNote: String? = null

    override suspend fun load(config: LoadConfig) {
        withContext(Dispatchers.IO) {
            unload()
            if (config.modelPath.isBlank() || !File(config.modelPath).exists()) {
                throw IllegalStateException("LiteRT-LM model file not found: ${config.modelPath}")
            }
            val spec = LiteRtConfigBuilder.build(config)
            val attempts = LiteRtFallback.attempts(
                requested = config.backend,
                effective = spec.backend,
                supportsImages = spec.supportsImages,
            )
            val (created, winner) = try {
                LiteRtFallback.runAttempts(attempts) { attempt ->
                    val backend: Backend = when (attempt.backend) {
                        BackendPreference.GPU -> Backend.GPU()
                        BackendPreference.NPU -> {
                            val dir = nativeLibraryDir?.takeIf { it.isNotBlank() }
                                ?: throw IllegalStateException(
                                    "LiteRT-LM NPU backend needs the app native library directory",
                                )
                            Backend.NPU(dir)
                        }
                        else -> Backend.CPU(spec.threads)
                    }
                    // Vision runs on CPU so screenshot vision works even when the main backend is
                    // GPU/NPU; the CPU fallback retries text-only if the vision CPU backend fails.
                    val visionBackend: Backend? = if (attempt.includeVision) {
                        Backend.CPU(spec.threads.coerceAtMost(4))
                    } else {
                        null
                    }
                    val engineConfig = EngineConfig(
                        spec.modelPath,
                        backend,
                        visionBackend,
                        // Audio is deliberately disabled: the app is text/vision only.
                        null,
                        spec.maxNumTokens,
                        if (attempt.includeVision) 4 else null,
                        spec.cacheDir,
                    )
                    val engine = Engine(engineConfig)
                    try {
                        engine.initialize()
                    } catch (t: Throwable) {
                        // Always close a failed GPU/vision engine before retrying a fresh config.
                        runCatching { engine.close() }
                        throw t
                    }
                    engine
                }
            } catch (t: Throwable) {
                throw IllegalStateException(
                    LocalLlmErrors.fromThrowable(t, "LiteRT-LM failed to initialize the model.").message,
                    t,
                )
            }
            synchronized(lock) {
                engineHandle = created
                loaded = config
                loadedBackend = winner.backend
                tokensPerSec = 0.0
                prefillTokensPerSec = 0.0
                decodeTokensPerSec = 0.0
                backendLabel = winner.label
                backendNote = winner.note
            }
        }
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            val previous = synchronized(lock) {
                val old = engineHandle
                engineHandle = null
                loaded = null
                old
            }
            activeSession?.let { session ->
                runCatching { session.cancelProcess() }
                runCatching { session.close() }
            }
            activeSession = null
            if (previous != null) {
                runCatching { previous.close() }
            }
            tokensPerSec = 0.0
            prefillTokensPerSec = 0.0
            decodeTokensPerSec = 0.0
            backendLabel = LiteRtFallback.CPU_LABEL
            backendNote = null
        }
    }

    override fun cancel() {
        activeSession?.let { session -> runCatching { session.cancelProcess() } }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = channelFlow {
        val eng = engineHandle
        check(eng != null) { "No local LiteRT-LM model is loaded" }
        val cfg = loaded
        val adapted = OpenAiProtocol.adaptMessages(request)
        val enableThinking = request.enableThinking ?: cfg?.thinkingMode ?: false
        val prompt = OpenAiProtocol.adaptThinkingPrompt(
            prompt = OpenAiProtocol.toSinglePrompt(adapted, cfg?.modelPath.orEmpty()),
            enableThinking = enableThinking,
            modelHint = "${cfg?.modelName.orEmpty()} ${cfg?.modelId.orEmpty()} ${cfg?.modelPath.orEmpty()}",
        )
        val startsInsideThink = enableThinking && OpenAiProtocol.promptEndsInOpenThink(prompt)
        val inputs = ArrayList<InputData>()
        for (encoded in request.imagesBase64) {
            val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                inputs += InputData.Image(bytes)
            }
        }
        inputs += InputData.Text(prompt)

        val seed = if (request.seed >= 0) request.seed else (System.currentTimeMillis() and 0x7fffffff).toInt()
        val sampler = SamplerConfig(
            request.topK.coerceAtLeast(0),
            request.topP.toDouble().coerceIn(0.01, 1.0),
            request.temperature.toDouble().coerceAtLeast(0.0),
            seed,
        )
        val session = try {
            withContext(Dispatchers.IO) {
                eng.createSession(SessionConfig(sampler))
            }
        } catch (t: Throwable) {
            throw IllegalStateException(
                LocalLlmErrors.fromThrowable(t, "LiteRT-LM could not create a session.").message,
                t,
            )
        }
        activeSession = session
        if (startsInsideThink) send("<think>")

        val finished = AtomicBoolean(false)
        val turnStartNs = AtomicLong(System.nanoTime())
        val firstTokenNs = AtomicLong(0L)
        val emitted = AtomicLong(0L)
        val estimatedPromptTokens = (prompt.length / 4).coerceAtLeast(1)
        val callback = object : ResponseCallback {
            override fun onNext(response: String) {
                if (response.isNotEmpty()) {
                    val now = System.nanoTime()
                    val count = emitted.incrementAndGet()
                    val first = firstTokenNs.get()
                    if (first == 0L && firstTokenNs.compareAndSet(0L, now)) {
                        val prefillSec = (now - turnStartNs.get()) / 1_000_000_000.0
                        if (prefillSec > 0.01) {
                            prefillTokensPerSec = estimatedPromptTokens / prefillSec
                        }
                    } else {
                        val decodeSec = (now - firstTokenNs.get()) / 1_000_000_000.0
                        if (decodeSec > 0.05 && count > 1) {
                            decodeTokensPerSec = (count - 1) / decodeSec
                            tokensPerSec = decodeTokensPerSec
                        } else {
                            val totalSec = (now - turnStartNs.get()) / 1_000_000_000.0
                            if (totalSec > 0.05) tokensPerSec = count / totalSec
                        }
                    }
                    trySendBlocking(response)
                }
            }

            override fun onDone() {
                finished.set(true)
                close()
            }

            override fun onError(error: Throwable) {
                finished.set(true)
                close(error)
            }
        }

        val streamJob = launch(Dispatchers.IO) {
            try {
                turnStartNs.set(System.nanoTime())
                session.generateContentStream(inputs, callback)
                if (!finished.get()) {
                    finished.set(true)
                    close()
                }
            } catch (t: Throwable) {
                if (!finished.get()) {
                    finished.set(true)
                    close(t)
                }
            }
        }
        try {
            awaitClose { runCatching { session.cancelProcess() } }
        } finally {
            runCatching { session.cancelProcess() }
            withTimeoutOrNull(2_000) { streamJob.join() }
            runCatching { session.close() }
            if (activeSession === session) activeSession = null
        }
    }

    override fun capabilities(): EngineCapabilities {
        val cfg = loaded
        val vision = !cfg?.mmprojPath.isNullOrBlank()
        return EngineCapabilities(
            engine = EngineKind.LITERT_LM,
            supportsVision = vision,
            supportsGpu = true,
            supportsNpu = true,
            supportsOpenCl = false,
            supportsToolPromptAdapter = true,
            contextMin = LiteRtConfigBuilder.MIN_CONTEXT,
            contextMax = LiteRtConfigBuilder.MAX_CONTEXT,
            note = buildString {
                append("LiteRT-LM .litertlm · live backend: $backendLabel")
                append(
                    if (vision) " · screenshot vision via InputData.Image (+mmproj)"
                    else " · text-only (enable +mmproj for screenshot vision)",
                )
                if (!backendNote.isNullOrBlank()) append(" · $backendNote")
            },
        )
    }

    override fun memoryStats(): EngineMemoryStats {
        val cfg = loaded
        val ctx = cfg?.contextSize ?: 0
        val kv = PreflightGuard.defaultKvBytesPerToken(EngineKind.LITERT_LM) * ctx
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
                engine = EngineKind.LITERT_LM,
                label = backendLabel,
                note = backendNote,
                requested = cfg?.backend,
            ),
            mmprojStatus = LocalRuntimeDiagnostics.mmprojStatus(cfg)?.takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Ordered backend attempts for LiteRT-LM. Auto prefers GPU and retries a fresh CPU config when
 * GPU initialization fails; explicit CPU always forces every sub-backend to CPU/disabled. If
 * the CPU vision backend fails, a final text-only (no vision/audio) CPU attempt is made.
 */
internal data class LiteRtAttempt(
    val backend: BackendPreference,
    val includeVision: Boolean,
    val label: String,
    val note: String?,
)

internal object LiteRtFallback {
    const val CPU_LABEL = "LiteRT-LM · CPU"
    const val GPU_LABEL = "LiteRT-LM · GPU"
    const val NPU_LABEL = "LiteRT-LM · NPU"
    const val TEXT_ONLY_NOTE = "CPU (text-only fallback)"
    const val AUTO_FALLBACK_NOTE = "Auto GPU unavailable — CPU fallback"
    const val GPU_NOTE = "LiteRT-LM GPU accelerator active"
    const val NPU_NOTE = "LiteRT-LM NPU / accelerator active"

    fun attempts(
        requested: BackendPreference,
        @Suppress("UNUSED_PARAMETER") effective: BackendPreference,
        supportsImages: Boolean,
    ): List<LiteRtAttempt> {
        val cpuAttempts = if (supportsImages) {
            listOf(
                LiteRtAttempt(BackendPreference.CPU, includeVision = true, label = CPU_LABEL, note = null),
                LiteRtAttempt(BackendPreference.CPU, includeVision = false, label = CPU_LABEL, note = TEXT_ONLY_NOTE),
            )
        } else {
            listOf(LiteRtAttempt(BackendPreference.CPU, includeVision = false, label = CPU_LABEL, note = null))
        }
        return when (requested) {
            BackendPreference.AUTO -> {
                val gpu = LiteRtAttempt(
                    BackendPreference.GPU,
                    includeVision = supportsImages,
                    label = GPU_LABEL,
                    note = GPU_NOTE,
                )
                val cpuFallbacks = cpuAttempts.map { attempt ->
                    attempt.copy(
                        note = if (!attempt.includeVision && supportsImages) {
                            TEXT_ONLY_NOTE
                        } else {
                            AUTO_FALLBACK_NOTE
                        },
                    )
                }
                listOf(gpu) + cpuFallbacks
            }
            BackendPreference.GPU, BackendPreference.HYBRID -> listOf(
                LiteRtAttempt(
                    BackendPreference.GPU,
                    includeVision = supportsImages,
                    label = GPU_LABEL,
                    note = GPU_NOTE,
                ),
            )
            BackendPreference.CPU -> cpuAttempts
            BackendPreference.NPU -> listOf(
                LiteRtAttempt(
                    BackendPreference.NPU,
                    includeVision = supportsImages,
                    label = NPU_LABEL,
                    note = NPU_NOTE,
                ),
            )
        }
    }

    /** Runs attempts in order until one initializes, rethrowing the last failure. */
    fun <T> runAttempts(
        attempts: List<LiteRtAttempt>,
        create: (LiteRtAttempt) -> T,
    ): Pair<T, LiteRtAttempt> {
        require(attempts.isNotEmpty()) { "LiteRT-LM has no backend attempt" }
        var lastError: Throwable? = null
        for (attempt in attempts) {
            try {
                return create(attempt) to attempt
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("LiteRT-LM could not initialize the model.")
    }
}


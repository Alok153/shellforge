package com.termfold.app.llm

import android.os.Process
import android.util.Base64
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Google AI Edge LiteRT-LM backend (`com.google.ai.edge.litertlm:litertlm-android:0.21.0`) for
 * Gemma `.litertlm` packages. Vision is strictly opt-in and never silently uses a CPU sub-backend:
 * GPU vision uses `Backend.GPU`, while CPU/NPU and unchecked-vision loads always set both
 * `visionBackend` and `audioBackend` to null.
 */
class LiteRtLmBackend(
    private val nativeLibraryDir: String? = null,
    cacheDir: String,
) : LocalEngineBackend {

    /** Always an app-private cache directory; LiteRT-LM must never write to shared storage. */
    private val appCacheDir: String = File(cacheDir)
        .apply { mkdirs() }
        .absolutePath

    override val engine: EngineKind = EngineKind.LITERT_LM

    private val lock = Any()

    @Volatile
    private var engineHandle: Engine? = null

    @Volatile
    private var loaded: LoadConfig? = null

    @Volatile
    private var loadedBackend: BackendPreference = BackendPreference.CPU

    @Volatile
    private var activeConversation: Conversation? = null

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
                    createInitializedEngine(spec, attempt)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val failure = t as? LiteRtAttemptsException
                val diagnostics = buildString {
                    if (failure != null) {
                        failure.failures.forEachIndexed { index, item ->
                            if (index > 0) append('\n')
                            append("Backend attempt [").append(item.attempt.label)
                            if (item.attempt.includeVision) append(" · vision GPU")
                            append("] ")
                            append(item.error.message?.takeIf { it.isNotBlank() }
                                ?: item.error.javaClass.simpleName)
                        }
                    } else {
                        append(t.message ?: t.javaClass.simpleName)
                    }
                    val logcat = LiteRtLogcat.capture()
                    if (logcat.isNotBlank()) {
                        append('\n').append(LiteRtLogcat.HEADER).append('\n').append(logcat)
                    }
                }
                throw LiteRtInitializationException(
                    "LiteRT-LM failed to initialize the model.",
                    diagnostics,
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

    /**
     * Builds and initializes one LiteRT-LM engine for [attempt]. When GPU initialization fails
     * with `maxNumTokens > 4096`, retries once at 4096. Never closes a failed engine handle:
     * LiteRT-LM 0.21 can crash or corrupt state if `close()` runs after a failed `initialize()`.
     */
    @OptIn(ExperimentalApi::class)
    private fun createInitializedEngine(
        spec: LiteRtEngineSpec,
        attempt: LiteRtAttempt,
    ): Engine {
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
        // Only GPU vision is allowed; CPU always stays text-only with no CPU vision sub-backend.
        val visionBackend: Backend? = if (
            attempt.includeVision && attempt.backend == BackendPreference.GPU
        ) {
            Backend.GPU()
        } else {
            null
        }
        val enableSpeculative = spec.speculativeDecoding &&
            attempt.backend == BackendPreference.GPU
        ExperimentalFlags.enableSpeculativeDecoding = enableSpeculative
        val speculativeConfig = if (enableSpeculative) {
            SpeculativeDecodingConfig(SpeculativeDecodingMode.ON)
        } else {
            null
        }
        val budgets = LiteRtFallback.tokenBudgets(attempt, spec.maxNumTokens)
        val failures = ArrayList<Pair<Int, Throwable>>()
        for (budget in budgets) {
            try {
                val engineConfig = EngineConfig(
                    spec.modelPath,
                    backend,
                    visionBackend,
                    // Audio is deliberately disabled: the app is text/vision only.
                    null,
                    budget,
                    if (attempt.includeVision) 4 else null,
                    appCacheDir,
                    null,
                    speculativeConfig,
                )
                val engine = Engine(engineConfig)
                engine.initialize()
                return engine
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failures += budget to t
            }
        }
        if (failures.size == 1) throw failures.first().second
        val last = failures.last().second
        throw LiteRtTokenBudgetException(
            failures.map { (budget, error) ->
                budget to (error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName)
            },
            last,
        )
    }

    override suspend fun unload() {
        withContext(Dispatchers.IO) {
            val previous = synchronized(lock) {
                val old = engineHandle
                engineHandle = null
                loaded = null
                old
            }
            val previousConversation = activeConversation
            activeConversation = null
            previousConversation?.let { conversation ->
                runCatching { if (conversation.isAlive) conversation.cancelProcess() }
                runCatching { if (conversation.isAlive) conversation.close() }
            }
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
        activeConversation?.let { conversation ->
            runCatching { if (conversation.isAlive) conversation.cancelProcess() }
        }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = channelFlow {
        val eng = engineHandle
        check(eng != null) { "No local LiteRT-LM model is loaded" }
        val cfg = loaded
        val enableThinking = request.enableThinking ?: cfg?.thinkingMode ?: false
        val plan = LiteRtConversationPlanner.plan(
            request,
            modelHint = listOfNotNull(
                request.model,
                cfg?.modelName,
                cfg?.modelId,
                cfg?.modelPath,
            ).joinToString(" "),
        )
        val seed = if (request.seed >= 0) request.seed else (System.currentTimeMillis() and 0x7fffffff).toInt()
        val topP = request.topP.toDouble().let { if (it.isFinite()) it.coerceIn(0.0, 1.0) else 0.95 }
        val temperature = request.temperature.toDouble().let { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.7 }
        val sampler = SamplerConfig(
            topK = request.topK.coerceAtLeast(1),
            topP = topP,
            temperature = temperature,
            seed = seed,
        )
        val extraContext = mapOf<String, Any>("enable_thinking" to enableThinking)
        val maxOutputToken = request.maxTokens.coerceAtLeast(1)
        val thinkingConfig = ThinkingConfig(enableThinking = enableThinking)
        val systemInstruction = plan.systemInstruction?.let { text ->
            Contents.of(Content.Text(text))
        }
        val initialMessages = plan.history.map { message ->
            val contents = Contents.of(Content.Text(message.content))
            if (message.role == "assistant") Message.model(contents) else Message.user(contents)
        }
        val imageBytes = request.imagesBase64.mapNotNull { encoded ->
            runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }
        val userText = plan.userText.ifEmpty { if (imageBytes.isEmpty()) " " else "" }
        val userContents = if (imageBytes.isEmpty()) {
            Contents.of(Content.Text(userText))
        } else {
            val parts = ArrayList<Content>(imageBytes.size + 1)
            if (userText.isNotEmpty()) parts += Content.Text(userText)
            imageBytes.forEach { parts += Content.ImageBytes(it) }
            Contents.of(parts)
        }
        val conversation = try {
            withContext(Dispatchers.IO) {
                eng.createConversation(
                    ConversationConfig(
                        systemInstruction = systemInstruction,
                        initialMessages = initialMessages,
                        samplerConfig = sampler,
                        extraContext = extraContext,
                        maxOutputToken = maxOutputToken,
                        thinkingConfig = thinkingConfig,
                    ),
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val failure = LiteRtGenerationDiagnostics.failure(t)
            runCatching { Log.e(TAG, "LiteRT-LM createConversation failed: $t", t) }
            throw failure
        }
        activeConversation = conversation
        val accumulator = LiteRtReplyAccumulator(enableThinking)
        val turnStartNs = AtomicLong(System.nanoTime())
        val decodeMeter = DecodeRateMeter()
        val estimatedPromptTokens = (plan.promptChars / 4).coerceAtLeast(1)
        var completed = false
        try {
            withContext(Dispatchers.IO) {
                LiteRtStreamBridge.run(
                    accumulator = accumulator,
                    emit = { piece ->
                        if (piece.isNotEmpty()) {
                            val now = System.nanoTime()
                            val count = decodeMeter.tokenCount + 1L
                            if (count == 1L) {
                                val prefillSec = (now - turnStartNs.get()) / 1_000_000_000.0
                                if (prefillSec > 0.01) {
                                    prefillTokensPerSec = estimatedPromptTokens / prefillSec
                                }
                            }
                            val rate = decodeMeter.onToken(now)
                            if (rate > 0.0) {
                                decodeTokensPerSec = rate
                                tokensPerSec = rate
                            }
                            trySendBlocking(piece)
                        }
                    },
                    cancel = {
                        runCatching {
                            if (conversation.isAlive) conversation.cancelProcess()
                        }
                    },
                    start = { callback ->
                        @Suppress("DEPRECATION")
                        conversation.sendMessageAsync(
                            contents = userContents,
                            callback = callback,
                            extraContext = extraContext,
                            maxOutputToken = maxOutputToken,
                            thinkingConfig = thinkingConfig,
                        )
                    },
                )
            }
            if (accumulator.usedThoughtFallback) {
                runCatching {
                    Log.w(TAG, "LiteRT-LM thought-only turn with thinking OFF: surfaced thought text as content")
                }
            }
            completed = true
        } catch (t: Throwable) {
            if (t is CancellationException && !currentCoroutineContext().isActive) throw t
            val failure = LiteRtGenerationDiagnostics.failure(t)
            runCatching { Log.e(TAG, "LiteRT-LM generation failed: $t", t) }
            throw failure
        } finally {
            if (activeConversation === conversation) activeConversation = null
            if (!completed) {
                runCatching { if (conversation.isAlive) conversation.cancelProcess() }
            }
            runCatching { if (conversation.isAlive) conversation.close() }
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
                append(if (vision) " · vision enabled" else " · text-only")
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

    private companion object {
        const val TAG = "LiteRtLmBackend"
    }
}

/** Init failure carrying both primary GPU and CPU fallback errors plus logcat diagnostics. */
internal class LiteRtInitializationException(
    message: String,
    override val diagnostics: String,
) : IllegalStateException(message), DiagnosticThrowable

/** GPU token-budget retry failure keeping the original >4096 error alongside the 4096 retry. */
internal class LiteRtTokenBudgetException(
    val failures: List<Pair<Int, String>>,
    cause: Throwable,
) : IllegalStateException(
    failures.joinToString("; ") { (budget, message) ->
        "maxNumTokens=$budget: $message"
    },
    cause,
)

/**
 * Ordered backend attempts for LiteRT-LM. Auto prefers GPU, optionally retries full GPU
 * text-only (no vision sub-backend) when vision was requested, then falls back to CPU. CPU and
 * NPU never enable vision/audio sub-backends. Explicit GPU/Hybrid never silently falls back to
 * CPU.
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
    const val TEXT_ONLY_NOTE = "GPU text-only retry (vision unavailable)"
    const val AUTO_FALLBACK_NOTE = "Auto GPU unavailable — CPU fallback"
    const val GPU_NOTE = "LiteRT-LM GPU accelerator active"
    const val NPU_NOTE = "LiteRT-LM NPU / accelerator active"
    const val RETRY_MAX_NUM_TOKENS = 4096

    fun attempts(
        requested: BackendPreference,
        @Suppress("UNUSED_PARAMETER") effective: BackendPreference,
        supportsImages: Boolean,
    ): List<LiteRtAttempt> {
        val gpuVision = LiteRtAttempt(
            backend = BackendPreference.GPU,
            includeVision = supportsImages,
            label = GPU_LABEL,
            note = GPU_NOTE,
        )
        val gpuTextOnly = LiteRtAttempt(
            backend = BackendPreference.GPU,
            includeVision = false,
            label = GPU_LABEL,
            note = TEXT_ONLY_NOTE,
        )
        val cpu = LiteRtAttempt(
            backend = BackendPreference.CPU,
            includeVision = false,
            label = CPU_LABEL,
            note = if (requested == BackendPreference.AUTO) AUTO_FALLBACK_NOTE else null,
        )
        return when (requested) {
            BackendPreference.AUTO -> buildList {
                add(gpuVision)
                if (supportsImages) add(gpuTextOnly)
                add(cpu)
            }
            BackendPreference.GPU, BackendPreference.HYBRID -> buildList {
                add(gpuVision)
                if (supportsImages) add(gpuTextOnly)
            }
            BackendPreference.CPU -> listOf(
                LiteRtAttempt(BackendPreference.CPU, false, CPU_LABEL, null),
            )
            BackendPreference.NPU -> listOf(
                LiteRtAttempt(BackendPreference.NPU, false, NPU_LABEL, NPU_NOTE),
            )
        }
    }

    /** GPU failures above the 4096 default retry exactly once at 4096 tokens. */
    fun tokenBudgets(attempt: LiteRtAttempt, maxNumTokens: Int): List<Int> {
        val requested = maxNumTokens.coerceIn(
            LiteRtConfigBuilder.MIN_CONTEXT,
            LiteRtConfigBuilder.MAX_CONTEXT,
        )
        return if (
            attempt.backend == BackendPreference.GPU &&
            requested > RETRY_MAX_NUM_TOKENS
        ) {
            listOf(requested, RETRY_MAX_NUM_TOKENS)
        } else {
            listOf(requested)
        }
    }

    /** Runs attempts in order until one initializes, preserving every failure on total failure. */
    fun <T> runAttempts(
        attempts: List<LiteRtAttempt>,
        create: (LiteRtAttempt) -> T,
    ): Pair<T, LiteRtAttempt> {
        require(attempts.isNotEmpty()) { "LiteRT-LM has no backend attempt" }
        val failures = ArrayList<LiteRtAttemptFailure>()
        for (attempt in attempts) {
            try {
                return create(attempt) to attempt
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failures += LiteRtAttemptFailure(attempt, t)
            }
        }
        throw LiteRtAttemptsException(failures)
    }
}

internal data class LiteRtAttemptFailure(
    val attempt: LiteRtAttempt,
    val error: Throwable,
)

internal class LiteRtAttemptsException(
    val failures: List<LiteRtAttemptFailure>,
) : IllegalStateException(
    failures.joinToString("; ") { failure ->
        "${failure.attempt.label}: ${
            failure.error.message?.takeIf { it.isNotBlank() }
                ?: failure.error.javaClass.simpleName
        }"
    },
)

/** Captures the current-process LiteRT/OpenCL/Adreno logcat tail for Error details. */
internal object LiteRtLogcat {
    const val HEADER = "Logcat (LiteRT|litert|tflite|OpenCL|Adreno):"
    private val INTERESTING = Regex("LiteRT|litert|tflite|OpenCL|Adreno", RegexOption.IGNORE_CASE)
    private const val MAX_LINES = 40

    fun filter(raw: String): String {
        if (raw.isBlank()) return ""
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
        val matching = lines.filter { INTERESTING.containsMatchIn(it) }
        val selected = if (matching.isNotEmpty()) matching else lines
        return selected.takeLast(MAX_LINES).joinToString("\n")
    }

    fun capture(pid: Int = Process.myPid()): String = runCatching {
        val process = ProcessBuilder(
            "logcat",
            "-d",
            "--pid=$pid",
            "-t",
            "40",
        ).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(600, TimeUnit.MILLISECONDS)) {
                process.destroy()
                return@runCatching ""
            }
            val raw = process.inputStream.bufferedReader().use { it.readText() }
            filter(raw)
        } finally {
            runCatching { process.destroy() }
        }
    }.getOrDefault("")
}

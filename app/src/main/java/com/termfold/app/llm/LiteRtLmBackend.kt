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
 * Google AI Edge LiteRT-LM backend (`com.google.ai.edge.litertlm:litertlm-android`) for Gemma 4
 * `.litertlm` / `.task` packages. Auto/CPU/GPU/NPU backend selection maps to the library's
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
    private var activeSession: com.google.ai.edge.litertlm.Session? = null

    @Volatile
    private var tokensPerSec: Double = 0.0

    override suspend fun load(config: LoadConfig) {
        withContext(Dispatchers.IO) {
            unload()
            if (config.modelPath.isBlank() || !File(config.modelPath).exists()) {
                throw IllegalStateException("LiteRT-LM model file not found: ${config.modelPath}")
            }
            val spec = LiteRtConfigBuilder.build(config)
            val backend: Backend = when (spec.backend) {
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
            // Vision runs on CPU so image attachments still work when the LLM backend is GPU/NPU.
            val visionBackend: Backend? = if (spec.supportsImages) {
                Backend.CPU(spec.threads.coerceAtMost(4))
            } else {
                null
            }
            val engineConfig = EngineConfig(
                spec.modelPath,
                backend,
                visionBackend,
                null,
                spec.maxNumTokens,
                if (spec.supportsImages) 4 else null,
                spec.cacheDir,
            )
            val created = Engine(engineConfig)
            try {
                created.initialize()
            } catch (t: Throwable) {
                runCatching { created.close() }
                throw IllegalStateException(
                    t.message ?: "LiteRT-LM failed to initialize ${config.modelPath}",
                    t,
                )
            }
            synchronized(lock) {
                engineHandle = created
                loaded = config
                tokensPerSec = 0.0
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
        val prompt = OpenAiProtocol.toSinglePrompt(adapted, cfg?.modelPath.orEmpty())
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
            throw IllegalStateException(t.message ?: "LiteRT-LM could not create a session", t)
        }
        activeSession = session

        val finished = AtomicBoolean(false)
        val turnStartNs = System.nanoTime()
        val emitted = AtomicLong(0L)
        val callback = object : ResponseCallback {
            override fun onNext(response: String) {
                if (response.isNotEmpty()) {
                    val count = emitted.incrementAndGet()
                    val elapsedSec = (System.nanoTime() - turnStartNs) / 1_000_000_000.0
                    if (elapsedSec > 0.05) tokensPerSec = count / elapsedSec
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
                append("Gemma 4 .litertlm/.task · backend ${cfg?.backend?.label ?: "Auto"}")
                append(
                    if (vision) " · screenshot vision via InputData.Image (+mmproj)"
                    else " · text-only (enable +mmproj for screenshot vision)",
                )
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
            tokensPerSec = tokensPerSec,
        )
    }
}

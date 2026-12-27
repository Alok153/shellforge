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
import org.json.JSONObject
import java.io.File

/** Zero-copy POSIX symlink layout for the app-private MNN runtime config directory. */
object MnnRuntimeLayout {
    /**
     * Links every regular sibling file in [modelDir] except `config.json` into [runtimeDir]
     * using POSIX symlinks (`android.system.Os.symlink` on Android; NIO fallback on JVM tests).
     * Returns the linked filenames in sorted order.
     */
    fun prepareSymlinks(
        modelDir: File,
        runtimeDir: File,
        linker: (targetPath: String, linkPath: String) -> Unit = ::defaultSymlink,
    ): List<String> {
        runtimeDir.mkdirs()
        val sources = modelDir.listFiles()
            ?.filter { it.isFile && it.name != "config.json" }
            ?.sortedBy { it.name }
            .orEmpty()
        val wanted = sources.map { it.name }.toSet()
        // Drop stale links left over from a previous model revision.
        runtimeDir.listFiles()?.forEach { existing ->
            if (existing.name != "config.json" && existing.name !in wanted) {
                runCatching { existing.delete() }
            }
        }
        val linked = ArrayList<String>()
        for (source in sources) {
            val link = File(runtimeDir, source.name)
            if (link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) {
                val matches = runCatching {
                    java.nio.file.Files.readSymbolicLink(link.toPath()).toString() == source.absolutePath
                }.getOrDefault(false)
                if (matches) {
                    linked += source.name
                    continue
                }
                runCatching { link.delete() }
            }
            linker(source.absolutePath, link.absolutePath)
            linked += source.name
        }
        return linked
    }

    private fun defaultSymlink(targetPath: String, linkPath: String) {
        val osResult = runCatching { android.system.Os.symlink(targetPath, linkPath) }
        if (osResult.isSuccess) return
        val androidFailure = osResult.exceptionOrNull()
        try {
            java.nio.file.Files.createSymbolicLink(
                java.nio.file.Paths.get(linkPath),
                java.nio.file.Paths.get(targetPath),
            )
        } catch (nio: Throwable) {
            // On Android, surface the real Os.symlink error (permission/filesystem) instead of NIO.
            throw androidFailure ?: nio
        }
    }
}

/**
 * Alibaba MNN-LLM backend for `.mnn` model directories carrying `llm_config.json`.
 *
 * The JNI bridge overlays request-time settings (thread count, precision, CPU/OpenCL backend,
 * context size, sampler) on the model's own config, runs `Llm::response` on a worker thread and
 * drains its streamed UTF-8 output through the shared native queue. GPU/Hybrid choices request
 * the OpenCL backend and fall back to CPU with an honest note when no OpenCL runtime exists.
 */
class MnnLlmBackend(
    private val appCacheDir: File? = null,
) : LocalEngineBackend {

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
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    reason = "MNN model directory not found: ${config.modelPath}",
                    includeLogcat = false,
                )
                throw MnnLoadException("MNN model directory not found: ${config.modelPath}", details)
            }
            val validation = MnnBundleValidator.validate(dir)
            if (!validation.valid) {
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    reason = validation.summary,
                    includeLogcat = true,
                )
                throw MnnLoadException(
                    "MNN model folder is incomplete: ${validation.summary}",
                    details,
                )
            }
            val wantsOpenCl = config.backend == BackendPreference.GPU ||
                config.backend == BackendPreference.HYBRID
            val openCl = if (wantsOpenCl) OpenClRuntime.detectDevice() else null
            val effective = if (wantsOpenCl && openCl?.openClAvailable != true) {
                config.copy(backend = BackendPreference.CPU)
            } else {
                config
            }
            val cacheRoot = appCacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
            val modelKey = LocalModelStore.sanitize(config.modelId.ifBlank { dir.name })
            val runtimeDir = File(File(cacheRoot, "mnn_runtime"), modelKey).apply { mkdirs() }
            val tmpDir = File(File(cacheRoot, "mnn_tmp"), modelKey).apply { mkdirs() }

            // Symlink every sibling file (model, weight, tokenizer.mtok, llm_config.json, ...)
            // into the app-private runtime directory except config.json, which we write fresh.
            // Symlinks are zero-copy POSIX links, so large .mnn/.weight files are not duplicated.
            runCatching {
                MnnRuntimeLayout.prepareSymlinks(modelDir = dir, runtimeDir = runtimeDir)
            }.onFailure { error ->
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    runtimeDir = runtimeDir,
                    reason = "Could not create MNN runtime symlinks: ${error.message}",
                    includeLogcat = true,
                )
                throw MnnLoadException(
                    "MNN could not prepare runtime directory: ${error.javaClass.simpleName}",
                    details,
                    error,
                )
            }

            // Merge the bundle's original config.json (and llm_config.json only as fill-in
            // defaults) then override only tmp_path/backend_type/precision/use_mmap so model
            // path fields such as llm_model/llm_weight/llm_config/tokenizer_file stay intact.
            val configJson = runCatching { JSONObject(validation.configFile.readText()) }.getOrNull()
            val llmJson = runCatching { JSONObject(validation.llmConfigFile.readText()) }.getOrNull()
            val base = JSONObject()
            llmJson?.keys()?.forEach { key -> base.put(key, llmJson.opt(key)) }
            configJson?.keys()?.forEach { key -> base.put(key, configJson.opt(key)) }
            val runtimeJson = MnnConfigBuilder.buildRuntime(
                config = effective,
                baseConfigJson = base.toString(),
                validation = validation,
                runtimeDir = runtimeDir,
                tmpDir = tmpDir,
            )
            val runtimeText = runtimeJson.toString(2)
            val runtimeConfigFile = MnnConfigBuilder.runtimeConfigFile(runtimeDir)
            runCatching {
                LocalModelStore.writeTextAtomic(runtimeConfigFile, runtimeText)
            }.getOrElse { error ->
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    runtimeDir = runtimeDir,
                    reason = "Could not write MNN runtime config: ${runtimeConfigFile.absolutePath}",
                    generatedConfig = runtimeText,
                    includeLogcat = true,
                )
                throw MnnLoadException(
                    "MNN could not write runtime config: ${error.javaClass.simpleName}",
                    details,
                    error,
                )
            }
            val h = try {
                // Pass the exact runtime config.json file path (never the directory) so MNN
                // createLLM reads config.json and resolves sibling paths via the symlinks.
                MnnBridge.nativeLoad(runtimeConfigFile.absolutePath, runtimeText)
            } catch (t: Throwable) {
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    runtimeDir = runtimeDir,
                    reason = t.message,
                    generatedConfig = runtimeText,
                    includeLogcat = true,
                )
                throw MnnLoadException(
                    "MNN could not load the model: ${t.javaClass.simpleName}",
                    details,
                    t,
                )
            }
            if (h == 0L) {
                val details = MnnDiagnostics.failureDetails(
                    modelDir = dir,
                    runtimeDir = runtimeDir,
                    reason = "MNN returned an empty model handle",
                    generatedConfig = runtimeText,
                    includeLogcat = true,
                )
                throw MnnLoadException("MNN load failed: empty model handle", details)
            }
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
        val modelHint = listOfNotNull(
            request.model,
            loaded?.modelName,
            loaded?.modelId,
            loaded?.modelPath,
        ).joinToString(" ")
        val adapted = OpenAiProtocol.adaptMessages(request, modelHint)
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

        val decodeMeter = DecodeRateMeter()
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
                val tokenCount = decodeMeter.tokenCount + 1L
                if (tokenCount == 1L) {
                    val prefillSec = (now - turnStartNs) / 1_000_000_000.0
                    if (prefillSec > 0.01) {
                        prefillTokensPerSec = estimatedPromptTokens / prefillSec
                    }
                }
                val rate = decodeMeter.onToken(now)
                if (rate > 0.0) {
                    decodeTokensPerSec = rate
                    tokensPerSec = rate
                }
                val text = String(bytes, Charsets.UTF_8)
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

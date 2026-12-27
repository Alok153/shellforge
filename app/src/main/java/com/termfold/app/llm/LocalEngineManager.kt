package com.termfold.app.llm

import android.content.Context
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Owns the single active native backend inside the isolated `:local_llm` process and serializes
 * load/unload against generation. Only one model is resident at a time (mobile RAM constraint).
 */
class LocalEngineManager(private val context: Context) {

    private val generationMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var backend: LocalEngineBackend? = null

    @Volatile
    private var loadedConfig: LoadConfig? = null

    @Volatile
    private var lastGenerationError: LocalLlmError? = null

    val currentConfig: LoadConfig? get() = loadedConfig
    val currentBackend: LocalEngineBackend? get() = backend

    /**
     * Checks the real availMem/storage rule before touching native memory. Returns the preflight
     * result so callers can show the exact block reason.
     */
    fun preflightFor(config: LoadConfig): PreflightResult {
        val modelFile = File(config.modelPath)
        val bytes = config.modelBytes.takeIf { it > 0 } ?: modelFile.length()
        val storagePath = modelFile.parentFile
            ?.takeIf { it.canWrite() || PreflightGuard.isForgeFactoryPath(it) }
            ?: context.filesDir
        val result = PreflightGuard.preflight(
            context = context,
            modelBytes = bytes,
            contextSize = config.contextSize,
            engine = config.engine,
            storagePath = storagePath,
            moeStreaming = config.moeStreaming,
        )
        return result
    }

    /** Loads [config]. Throws on preflight failure or native load failure; previous model unloaded. */
    suspend fun load(config: LoadConfig): PreflightResult {
        val checked = preflightFor(config)
        if (!checked.canLoad) {
            throw IllegalStateException(checked.blockReason ?: "Not enough memory to load this model")
        }
        backend?.cancel()
        return generationMutex.withLock {
            unloadInternal()
            val created: LocalEngineBackend = when (config.engine) {
                EngineKind.LLAMA_CPP -> LlamaCppBackend(context.applicationInfo.nativeLibraryDir)
                EngineKind.LITERT_LM -> LiteRtLmBackend(
                    nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
                    cacheDir = LocalModelStore.liteRtCacheDir(context),
                )
                EngineKind.MNN -> MnnLlmBackend(context.cacheDir)
            }
            created.load(config)
            synchronized(stateLock) {
                backend = created
                loadedConfig = config
                lastGenerationError = null
            }
            checked
        }
    }

    suspend fun unload() {
        backend?.cancel()
        generationMutex.withLock {
            unloadInternal()
        }
    }

    private suspend fun unloadInternal() {
        val old = synchronized(stateLock) {
            val b = backend
            backend = null
            loadedConfig = null
            b
        }
        if (old != null) {
            runCatching { old.unload() }
                .onFailure {
                    lastGenerationError = LocalLlmErrors.fromThrowable(
                        it,
                        "Could not unload the local model.",
                    )
                }
        }
    }

    /**
     * Runs one generation start-to-finish and forwards each text fragment to [onChunk]. Returns
     * the full concatenated text. Serialized with load/unload by [generationMutex].
     */
    suspend fun generate(request: GenerationRequest, onChunk: (String) -> Unit): String =
        generationMutex.withLock {
            val active = backend ?: throw IllegalStateException("No local model is loaded")
            val full = StringBuilder()
            active.generateStream(request).collect { piece ->
                if (piece.isNotEmpty()) {
                    full.append(piece)
                    onChunk(piece)
                }
            }
            full.toString()
        }

    fun capabilities(): EngineCapabilities? = backend?.capabilities()

    fun memoryStats(): EngineMemoryStats? = backend?.memoryStats()

    fun cancelGeneration() {
        backend?.cancel()
    }

    fun lastError(): String? = lastGenerationError?.message
}

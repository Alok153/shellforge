package com.termfold.app.llm

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.termfold.app.R
import com.termfold.app.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Locale

/**
 * Isolated foreground service (`android:process=":local_llm"`) that owns every native inference
 * runtime and the loopback OpenAI-compatible HTTP server.
 *
 * Keeping the engines out of the main process means a native crash, OOM or LMKD kill in
 * `:local_llm` leaves ShellForge, sessions and the UI alive. The main process sends commands as
 * explicit service intents ([ACTION_LOAD], [ACTION_UNLOAD], [ACTION_CONFIGURE_SERVER], ...) and
 * reads state from the shared status/registry files in [LocalModelStore]; no AIDL host tool is
 * needed and no binder survives a process death.
 */
class LocalLlmService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private lateinit var engineManager: LocalEngineManager
    private var refreshJob: Job? = null

    @Volatile
    private var phase: String = "idle"

    @Volatile
    private var pendingConfig: LoadConfig? = null

    @Volatile
    private var lastError: LocalLlmError? = null

    @Volatile
    private var lastGenerationError: LocalLlmError? = null

    @Volatile
    private var openAiDiagnostics: List<OpenAiDiagnosticsEntry> = emptyList()

    /** Latest native memory/backend stats, refreshed on an IO thread (never on main/Binder). */
    @Volatile
    private var cachedStats: EngineMemoryStats? = null

    @Volatile
    private var serverError: LocalLlmError? = null

    @Volatile
    private var operationToken: Long = 0L

    @Volatile
    private var serverConfig: ServerConfig = ServerConfig()

    @Volatile
    private var httpServer: LocalHttpServer? = null

    @Volatile
    private var boundServerPort: Int = 0

    @Volatile
    private var foregroundStarted: Boolean = false

    /** True from an explicit manual Unload/Stop until a fresh load supersedes it. */
    @Volatile
    private var userRequestedUnload: Boolean = false

    @Volatile
    private var unloadRequested: Boolean = false

    @Volatile
    private var nativeReleased: Boolean = false

    @Volatile
    private var manualUnloadComplete: Boolean = false

    private var runtimeStarted: Boolean = false

    /** Strict single-flight admission shared by startup auto-load, UI and duplicate intents. */
    private val loadGate = LocalSingleFlightGate()

    private val statusWriteLock = Any()

    private val openAiHandler: LocalOpenAiHandler by lazy {
        LocalOpenAiHandler(
            statusProvider = { currentStatus() },
            modelIdsProvider = { LocalModelStore(this@LocalLlmService).modelIds() },
            capabilitiesProvider = { runCatching { engineManager.capabilities() }.getOrNull() },
            generateBlocking = { request, onChunk ->
                try {
                    val result = runBlocking {
                        engineManager.generate(request) { piece -> onChunk(piece) }
                    }
                    lastGenerationError = null
                    result
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    lastGenerationError = LocalLlmErrors.fromThrowable(t, "Local generation failed.")
                    runCatching { publishStatusNow() }
                    throw t
                }
            },
            maxTokensForLoaded = {
                (engineManager.currentConfig ?: pendingConfig)?.contextSize ?: 512
            },
            defaultThinkingMode = {
                (engineManager.currentConfig ?: pendingConfig)?.thinkingMode ?: false
            },
            // Schedule teardown asynchronously after the loopback response has closed its socket.
            onUnloadRequest = { scope.launch { handleUnload(stopAfter = true) } },
            onToolParseFailure = { reason, details ->
                lastGenerationError = LocalLlmError(
                    summary = "Tool call was not emitted cleanly.",
                    reason = reason,
                    details = details,
                )
                runCatching { publishStatusNow() }
            },
            onDiagnostics = { entries ->
                openAiDiagnostics = entries
                runCatching { publishStatusNow() }
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Configure the persistent OpenCL program cache before any native backend is created/loaded.
        OpenClProgramCache.configure(applicationContext)
        LocalModelStore.localDir(this).mkdirs()
        Notifier.ensureChannels(this)
        Notifier.cancelLocalModelStopped(this)
        engineManager = LocalEngineManager(this)
        serverConfig = LocalModelStore.readServerConfig(this)
    }

    private fun ensureRuntimeStarted() {
        exitWhenIdle = false
        LocalModelStore.writeActiveMarker(this, android.os.Process.myPid().toLong())
        enterForeground()
        if (!runtimeStarted) {
            runtimeStarted = true
            applyServerConfig(serverConfig)
        }
        // The engine manager and HTTP/config plumbing exist before this marker appears, so the
        // main-process client can safely send exactly one ACTION_LOAD right after it is ready.
        LocalModelStore.writeServiceReady(this)
        startRefreshLoop()
    }

    private fun startRefreshLoop() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            var lastNotificationKey = ""
            while (isActive) {
                runCatching {
                    if (phase == "loading") {
                        val loadingId = pendingConfig?.modelId ?: engineManager.currentConfig?.modelId
                        if (loadingId != null) {
                            val rss = runCatching { PreflightGuard.currentRssMb() }.getOrNull()
                            val cpuMs = runCatching {
                                android.os.Process.getElapsedCpuTime()
                            }.getOrNull()
                            loadGate.noteProgress(loadingId, rss, cpuMs)
                            if (loadGate.isTimedOut(loadingId)) {
                                handleLoadTimeout(loadingId)
                            }
                        }
                    }
                    if (!exitWhenIdle && !userRequestedUnload && !unloadRequested && phase == "loaded") {
                        // The main process may have written the optimistic manual-unload snapshot
                        // before/besides the IPC intent. Honor it here so the status/UI can never
                        // snap back to Running while the service is tearing down.
                        val stored = runCatching {
                            LocalModelStore.readStatusRaw(this@LocalLlmService)
                        }.getOrNull()
                        if (stored?.userRequestedUnload == true) {
                            handleUnload(stopAfter = true)
                        }
                    }
                    if (!isActive || destroyed) return@launch
                    if (phase == "loaded" && !userRequestedUnload && !unloadRequested) {
                        if (!foregroundStarted) enterForeground()
                        val stats = runCatching { engineManager.memoryStats() }.getOrNull()
                        if (stats != null && phase == "loaded") cachedStats = stats
                    } else if (phase != "unloading") {
                        cachedStats = null
                    }
                    val status = currentStatus()
                    persistStatus(status)
                    if (LocalLifecycleRules.shouldCancelStoppedNotification(status.phase)) {
                        Notifier.cancelLocalModelStopped(this@LocalLlmService)
                    }
                    val notifKey = "${status.phase}|${status.modelId}|${status.backend}|${status.error}|" +
                        "${status.serverError}|${status.rssMb.toInt() / 4}|${status.tokensPerSec.toInt()}|" +
                        "${status.availableRamMb}|${status.backendReason}|${status.userRequestedUnload}"
                    if (notifKey != lastNotificationKey && !(status.userRequestedUnload && status.phase == "stopped")) {
                        lastNotificationKey = notifKey
                        postNotification(status)
                    }
                }
                delay(1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // Manual Unload/Stop must never re-enter foreground or recreate the active marker: it
        // frees native memory, strips foreground/notifications and stops the isolated process.
        if (action == ACTION_UNLOAD || action == ACTION_STOP) {
            handleUnload(stopAfter = true)
            return START_NOT_STICKY
        }
        ensureRuntimeStarted()
        when (action) {
            ACTION_START -> publishStatusNow()
            ACTION_LOAD -> {
                val raw = intent.getStringExtra(EXTRA_LOAD_CONFIG)
                val config = runCatching { LoadConfig.fromJson(JSONObject(raw ?: "")) }.getOrNull()
                if (config == null) {
                    pendingConfig = null
                    lastError = LocalLlmErrors.friendly(getString(R.string.local_models_invalid_config))
                    userRequestedUnload = false
                    phase = "error"
                    publishStatusNow()
                } else {
                    handleLoad(config)
                }
            }
            ACTION_CONFIGURE_SERVER -> {
                val raw = intent.getStringExtra(EXTRA_SERVER_CONFIG)
                val parsed = runCatching { ServerConfig.fromJson(JSONObject(raw ?: "{}")) }.getOrNull()
                if (parsed != null) {
                    applyServerConfig(parsed)
                } else {
                    serverError = LocalLlmErrors.friendly(getString(R.string.local_models_invalid_config))
                    publishStatusNow()
                }
            }
            ACTION_LOAD_LAST, ACTION_RELOAD -> handleReload()
            else -> publishStatusNow()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        refreshJob?.cancel()
        refreshJob = null
        operationToken++
        runCatching { engineManager.cancelGeneration() }
        stopHttpServer()
        if (!userRequestedUnload) {
            phase = "stopped"
            pendingConfig = engineManager.currentConfig
            persistStatus(currentStatus())
        }
        LocalModelStore.clearActiveMarker(this)
        LocalModelStore.clearServiceReady(this)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        foregroundStarted = false
        runCatching { Notifier.cancelAllLocalModels(this) }
        if (!nativeReleased) {
            // Release native memory off the main thread so onDestroy never blocks the service.
            val manager = engineManager
            Thread({
                runCatching { runBlocking { manager.unload() } }
            }, "local-llm-shutdown").apply {
                isDaemon = true
                start()
            }
        }
        val scheduleExit = userRequestedUnload && exitWhenIdle
        scope.cancel()
        super.onDestroy()
        if (scheduleExit) {
            // Cleanly exit the isolated :local_llm process once teardown and status flush complete.
            Thread({
                runCatching { Thread.sleep(120) }
                if (exitWhenIdle) runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
            }, "local-llm-exit").apply {
                isDaemon = false
                start()
            }
        }
    }

    private fun enterForeground() {
        val notification = buildNotification(currentStatus())
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, Notifier.LOCAL_MODELS_ID, notification, type)
            foregroundStarted = true
        }
    }

    private fun handleLoad(config: LoadConfig) {
        val admission = loadGate.tryStart(config.modelId)
        if (admission == LoadAdmission.DUPLICATE_LOADING) {
            // Startup auto-load, UI bind/resume and system redelivery can all enqueue the same
            // model. Ignore duplicates without touching operationToken so a slow OpenCL upload is
            // never cancelled/restarted.
            publishStatusNow()
            return
        }
        if (admission == LoadAdmission.DUPLICATE_LOADED) {
            val current = engineManager.currentConfig ?: pendingConfig
            if (phase == "loaded" && current?.modelId == config.modelId) {
                publishStatusNow()
                return
            }
            // Gate recorded a loaded id while the service is not actually loaded (for example
            // after a process/status reset): re-admit the explicit load cleanly.
            loadGate.cancelPending()
            if (loadGate.tryStart(config.modelId) != LoadAdmission.START) return
        }
        val token = ++operationToken
        val startedAt = System.currentTimeMillis()
        unloadRequested = false
        userRequestedUnload = false
        nativeReleased = false
        synchronized(statusWriteLock) { manualUnloadComplete = false }
        exitWhenIdle = false
        pendingConfig = config
        lastError = null
        lastGenerationError = null
        cachedStats = null
        phase = "loading"
        updateLoadFlight(config.modelId, "loading", startedAt)
        // A new load/reload immediately supersedes any stale "Local model stopped" alert.
        Notifier.cancelLocalModelStopped(this)
        startRefreshLoop()
        publishStatusNow()
        scope.launch {
            opMutex.withLock {
                if (token != operationToken) return@withLock
                try {
                    engineManager.load(config)
                    if (token == operationToken) {
                        // Publish phase=loaded before releasing single-flight state so a duplicate
                        // intent arriving in between is ignored as DUPLICATE_LOADING instead of
                        // being mistaken for an unloaded engine and restarting.
                        LocalModelStore.saveLastLoad(this@LocalLlmService, config)
                        cachedStats = runCatching { engineManager.memoryStats() }.getOrNull()
                        lastError = null
                        phase = "loaded"
                        updateLoadFlight(config.modelId, "loaded", startedAt)
                        Notifier.cancelLocalModelStopped(this@LocalLlmService)
                        loadGate.markLoaded(config.modelId)
                    } else {
                        // Timed out or superseded while the native load was finishing: free the
                        // now-unwanted model instead of leaving stale GPU/CPU memory resident.
                        runCatching { engineManager.unload() }
                    }
                } catch (t: Throwable) {
                    runCatching { engineManager.unload() }
                    cachedStats = null
                    if (token == operationToken) {
                        val name = config.modelName.ifBlank { config.modelId }
                        val base = LocalLlmErrors.fromThrowable(
                            t,
                            getString(R.string.local_models_load_summary, name),
                        )
                        val fallback = buildString {
                            if (config.backend != BackendPreference.CPU) {
                                append("Requested backend: ${config.backend.label}")
                                if (config.engine == EngineKind.LLAMA_CPP || config.engine == EngineKind.MNN) {
                                    append(" · CPU fallback available")
                                }
                            }
                            engineManager.lastError()?.takeIf { it.isNotBlank() }?.let {
                                if (isNotEmpty()) append('\n')
                                append(it)
                            }
                        }.ifBlank { null }
                        lastError = LocalLlmErrors.withDiagnostics(base, fallback)
                        phase = "error"
                        updateLoadFlight(config.modelId, "error", startedAt, lastError?.message)
                        loadGate.markFailed(config.modelId)
                    }
                }
                if (token == operationToken) {
                    publishStatusNow()
                    if (phase == "loaded" && LocalModelStore.isWiringEnabled(this@LocalLlmService)) {
                        runCatching { LocalWiring.syncIfEnabled(this@LocalLlmService) }
                    }
                }
            }
        }
    }

    private fun updateLoadFlight(
        modelId: String,
        flightPhase: String,
        startedAt: Long,
        detail: String? = null,
    ) {
        runCatching {
            LocalModelStore.withLoadFlightLock(this) {
                val previous = LocalModelStore.readLoadFlight(this)
                val started = if (
                    previous?.modelId == modelId && previous.startedAt > 0L
                ) {
                    previous.startedAt
                } else {
                    startedAt
                }
                LocalModelStore.writeLoadFlight(
                    this,
                    LoadFlight(
                        modelId = modelId,
                        phase = flightPhase,
                        startedAt = started,
                        updatedAt = System.currentTimeMillis(),
                        detail = detail,
                    ),
                )
            }
        }
    }

    /**
     * Generous inactivity timeout for a stalled load: after 90s with neither RSS nor CPU-time
     * progress, move cleanly to `error` with diagnostics instead of waiting forever or silently
     * restarting the service. A superseding/slow load completion is cleaned up by handleLoad().
     */
    private fun handleLoadTimeout(modelId: String) {
        val config = pendingConfig ?: engineManager.currentConfig
        if (config == null || config.modelId != modelId) return
        val elapsedMs = loadGate.elapsedMs(modelId)
        val sinceProgressMs = loadGate.sinceProgressMs(modelId)
        val snapshot = loadGate.snapshot()
        operationToken++
        cachedStats = null
        val name = config.modelName.ifBlank { config.modelId }
        val summary = getString(R.string.local_models_load_summary, name)
        val details = buildString {
            append("Load inactivity timeout after ")
            append((elapsedMs / 1000L).coerceAtLeast(0L)).append("s")
            append(" (no progress for ")
            append((sinceProgressMs / 1000L).coerceAtLeast(0L)).append("s")
            append("; limit ")
            append(LocalLoadTimeouts.LOAD_TIMEOUT_MS / 1000L).append("s)")
            append(" · phase=loading")
            append(" · engine=").append(config.engine.apiLabel)
            append(" · backend=").append(config.backend.label)
            append(" · rss=").append(String.format(Locale.US, "%.1f", snapshot.lastRssMb)).append(" MB")
            append(" · mmproj=").append(LocalRuntimeDiagnostics.mmprojStatus(config) ?: "deferred")
            OpenClProgramCache.diagnosticLine()?.let { append(" · opencl_cache=").append(it) }
        }
        lastError = LocalLlmErrors.withDiagnostics(
            LocalLlmError(summary = summary, reason = LocalLlmErrors.TIMEOUT_REASON),
            details,
        )
        phase = "error"
        updateLoadFlight(modelId, "error", System.currentTimeMillis(), lastError?.message)
        loadGate.markFailed(modelId)
        publishStatusNow()
    }

    private fun handleReload() {
        val saved = LocalModelStore.readLastLoad(this)
        if (saved == null) {
            pendingConfig = null
            lastError = LocalLlmErrors.friendly(getString(R.string.local_models_nothing_to_reload))
            phase = "error"
            publishStatusNow()
            return
        }
        handleLoad(saved)
    }

    /**
     * Manual Unload/Stop: cancels any active generation, frees the native model under the engine
     * lock, reports `/health` stopped with `user_requested_unload=true`, stops the HTTP server,
     * removes the foreground notification + recovery alert and exits the isolated process.
     */
    private fun handleUnload(stopAfter: Boolean = true) {
        // IPC and loopback fallback may both deliver the same manual Unload; once teardown has
        // completed, a duplicate call must not re-enter it. A fresh load resets this under the
        // same lock in handleLoad().
        if (synchronized(statusWriteLock) { manualUnloadComplete }) return
        val token = ++operationToken
        loadGate.cancelPending()
        runCatching { LocalModelStore.clearLoadFlight(this) }
        unloadRequested = true
        userRequestedUnload = true
        // Report Stopped immediately (not a transitional phase): ACTIVE MODEL and /health must
        // flip to loaded=false/phase=stopped at once while native teardown finishes under lock.
        phase = "stopped"
        lastError = null
        lastGenerationError = null
        publishStatusNow()
        scope.launch {
            var unloadError: LocalLlmError? = null
            opMutex.withLock {
                if (token != operationToken) return@withLock
                // Cancel in-flight generation first so native_decode never races model free.
                runCatching { engineManager.cancelGeneration() }
                runCatching { engineManager.unload() }.onFailure {
                    unloadError = LocalLlmErrors.fromThrowable(
                        it,
                        getString(R.string.local_models_unload_summary),
                    )
                }
                if (token == operationToken) {
                    // A superseding Load may have arrived while native memory was being freed;
                    // never clear its pending config or mark its model as already released.
                    nativeReleased = true
                    cachedStats = null
                    pendingConfig = null
                    if (unloadError == null) {
                        lastError = null
                        phase = "stopped"
                    } else {
                        lastError = unloadError
                        phase = "error"
                    }
                }
            }
            if (token != operationToken) return@launch
            refreshJob?.cancel()
            refreshJob = null
            val finalStatus = if (unloadError == null) {
                currentStatus().asManualUnloadStopped()
            } else {
                currentStatus().copy(
                    phase = "error",
                    userRequestedUnload = true,
                    updatedAt = System.currentTimeMillis(),
                )
            }
            synchronized(statusWriteLock) {
                manualUnloadComplete = true
                runCatching { LocalModelStore.writeStatus(this@LocalLlmService, finalStatus) }
            }
            stopHttpServer()
            runCatching { Notifier.cancelAllLocalModels(this@LocalLlmService) }
            runCatching {
                ServiceCompat.stopForeground(this@LocalLlmService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            foregroundStarted = false
            LocalModelStore.clearActiveMarker(this@LocalLlmService)
            exitWhenIdle = true
            if (stopAfter) stopSelf()
        }
    }

    private fun applyServerConfig(config: ServerConfig) {
        val normalized = ServerConfig(
            port = config.port.takeIf { it in ServerConfig.MIN_PORT..ServerConfig.MAX_PORT }
                ?: ServerConfig.DEFAULT_PORT,
            token = config.token.trim(),
        )
        serverConfig = normalized
        runCatching { LocalModelStore.writeServerConfig(this, normalized) }
        scope.launch {
            applyServerConfigBlocking(normalized)
        }
    }

    @Synchronized
    private fun applyServerConfigBlocking(normalized: ServerConfig) {
        if (!isActiveService()) return
        val current = httpServer
        val needsStart = current == null || boundServerPort != normalized.port || serverError != null
        if (needsStart) {
            runCatching { current?.stop() }
            httpServer = null
            boundServerPort = 0
            val candidate = LocalHttpServer(normalized.port, normalized.token) { request, response ->
                openAiHandler.handle(request, response)
            }
            try {
                val bound = candidate.start()
                httpServer = candidate
                boundServerPort = bound
                serverError = null
            } catch (t: Throwable) {
                runCatching { candidate.stop() }
                serverError = LocalLlmErrors.fromThrowable(
                    t,
                    getString(R.string.local_models_server_bind_summary, normalized.port),
                    fallbackReason = LocalLlmErrors.PORT_REASON,
                )
            }
        } else {
            current?.token = normalized.token
        }
        publishStatusNow()
    }

    @Volatile
    private var destroyed = false

    private fun isActiveService(): Boolean = !destroyed

    @Synchronized
    private fun stopHttpServer() {
        runCatching { httpServer?.stop() }
        httpServer = null
        boundServerPort = 0
    }

    private fun persistStatus(status: EngineStatus) {
        synchronized(statusWriteLock) {
            if (manualUnloadComplete && !(status.userRequestedUnload && status.phase == "stopped")) {
                return
            }
            runCatching { LocalModelStore.writeStatus(this, status) }
        }
    }

    private fun publishStatusNow() {
        if (LocalLifecycleRules.shouldCancelStoppedNotification(phase)) {
            Notifier.cancelLocalModelStopped(this)
        }
        val status = currentStatus()
        persistStatus(status)
        if (foregroundStarted && !(status.userRequestedUnload && status.phase == "stopped")) {
            postNotification(status)
        }
    }

    /** Builds status from cached IO-thread stats; never touches native engines on main/Binder. */
    private fun currentStatus(): EngineStatus {
        val config = engineManager.currentConfig ?: pendingConfig
        val stats = if (phase == "loaded") cachedStats else null
        val rss = if (userRequestedUnload && phase == "stopped") {
            0.0
        } else {
            stats?.rssMb?.takeIf { it > 0.0 } ?: PreflightGuard.currentRssMb()
        }
        val availableRam = stats?.availableRamMb ?: PreflightGuard.availableRamMb()
        val backendLabel = stats?.backendLabel?.takeIf { it.isNotBlank() }
            ?: config?.let { describeBackend(it) }
        val backendNote = stats?.backendNote?.takeIf { it.isNotBlank() }
            ?: config?.let { describeBackendNote(it) }
        val backendReason = stats?.backendReason?.takeIf { it.isNotBlank() }
            ?: BackendReason.from(
                engine = config?.engine,
                label = backendLabel,
                note = backendNote,
                requested = config?.backend,
            )
        val status = EngineStatus(
            phase = phase,
            engine = config?.engine?.apiLabel,
            modelId = config?.modelId,
            modelName = config?.modelName,
            modelPath = config?.modelPath,
            backend = backendLabel,
            contextSize = if (phase == "loaded") {
                stats?.contextTokens?.takeIf { it > 0 } ?: (config?.contextSize ?: 0)
            } else {
                config?.contextSize ?: 0
            },
            modelBytes = config?.modelBytes ?: 0L,
            tokensPerSec = stats?.tokensPerSec ?: 0.0,
            prefillTokensPerSec = stats?.prefillTokensPerSec ?: 0.0,
            decodeTokensPerSec = stats?.decodeTokensPerSec ?: 0.0,
            rssMb = rss,
            availableRamMb = availableRam,
            backendNote = backendNote,
            backendReason = backendReason,
            systemInfo = stats?.systemInfo?.takeIf { it.isNotBlank() },
            mmprojStatus = stats?.mmprojStatus?.takeIf { it.isNotBlank() }
                ?: if (phase != "stopped" && phase != "unloading") {
                    LocalRuntimeDiagnostics.mmprojStatus(config)
                } else {
                    null
                },
            openClCache = stats?.openClCache?.takeIf { it.isNotBlank() }
                ?: if (phase != "stopped" && phase != "unloading") {
                    OpenClProgramCache.diagnosticLine()
                } else {
                    null
                },
            cachedPromptTokens = stats?.cachedPromptTokens ?: 0,
            prefilledTokens = stats?.prefilledTokens ?: 0,
            moeStreaming = config?.moeStreaming ?: false,
            error = lastError?.message,
            errorDetails = lastError?.details?.takeIf { it.isNotBlank() },
            generationError = lastGenerationError?.message,
            generationErrorDetails = lastGenerationError?.details?.takeIf { it.isNotBlank() },
            serverError = serverError?.message,
            serverErrorDetails = serverError?.details?.takeIf { it.isNotBlank() },
            userRequestedUnload = userRequestedUnload,
            openAiDiagnostics = openAiDiagnostics,
            updatedAt = System.currentTimeMillis(),
        )
        return if (userRequestedUnload && phase == "stopped") {
            status.asManualUnloadStopped(status.updatedAt)
        } else {
            status
        }
    }

    private fun describeBackend(config: LoadConfig): String = when (config.engine) {
        EngineKind.LLAMA_CPP -> when (config.backend) {
            BackendPreference.AUTO,
            BackendPreference.GPU,
            BackendPreference.HYBRID,
            -> "GPU (OpenCL)"
            BackendPreference.CPU,
            BackendPreference.NPU,
            -> "CPU (SIMD)"
        }
        EngineKind.LITERT_LM -> when (config.backend) {
            BackendPreference.AUTO,
            BackendPreference.GPU,
            BackendPreference.HYBRID,
            -> LiteRtFallback.GPU_LABEL
            BackendPreference.CPU -> LiteRtFallback.CPU_LABEL
            BackendPreference.NPU -> LiteRtFallback.NPU_LABEL
        }
        EngineKind.MNN -> when (config.backend) {
            BackendPreference.GPU, BackendPreference.HYBRID -> "MNN OpenCL"
            else -> "CPU (SIMD)"
        }
    }

    private fun describeBackendNote(config: LoadConfig): String? = when (config.engine) {
        EngineKind.LLAMA_CPP -> when (config.backend) {
            BackendPreference.AUTO ->
                "Uses Adreno OpenCL when available, otherwise CPU (SIMD) fallback"
            BackendPreference.NPU -> NpuRuntime.explanation(false, EngineKind.LLAMA_CPP)
            else -> null
        }
        EngineKind.LITERT_LM -> when (config.backend) {
            BackendPreference.HYBRID -> "LiteRT-LM runs GPU; vision uses GPU when enabled"
            BackendPreference.NPU -> NpuRuntime.explanation(
                NpuRuntime.detect(extraNativeLibs = emptyList()),
                EngineKind.LITERT_LM,
            )
            else -> null
        }
        EngineKind.MNN -> if (config.backend == BackendPreference.NPU) {
            NpuRuntime.explanation(false, EngineKind.MNN)
        } else {
            null
        }
    }

    private fun postNotification(status: EngineStatus) {
        if (!foregroundStarted) return
        val notification = buildNotification(status)
        runCatching {
            NotificationManagerCompat.from(this).notify(Notifier.LOCAL_MODELS_ID, notification)
        }
    }

    private fun buildNotification(status: EngineStatus): Notification {
        val title: String
        val text: String
        val big: String
        when (status.phase) {
            "loaded" -> {
                val modelName = status.modelName ?: status.modelId ?: getString(R.string.local_models_title)
                title = getString(R.string.local_models_notif_loaded_title, modelName)
                val engine = status.engine ?: "local"
                val backend = status.backend?.let { " · $it" }.orEmpty()
                text = getString(
                    R.string.local_models_notif_stats,
                    "$engine$backend",
                    PreflightGuard.formatRssLabel(status.rssMb),
                    formatRate(status.tokensPerSec),
                )
                big = buildString {
                    append(text)
                    if (status.contextSize > 0) {
                        append('\n').append(getString(R.string.local_models_notif_context, status.contextSize))
                    }
                    append('\n').append(getString(R.string.local_models_notif_endpoint, serverConfig.baseUrl))
                }
            }
            "loading" -> {
                val modelName = status.modelName ?: status.modelId ?: "model"
                title = getString(R.string.local_models_title)
                text = getString(R.string.local_models_notif_loading, modelName)
                big = text
            }
            "unloading" -> {
                title = getString(R.string.local_models_title)
                text = getString(R.string.local_models_notif_unloading)
                big = text
            }
            "error" -> {
                title = getString(R.string.local_models_title)
                text = getString(R.string.local_models_notif_error, status.error ?: "Unknown error")
                big = buildString {
                    append(text)
                    status.serverError?.let { append('\n').append(it) }
                }
            }
            else -> {
                title = getString(R.string.local_models_title)
                text = if (status.serverError != null) {
                    getString(R.string.local_models_notif_error, status.serverError)
                } else {
                    getString(R.string.local_models_notif_idle, serverConfig.port)
                }
                big = text
            }
        }
        if (status.phase in setOf("loaded", "loading", "unloading", "idle") && status.serverError != null) {
            // Server failures are shown in the notification too; the model state stays accurate.
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = Notifier.openIntent(
            context = this,
            place = null,
            requestCode = Notifier.LOCAL_MODELS_ID,
            localModels = true,
        )
        val builder = NotificationCompat.Builder(this, Notifier.CHANNEL_LOCAL_LLM)
            .setSmallIcon(R.drawable.ic_stat_termfold)
            .setColor(0xFFFF7A2E.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(big))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
        if (status.phase != "stopped") {
            if (status.phase in setOf("loaded", "loading", "unloading")) {
                val unload = PendingIntent.getService(
                    this,
                    Notifier.LOCAL_MODELS_ID + 1,
                    Intent(this, LocalLlmService::class.java).setAction(ACTION_UNLOAD),
                    flags,
                )
                builder.addAction(
                    0,
                    getString(R.string.local_models_unload),
                    unload,
                )
            }
            val stop = PendingIntent.getService(
                this,
                Notifier.LOCAL_MODELS_ID + 2,
                Intent(this, LocalLlmService::class.java).setAction(ACTION_STOP),
                flags,
            )
            builder.addAction(
                0,
                getString(R.string.local_models_stop),
                stop,
            )
        }
        return builder.build()
    }

    private fun formatRate(rate: Double): String =
        if (rate.isFinite() && rate > 0.0) String.format(Locale.US, "%.1f", rate) else "0.0"

    companion object {
        const val EXTRA_LOAD_CONFIG = "load_config"
        const val EXTRA_SERVER_CONFIG = "server_config"
        const val ACTION_START = "com.termfold.app.action.LOCAL_LLM_START"
        const val ACTION_LOAD = "com.termfold.app.action.LOCAL_LLM_LOAD"
        const val ACTION_CONFIGURE_SERVER = "com.termfold.app.action.LOCAL_LLM_CONFIGURE_SERVER"
        const val ACTION_LOAD_LAST = "com.termfold.app.action.LOCAL_LLM_LOAD_LAST"
        const val ACTION_RELOAD = "com.termfold.app.action.LOCAL_LLM_RELOAD"
        const val ACTION_UNLOAD = "com.termfold.app.action.LOCAL_LLM_UNLOAD"
        const val ACTION_STOP = "com.termfold.app.action.LOCAL_LLM_STOP"

        /** Guard so a delayed self-exit never kills a newly started load in the same process. */
        @Volatile
        private var exitWhenIdle: Boolean = false
    }
}

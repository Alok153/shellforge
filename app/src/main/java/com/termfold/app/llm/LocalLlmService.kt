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

    private val openAiHandler: LocalOpenAiHandler by lazy {
        LocalOpenAiHandler(
            statusProvider = { currentStatus() },
            modelIdsProvider = { LocalModelStore(this@LocalLlmService).modelIds() },
            capabilitiesProvider = { runCatching { engineManager.capabilities() }.getOrNull() },
            generateBlocking = { request, onChunk ->
                runBlocking {
                    engineManager.generate(request) { piece -> onChunk(piece) }
                }
            },
            maxTokensForLoaded = {
                (engineManager.currentConfig ?: pendingConfig)?.contextSize ?: 512
            },
            defaultThinkingMode = {
                (engineManager.currentConfig ?: pendingConfig)?.thinkingMode ?: true
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LocalModelStore.localDir(this).mkdirs()
        Notifier.ensureChannels(this)
        Notifier.cancelLocalModelStopped(this)
        engineManager = LocalEngineManager(this)
        serverConfig = LocalModelStore.readServerConfig(this)
        applyServerConfig(serverConfig)
        LocalModelStore.writeActiveMarker(this, android.os.Process.myPid().toLong())
        enterForeground()
        publishStatusNow()
        refreshJob = scope.launch {
            var lastNotificationKey = ""
            while (isActive) {
                runCatching {
                    if (phase == "loaded") {
                        val stats = runCatching { engineManager.memoryStats() }.getOrNull()
                        if (stats != null && phase == "loaded") cachedStats = stats
                    } else {
                        cachedStats = null
                    }
                    val status = currentStatus()
                    LocalModelStore.writeStatus(this@LocalLlmService, status)
                    if (LocalLifecycleRules.shouldCancelStoppedNotification(status.phase)) {
                        Notifier.cancelLocalModelStopped(this@LocalLlmService)
                    }
                    val notifKey = "${status.phase}|${status.modelId}|${status.backend}|${status.error}|" +
                        "${status.serverError}|${status.rssMb.toInt() / 4}|${status.tokensPerSec.toInt()}|" +
                        "${status.availableRamMb}|${status.backendReason}"
                    if (notifKey != lastNotificationKey) {
                        lastNotificationKey = notifKey
                        postNotification(status)
                    }
                }
                delay(1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        LocalModelStore.writeActiveMarker(this, android.os.Process.myPid().toLong())
        when (intent?.action) {
            ACTION_LOAD -> {
                val raw = intent.getStringExtra(EXTRA_LOAD_CONFIG)
                val config = runCatching { LoadConfig.fromJson(JSONObject(raw ?: "")) }.getOrNull()
                if (config == null) {
                    pendingConfig = null
                    lastError = LocalLlmErrors.friendly(getString(R.string.local_models_invalid_config))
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
            ACTION_UNLOAD -> handleUnload(stopAfter = false)
            ACTION_STOP -> handleUnload(stopAfter = true)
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
        runCatching { httpServer?.stop() }
        httpServer = null
        boundServerPort = 0
        phase = "stopped"
        pendingConfig = engineManager.currentConfig
        runCatching { LocalModelStore.writeStatus(this, currentStatus()) }
        LocalModelStore.clearActiveMarker(this)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(Notifier.LOCAL_MODELS_ID) }
        // Release native memory off the main thread so onDestroy never blocks the service.
        val manager = engineManager
        Thread({
            runCatching { runBlocking { manager.unload() } }
        }, "local-llm-shutdown").apply {
            isDaemon = true
            start()
        }
        scope.cancel()
        super.onDestroy()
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
        val token = ++operationToken
        pendingConfig = config
        lastError = null
        cachedStats = null
        phase = "loading"
        // A new load/reload immediately supersedes any stale "Local model stopped" alert.
        Notifier.cancelLocalModelStopped(this)
        publishStatusNow()
        scope.launch {
            opMutex.withLock {
                if (token != operationToken) return@withLock
                try {
                    engineManager.load(config)
                    if (token == operationToken) {
                        LocalModelStore.saveLastLoad(this@LocalLlmService, config)
                        cachedStats = runCatching { engineManager.memoryStats() }.getOrNull()
                        lastError = null
                        phase = "loaded"
                        Notifier.cancelLocalModelStopped(this@LocalLlmService)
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
                    }
                }
                if (token == operationToken) publishStatusNow()
            }
        }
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

    private fun handleUnload(stopAfter: Boolean) {
        val token = ++operationToken
        phase = "unloading"
        publishStatusNow()
        scope.launch {
            opMutex.withLock {
                if (token != operationToken) return@withLock
                runCatching { engineManager.cancelGeneration() }
                var unloadError: LocalLlmError? = null
                runCatching { engineManager.unload() }.onFailure {
                    unloadError = LocalLlmErrors.fromThrowable(
                        it,
                        getString(R.string.local_models_unload_summary),
                    )
                    lastError = unloadError
                }
                cachedStats = null
                pendingConfig = null
                if (token == operationToken) {
                    if (unloadError == null) {
                        lastError = null
                        phase = if (stopAfter) "stopped" else "idle"
                    } else {
                        phase = "error"
                    }
                    Notifier.cancelLocalModelStopped(this@LocalLlmService)
                    publishStatusNow()
                }
            }
            if (stopAfter && token == operationToken) {
                stopSelf()
            }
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

    private fun publishStatusNow() {
        if (LocalLifecycleRules.shouldCancelStoppedNotification(phase)) {
            Notifier.cancelLocalModelStopped(this)
        }
        val status = currentStatus()
        runCatching { LocalModelStore.writeStatus(this, status) }
        if (foregroundStarted) postNotification(status)
    }

    /** Builds status from cached IO-thread stats; never touches native engines on main/Binder. */
    private fun currentStatus(): EngineStatus {
        val config = engineManager.currentConfig ?: pendingConfig
        val stats = if (phase == "loaded") cachedStats else null
        val rss = stats?.rssMb?.takeIf { it > 0.0 } ?: PreflightGuard.currentRssMb()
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
        return EngineStatus(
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
            moeStreaming = config?.moeStreaming ?: false,
            error = lastError?.message,
            errorDetails = lastError?.details?.takeIf { it.isNotBlank() },
            serverError = serverError?.message,
            serverErrorDetails = serverError?.details?.takeIf { it.isNotBlank() },
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun describeBackend(config: LoadConfig): String = when (config.engine) {
        EngineKind.LLAMA_CPP -> when (config.backend) {
            BackendPreference.AUTO -> "Auto (OpenCL, CPU fallback)"
            BackendPreference.CPU -> "CPU"
            BackendPreference.GPU -> "OpenCL"
            BackendPreference.HYBRID -> "GPU + CPU Hybrid"
            BackendPreference.NPU -> "CPU (NPU only on LiteRT-LM)"
        }
        EngineKind.LITERT_LM -> when (config.backend) {
            BackendPreference.AUTO -> "Auto (LiteRT CPU)"
            BackendPreference.CPU -> "CPU"
            BackendPreference.GPU -> "LiteRT GPU"
            BackendPreference.HYBRID -> "LiteRT GPU"
            BackendPreference.NPU -> "LiteRT NPU"
        }
        EngineKind.MNN -> when (config.backend) {
            BackendPreference.GPU, BackendPreference.HYBRID -> "MNN OpenCL"
            else -> "CPU"
        }
    }

    private fun describeBackendNote(config: LoadConfig): String? = when (config.engine) {
        EngineKind.LLAMA_CPP -> when (config.backend) {
            BackendPreference.AUTO -> "Uses Adreno OpenCL when available, otherwise CPU fallback"
            BackendPreference.NPU -> NpuRuntime.explanation(false, EngineKind.LLAMA_CPP)
            else -> null
        }
        EngineKind.LITERT_LM -> when (config.backend) {
            BackendPreference.HYBRID -> "LiteRT-LM runs GPU; vision uses CPU"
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
        const val ACTION_LOAD = "com.termfold.app.action.LOCAL_LLM_LOAD"
        const val ACTION_CONFIGURE_SERVER = "com.termfold.app.action.LOCAL_LLM_CONFIGURE_SERVER"
        const val ACTION_LOAD_LAST = "com.termfold.app.action.LOCAL_LLM_LOAD_LAST"
        const val ACTION_RELOAD = "com.termfold.app.action.LOCAL_LLM_RELOAD"
        const val ACTION_UNLOAD = "com.termfold.app.action.LOCAL_LLM_UNLOAD"
        const val ACTION_STOP = "com.termfold.app.action.LOCAL_LLM_STOP"
    }
}

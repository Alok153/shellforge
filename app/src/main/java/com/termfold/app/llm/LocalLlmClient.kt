package com.termfold.app.llm

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.termfold.app.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Main-process side of the `:local_llm` service boundary.
 *
 * Commands are delivered as explicit service intents, and status / registry / server
 * configuration are read from [LocalModelStore] files. Nothing blocks on a binder call, so the UI
 * keeps working even if the isolated engine process is busy generating or was killed by Android.
 */
object LocalLlmClient {

    private val loadMutex = Mutex()
    private val loadInFlight = AtomicBoolean(false)

    @Volatile
    private var loadingModelId: String? = null

    /**
     * Single-flight load entry point shared by the Settings UI, Reload buttons and the startup
     * auto-load monitor. Duplicate triggers for the same model while it is LOADING or LOADED are
     * absorbed here (in-process mutex + cross-process file lock + persisted flight record), so
     * the service never receives a second ACTION_LOAD that would cancel/restart a slow OpenCL
     * upload. The first trigger starts `:local_llm` once, waits for the service-ready marker,
     * then sends exactly one load request.
     */
    suspend fun loadModel(context: Context, config: LoadConfig): Result<Unit> =
        withContext(Dispatchers.IO) {
            loadMutex.withLock {
                runCatching<Unit> {
                    val app = context.applicationContext
                    val now = System.currentTimeMillis()
                    val proceed = LocalModelStore.withLoadFlightLock(app) {
                        val status = LocalModelStore.readStatusRaw(app)
                        val flight = LocalModelStore.readLoadFlight(app)
                        val alive = LocalModelStore.isServiceAlive(app)
                        if (LoadFlightRules.shouldSkip(config.modelId, status, flight, alive, now)) {
                            loadingModelId = null
                            loadInFlight.set(false)
                            return@withLoadFlightLock false
                        }
                        loadingModelId = config.modelId
                        loadInFlight.set(true)
                        LocalModelStore.writeLoadFlight(
                            app,
                            LoadFlight(
                                modelId = config.modelId,
                                phase = "pending",
                                startedAt = now,
                                updatedAt = now,
                            ),
                        )
                        true
                    }
                    if (!proceed) return@runCatching
                    try {
                        ensureServiceReady(app)
                        val loadIntent = Intent(app, LocalLlmService::class.java)
                            .setAction(LocalLlmService.ACTION_LOAD)
                            .putExtra(LocalLlmService.EXTRA_LOAD_CONFIG, config.toJson().toString())
                        if (LocalModelStore.isServiceReady(app)) {
                            app.startService(loadIntent)
                        } else {
                            ContextCompat.startForegroundService(app, loadIntent)
                        }
                    } finally {
                        loadInFlight.set(false)
                        loadingModelId = null
                    }
                }
            }
        }

    /** Starts `:local_llm` once via startForegroundService and waits for its ready marker. */
    private suspend fun ensureServiceReady(app: Context) {
        if (LocalModelStore.isServiceReady(app)) return
        val startIntent = Intent(app, LocalLlmService::class.java)
            .setAction(LocalLlmService.ACTION_START)
        runCatching { ContextCompat.startForegroundService(app, startIntent) }
        val deadline = System.currentTimeMillis() + LocalLoadTimeouts.SERVICE_READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (LocalModelStore.isServiceReady(app)) return
            delay(50)
        }
    }

    suspend fun reloadLast(context: Context): Result<Unit> {
        val app = context.applicationContext
        val config = LocalModelStore.readLastLoad(app)
            ?: return Result.failure(IllegalStateException("No local model was loaded yet"))
        return loadModel(app, config)
    }

    suspend fun unloadModel(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching<Unit> {
            requestManualUnload(context.applicationContext, LocalLlmService.ACTION_UNLOAD)
        }
    }

    suspend fun stopService(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching<Unit> {
            requestManualUnload(context.applicationContext, LocalLlmService.ACTION_STOP)
        }
    }

    /**
     * Shared manual Unload/Stop path from the main process:
     *  1. persist the optimistic manual-stopped snapshot (`userRequestedUnload = true`) so the UI
     *     never races a stale `/health` response and the monitor never reports a false LMKD kill;
     *  2. cancel both the ongoing notification and any crash/recovery alert and drop the marker;
     *  3. send the explicit service intent when the isolated process is alive, or fall back to the
     *     loopback `POST /internal/unload` endpoint when IPC is stale/dead.
     */
    private fun requestManualUnload(app: Context, action: String) {
        val alive = LocalModelStore.isServiceAlive(app)
        LocalModelStore.writeManualUnloadStopped(app)
        LocalModelStore.clearActiveMarker(app)
        runCatching { Notifier.cancelAllLocalModels(app) }
        // Unloading frees the model, so disable 1-tap wiring and restore the user's own agent
        // configs instead of leaving external clients pointed at a dead loopback endpoint.
        runCatching { LocalWiring.disable(app) }
        if (alive) {
            runCatching {
                app.startService(
                    Intent(app, LocalLlmService::class.java).setAction(action),
                )
            }
        }
        // Always also hit the loopback endpoint. If the marker was stale or the service intent was
        // dropped, `/internal/unload` still triggers teardown; duplicate delivery is safe because
        // the service serializes unload through its operation token and writes the status first.
        requestHttpUnload(app)
    }

    /** Loopback fallback for a stale/dead IPC channel; returns true when the engine acknowledged. */
    internal fun requestHttpUnload(app: Context): Boolean {
        val config = runCatching { LocalModelStore.readServerConfig(app) }.getOrNull()
            ?: ServerConfig()
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("${config.endpoint}/internal/unload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 350
                readTimeout = 500
                instanceFollowRedirects = false
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                if (config.token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.token}")
                }
            }
            connection.outputStream.use { output ->
                output.write("{}".toByteArray(StandardCharsets.UTF_8))
            }
            connection.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    suspend fun configureServer(context: Context, config: ServerConfig): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching<Unit> {
                val app = context.applicationContext
                val normalized = ServerConfig(
                    port = config.port.takeIf { it in ServerConfig.MIN_PORT..ServerConfig.MAX_PORT }
                        ?: ServerConfig.DEFAULT_PORT,
                    token = config.token.trim(),
                )
                LocalModelStore.writeServerConfig(app, normalized)
                if (LocalModelStore.isServiceAlive(app)) {
                    app.startService(
                        Intent(app, LocalLlmService::class.java)
                            .setAction(LocalLlmService.ACTION_CONFIGURE_SERVER)
                            .putExtra(
                                LocalLlmService.EXTRA_SERVER_CONFIG,
                                normalized.toJson().toString(),
                            ),
                    )
                }
            }
        }
}

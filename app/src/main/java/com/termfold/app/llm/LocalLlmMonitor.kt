package com.termfold.app.llm

import android.app.Application
import android.content.Context
import com.termfold.app.core.CustomProviderWiring
import com.termfold.app.core.CustomProviders
import com.termfold.app.notify.Notifier
import com.termfold.app.shell.ShellPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Main-process guard for the isolated `:local_llm` service.
 *
 * The service writes an active marker with its PID. When Android's LMKD (or a native crash) kills
 * that process the marker stays behind while the PID is gone; this monitor detects that, marks
 * the status as stopped by Android, posts a Reload notification and keeps the guest wiring in
 * sync while it is enabled. ShellForge itself stays alive throughout.
 */
object LocalLlmMonitor {

    private var started = false

    /** One startup auto-load attempt per process/wiring session; failures never auto-retry. */
    @Volatile
    private var autoLoadAttempted: Boolean = false

    fun start(app: Application) {
        if (started) return
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var lastWiringKey = ""
            var lastCustomKey: String? = null
            while (true) {
                runCatching {
                    val keys = tick(app, lastWiringKey, lastCustomKey)
                    lastWiringKey = keys.first
                    lastCustomKey = keys.second
                }
                delay(1_500)
            }
        }
    }

    private suspend fun tick(
        app: Application,
        lastWiringKey: String,
        lastCustomKey: String?,
    ): Pair<String, String?> {
        val markerPid = LocalModelStore.activePid(app)
        val pidAlive = markerPid != null && LocalModelStore.isPidAlive(app, markerPid)
        val markerDead = markerPid != null && !pidAlive
        val markerMissing = markerPid == null
        val rawStatus = LocalModelStore.readStatusRaw(app)

        // Manual Unload/Stop is terminal: never reconcile it from a stale /health response, never
        // relabel it as an Android/LMKD kill and never re-post a recovery notification.
        val manualStopped = rawStatus.userRequestedUnload &&
            rawStatus.phase in setOf("stopped", "unloading", "error")
        if (manualStopped) {
            if (markerPid != null) LocalModelStore.clearActiveMarker(app)
            if (rawStatus.phase == "stopped") Notifier.cancelLocalModelStopped(app)
        } else {
            // Ask the live loopback /health before changing any loading/loaded/stopped state.
            val health = if (rawStatus.phase in setOf("loaded", "loading", "stopped", "error")) {
                LocalHealthProbe.probe(app)
            } else {
                null
            }
            val healthManualStopped = health != null && health.userRequestedUnload &&
                !health.loaded && (health.phase == "stopped" || health.phase == "unloading")
            val healthLoaded = health != null && !health.userRequestedUnload &&
                (health.loaded || health.phase == "loaded")
            val healthLoading = health != null && !health.userRequestedUnload &&
                health.phase == "loading"

            if (healthManualStopped) {
                val reconciled = LocalStatusReconciler.reconcile(rawStatus, health)
                if (reconciled != rawStatus) {
                    runCatching { LocalModelStore.writeStatus(app, reconciled) }
                }
                LocalModelStore.clearActiveMarker(app)
                Notifier.cancelLocalModelStopped(app)
            } else if (healthLoaded) {
                val reconciled = LocalStatusReconciler.reconcile(rawStatus, health)
                if (reconciled != rawStatus) {
                    runCatching { LocalModelStore.writeStatus(app, reconciled) }
                }
                if (LocalLifecycleRules.shouldCancelStoppedNotification(reconciled.phase)) {
                    Notifier.cancelLocalModelStopped(app)
                }
            } else if (healthLoading) {
                val reconciled = LocalStatusReconciler.reconcile(rawStatus, health)
                if (reconciled != rawStatus) {
                    runCatching { LocalModelStore.writeStatus(app, reconciled) }
                }
                Notifier.cancelLocalModelStopped(app)
            } else if (rawStatus.phase == "loading") {
                // A multi-GB load may be running while the marker is briefly absent; never mark it
                // stopped by kill detection while loading.
                Notifier.cancelLocalModelStopped(app)
            } else if (rawStatus.phase == "loaded" && (markerDead || markerMissing)) {
                if (LocalLifecycleRules.shouldMarkStoppedAfterKill(
                        storedPhase = rawStatus.phase,
                        markerPresent = markerPid != null,
                        pidAlive = pidAlive,
                        healthLoaded = healthLoaded,
                        userRequestedUnload = rawStatus.userRequestedUnload,
                    )
                ) {
                    // The engine process vanished without onDestroy: LMKD, a native crash or system kill.
                    LocalModelStore.markStoppedAfterKill(app)
                    Notifier.notifyLocalModelStopped(app)
                }
            } else if (markerDead && rawStatus.phase !in setOf("loaded", "loading")) {
                LocalModelStore.clearActiveMarker(app)
            }
        }

        val wiringEnabled = LocalModelStore.isWiringEnabled(app)
        if (!wiringEnabled) {
            autoLoadAttempted = false
        } else {
            val now = System.currentTimeMillis()
            val current = LocalModelStore.readStatusRaw(app)
            val loadingActive = current.phase == "loading" &&
                (LocalModelStore.isServiceAlive(app) ||
                    now - current.updatedAt in 0..LocalLoadTimeouts.STALE_LOADING_GRACE_MS)
            if (current.isLoaded || loadingActive) {
                // Already loaded/loading: startup/bind/resume must not trigger a second load.
                autoLoadAttempted = true
            } else if (!autoLoadAttempted) {
                val last = LocalModelStore.readLastLoad(app)
                if (last != null) {
                    // Exactly one launch attempt: start :local_llm once, wait for its ready
                    // marker, send one guarded ACTION_LOAD, and never auto-retry on failure.
                    autoLoadAttempted = true
                    runCatching { LocalLlmClient.loadModel(app, last) }
                }
            }
        }

        if (!wiringEnabled) {
            // Local wiring is OFF: keep custom OpenAI-compatible provider configs/env in sync.
            val providers = CustomProviders.load(app)
            val signature = CustomProviderWiring.signature(providers)
            if (signature != lastCustomKey) {
                runCatching { CustomProviderWiring.apply(ShellPaths.rootfsDir(app), providers) }
            }
            return "" to signature
        }

        val status = LocalModelStore.readStatus(app)
        if (!status.isLoaded) {
            // Preserve existing guest wiring without rewriting/publishing it until the engine is
            // actually loaded (write OpenCode/Pi wiring only once phase == "loaded").
            return "" to null
        }
        val server = LocalModelStore.readServerConfig(app)
        val models = LocalModelStore(app).list()
        val key = buildString {
            append(status.phase).append('|')
            append(status.modelId).append('|')
            append(status.modelName).append('|')
            append(status.contextSize).append('|')
            append(status.engine).append('|')
            append(server.port).append('|')
            append(server.token).append('|')
            models.forEach { model ->
                append(model.id).append(':').append(model.name).append(':')
                    .append(model.sizeBytes).append(':').append(model.supportsVision).append(';')
            }
        }
        if (key != lastWiringKey) {
            runCatching { LocalWiring.syncIfEnabled(app) }
        }
        return key to null
    }

    fun cancelRecovery(context: Context) {
        Notifier.cancelLocalModelStopped(context)
    }
}

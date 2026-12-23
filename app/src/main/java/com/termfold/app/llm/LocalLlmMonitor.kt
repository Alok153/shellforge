package com.termfold.app.llm

import android.app.Application
import android.content.Context
import com.termfold.app.notify.Notifier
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

    fun start(app: Application) {
        if (started) return
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var lastWiringKey = ""
            while (true) {
                runCatching { lastWiringKey = tick(app, lastWiringKey) }
                delay(1_500)
            }
        }
    }

    private fun tick(app: Application, lastWiringKey: String): String {
        val markerPid = LocalModelStore.activePid(app)
        val pidAlive = markerPid != null && LocalModelStore.isPidAlive(app, markerPid)
        val markerDead = markerPid != null && !pidAlive
        val markerMissing = markerPid == null
        val rawStatus = LocalModelStore.readStatusRaw(app)

        // Ask the live loopback /health before changing any loading/loaded/stopped state.
        val health = if (rawStatus.phase in setOf("loaded", "loading", "stopped", "error")) {
            LocalHealthProbe.probe(app)
        } else {
            null
        }
        val healthLoaded = health != null && (health.loaded || health.phase == "loaded")
        val healthLoading = health != null && health.phase == "loading"

        if (healthLoaded) {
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
                )
            ) {
                // The engine process vanished without onDestroy: LMKD, a native crash or system kill.
                LocalModelStore.markStoppedAfterKill(app)
                Notifier.notifyLocalModelStopped(app)
            }
        } else if (markerDead && rawStatus.phase !in setOf("loaded", "loading")) {
            LocalModelStore.clearActiveMarker(app)
        }

        if (!LocalModelStore.isWiringEnabled(app)) return ""
        val status = LocalModelStore.readStatus(app)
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
        return key
    }

    fun cancelRecovery(context: Context) {
        Notifier.cancelLocalModelStopped(context)
    }
}

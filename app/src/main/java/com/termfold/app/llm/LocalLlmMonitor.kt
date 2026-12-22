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
        val rawStatus = LocalModelStore.readStatusRaw(app)
        if (markerPid != null && !LocalModelStore.isPidAlive(app, markerPid)) {
            val wasLoaded = rawStatus.phase in setOf("loaded", "loading")
            if (wasLoaded) {
                // The engine process vanished without onDestroy: LMKD, a native crash or system kill.
                LocalModelStore.markStoppedAfterKill(app)
                Notifier.notifyLocalModelStopped(app)
            } else {
                LocalModelStore.writeStatus(
                    app,
                    rawStatus.copy(
                        phase = "stopped",
                        error = null,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                LocalModelStore.clearActiveMarker(app)
            }
        } else if (markerPid == null && rawStatus.phase in setOf("loaded", "loading")) {
            // Second safety net: status claims loaded but no active service marker exists.
            LocalModelStore.markStoppedAfterKill(app)
            Notifier.notifyLocalModelStopped(app)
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

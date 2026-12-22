package com.termfold.app.llm

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Main-process side of the `:local_llm` service boundary.
 *
 * Commands are delivered as explicit service intents, and status / registry / server
 * configuration are read from [LocalModelStore] files. Nothing blocks on a binder call, so the UI
 * keeps working even if the isolated engine process is busy generating or was killed by Android.
 */
object LocalLlmClient {

    suspend fun loadModel(context: Context, config: LoadConfig): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching<Unit> {
                val app = context.applicationContext
                val intent = Intent(app, LocalLlmService::class.java)
                    .setAction(LocalLlmService.ACTION_LOAD)
                    .putExtra(LocalLlmService.EXTRA_LOAD_CONFIG, config.toJson().toString())
                ContextCompat.startForegroundService(app, intent)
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
            val app = context.applicationContext
            if (!LocalModelStore.isServiceAlive(app)) {
                val raw = LocalModelStore.readStatusRaw(app)
                LocalModelStore.writeStatus(
                    app,
                    raw.copy(
                        phase = "stopped",
                        engine = null,
                        error = null,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                LocalModelStore.clearActiveMarker(app)
            } else {
                app.startService(
                    Intent(app, LocalLlmService::class.java)
                        .setAction(LocalLlmService.ACTION_UNLOAD),
                )
            }
        }
    }

    suspend fun stopService(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching<Unit> {
            val app = context.applicationContext
            if (LocalModelStore.isServiceAlive(app)) {
                app.startService(
                    Intent(app, LocalLlmService::class.java)
                        .setAction(LocalLlmService.ACTION_STOP),
                )
            } else {
                LocalModelStore.clearActiveMarker(app)
            }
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

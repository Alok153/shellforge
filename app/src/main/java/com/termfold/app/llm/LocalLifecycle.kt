package com.termfold.app.llm

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** One live `GET /health` snapshot from the `:local_llm` loopback server. */
data class LiveHealth(
    val loaded: Boolean = false,
    val phase: String = "idle",
    /** True when `/health` reports an explicit manual Unload/Stop (never a false LMKD kill). */
    val userRequestedUnload: Boolean = false,
    val engine: String? = null,
    val modelId: String? = null,
    val modelName: String? = null,
    val backend: String? = null,
    val backendNote: String? = null,
    val backendReason: String? = null,
    val systemInfo: String? = null,
    val mmprojStatus: String? = null,
    val openClCache: String? = null,
    val cachedPromptTokens: Int = 0,
    val prefilledTokens: Int = 0,
    val contextSize: Int = 0,
    val modelBytes: Long = 0L,
    val rssMb: Double = 0.0,
    val availableRamMb: Long? = null,
    val tokensPerSec: Double = 0.0,
    val prefillTokensPerSec: Double = 0.0,
    val decodeTokensPerSec: Double = 0.0,
    val error: String? = null,
)

/**
 * Queries the live loopback `/health` endpoint. Parsing is pure so reconciliation tests can run
 * on the JVM; network failures simply return null (the process may be dead or still starting).
 */
object LocalHealthProbe {

    fun parse(json: JSONObject): LiveHealth? {
        if (!json.has("loaded") && !json.has("phase")) return null
        val phase = json.optString("phase").trim().ifBlank {
            if (json.optBoolean("loaded", false)) "loaded" else "idle"
        }
        fun optStringOrNull(key: String): String? =
            if (!json.has(key) || json.isNull(key)) null else json.optString(key).trim().takeIf { it.isNotBlank() }
        fun optDiagnosticOrNull(key: String): String? =
            if (!json.has(key) || json.isNull(key)) null else json.optString(key).takeIf { it.isNotBlank() }
        return LiveHealth(
            loaded = !json.optBoolean("user_requested_unload", false) &&
                (json.optBoolean("loaded", false) || phase == "loaded"),
            phase = phase,
            userRequestedUnload = json.optBoolean("user_requested_unload", false),
            engine = optStringOrNull("engine"),
            modelId = optStringOrNull("model_id"),
            modelName = optStringOrNull("model"),
            backend = optStringOrNull("backend"),
            backendNote = optDiagnosticOrNull("backend_note"),
            backendReason = optDiagnosticOrNull("backend_reason"),
            systemInfo = optDiagnosticOrNull("system_info"),
            mmprojStatus = optDiagnosticOrNull("mmproj_status"),
            openClCache = optDiagnosticOrNull("open_cl_cache"),
            cachedPromptTokens = json.optInt("cached_prompt_tokens", 0).coerceAtLeast(0),
            prefilledTokens = json.optInt("prefilled_tokens", 0).coerceAtLeast(0),
            contextSize = json.optInt("context_size", 0).coerceAtLeast(0),
            modelBytes = json.optLong("model_bytes", 0L).coerceAtLeast(0L),
            rssMb = json.optDouble("rss_mb", 0.0).let { if (it.isFinite() && it > 0.0) it else 0.0 },
            availableRamMb = if (json.isNull("available_ram_mb")) null else json.optLong("available_ram_mb"),
            tokensPerSec = json.optDouble("tokens_per_sec", 0.0).let { if (it.isFinite()) it else 0.0 },
            prefillTokensPerSec = json.optDouble("prefill_tokens_per_sec", 0.0).let { if (it.isFinite()) it else 0.0 },
            decodeTokensPerSec = json.optDouble("decode_tokens_per_sec", 0.0).let { if (it.isFinite()) it else 0.0 },
            error = optStringOrNull("error"),
        )
    }

    fun parse(text: String): LiveHealth? =
        runCatching { parse(JSONObject(text)) }.getOrNull()

    fun fetch(port: Int, timeoutMs: Int = 500): LiveHealth? {
        if (port !in ServerConfig.MIN_PORT..ServerConfig.MAX_PORT) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > 64 * 1024) return null
                String(bytes, StandardCharsets.UTF_8)
            }
            parse(text)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    fun probe(context: Context): LiveHealth? {
        val config = runCatching { LocalModelStore.readServerConfig(context) }.getOrNull() ?: return null
        return fetch(config.port)
    }
}

/**
 * Pure reconciliation between the persisted status file and the live `/health` endpoint. When
 * the service is actually serving the loaded model, stale stopped/LMKD/error state is cleared
 * immediately so ACTIVE MODEL shows Running and Use Local Model turns on.
 */
object LocalStatusReconciler {

    fun reconcile(
        stored: EngineStatus,
        health: LiveHealth?,
        now: Long = System.currentTimeMillis(),
    ): EngineStatus {
        if (health == null) return stored
        // A manual Unload/Stop is sticky: stale `/health` polling must never flip it back to
        // Running or relabel it as an Android/LMKD kill.
        if (stored.userRequestedUnload && stored.phase == "stopped") return stored
        if (health.userRequestedUnload && !health.loaded &&
            (health.phase == "stopped" || health.phase == "unloading")
        ) {
            if (stored.userRequestedUnload && stored.phase == "stopped") return stored
            return stored.asManualUnloadStopped(now).sanitized()
        }
        val loaded = (health.loaded || health.phase == "loaded") && !health.userRequestedUnload
        if (loaded) {
            val updated = stored.copy(
                phase = "loaded",
                engine = health.engine?.takeIf { it.isNotBlank() } ?: stored.engine,
                modelId = health.modelId ?: stored.modelId,
                modelName = health.modelName ?: stored.modelName,
                backend = health.backend?.takeIf { it.isNotBlank() } ?: stored.backend,
                backendNote = health.backendNote?.takeIf { it.isNotBlank() } ?: stored.backendNote,
                backendReason = health.backendReason?.takeIf { it.isNotBlank() } ?: stored.backendReason,
                systemInfo = health.systemInfo?.takeIf { it.isNotBlank() } ?: stored.systemInfo,
                mmprojStatus = health.mmprojStatus?.takeIf { it.isNotBlank() } ?: stored.mmprojStatus,
                openClCache = health.openClCache?.takeIf { it.isNotBlank() } ?: stored.openClCache,
                cachedPromptTokens = health.cachedPromptTokens.takeIf { it > 0 }
                    ?: stored.cachedPromptTokens,
                prefilledTokens = health.prefilledTokens.takeIf { it > 0 }
                    ?: stored.prefilledTokens,
                contextSize = health.contextSize.takeIf { it > 0 } ?: stored.contextSize,
                modelBytes = health.modelBytes.takeIf { it > 0L } ?: stored.modelBytes,
                tokensPerSec = health.tokensPerSec.takeIf { it > 0.0 } ?: stored.tokensPerSec,
                prefillTokensPerSec = health.prefillTokensPerSec.takeIf { it > 0.0 }
                    ?: stored.prefillTokensPerSec,
                decodeTokensPerSec = health.decodeTokensPerSec.takeIf { it > 0.0 }
                    ?: stored.decodeTokensPerSec,
                rssMb = health.rssMb.takeIf { it > 0.0 } ?: stored.rssMb,
                availableRamMb = health.availableRamMb ?: stored.availableRamMb,
                error = null,
                errorDetails = null,
                serverError = null,
                serverErrorDetails = null,
                userRequestedUnload = false,
                updatedAt = now,
            )
            // Already reconciled and unchanged: keep the stored timestamp so polling does not
            // rewrite status.json every second.
            return if (updated.copy(updatedAt = stored.updatedAt) == stored) stored else updated
        }
        if (health.phase == "loading" && !health.userRequestedUnload) {
            val updated = stored.copy(
                phase = "loading",
                engine = health.engine?.takeIf { it.isNotBlank() } ?: stored.engine,
                modelId = health.modelId ?: stored.modelId,
                modelName = health.modelName ?: stored.modelName,
                systemInfo = health.systemInfo?.takeIf { it.isNotBlank() } ?: stored.systemInfo,
                mmprojStatus = health.mmprojStatus?.takeIf { it.isNotBlank() } ?: stored.mmprojStatus,
                openClCache = health.openClCache?.takeIf { it.isNotBlank() } ?: stored.openClCache,
                error = null,
                errorDetails = null,
                serverError = null,
                serverErrorDetails = null,
                userRequestedUnload = false,
                updatedAt = now,
            )
            return if (updated.copy(updatedAt = stored.updatedAt) == stored) stored else updated
        }
        return stored
    }

    fun reconcileWithLiveHealth(
        context: Context,
        persist: Boolean = true,
    ): EngineStatus {
        val stored = LocalModelStore.readStatusRaw(context)
        // Manual unload is terminal until a fresh explicit Load writes a new loading status.
        if (stored.userRequestedUnload && stored.phase == "stopped") return stored
        val health = LocalHealthProbe.probe(context)
        val healthy = health != null && !health.userRequestedUnload &&
            (health.loaded || health.phase == "loaded" || health.phase == "loading")
        val healthManualStopped = health != null && health.userRequestedUnload &&
            !health.loaded && (health.phase == "stopped" || health.phase == "unloading")
        val reconciled = when {
            healthy -> reconcile(stored, health)
            healthManualStopped -> reconcile(stored, health)
            // A stored loaded status whose service process is gone is stopped; never persist
            // that from the UI so the monitor still posts its Reload notification once.
            stored.phase == "loaded" && !stored.userRequestedUnload &&
                !LocalModelStore.isServiceAlive(context) ->
                stored.copy(
                    phase = "stopped",
                    error = LocalModelStore.STOPPED_BY_ANDROID_MESSAGE,
                ).sanitized()
            else -> stored
        }
        if (persist && reconciled != stored && (healthy || reconciled.userRequestedUnload)) {
            runCatching { LocalModelStore.writeStatus(context, reconciled) }
        }
        if (LocalLifecycleRules.shouldCancelStoppedNotification(reconciled.phase)) {
            runCatching { com.termfold.app.notify.Notifier.cancelLocalModelStopped(context) }
        }
        return reconciled
    }
}

/** Pure lifecycle decisions shared by the monitor, service and UI reconciliation. */
object LocalLifecycleRules {

    /**
     * Killed-by-Android detection NEVER fires while loading and NEVER while live `/health`
     * confirms the model is loaded.
     */
    fun shouldMarkStoppedAfterKill(
        storedPhase: String,
        markerPresent: Boolean,
        pidAlive: Boolean,
        healthLoaded: Boolean,
        userRequestedUnload: Boolean = false,
    ): Boolean {
        if (userRequestedUnload) return false
        if (storedPhase != "loaded") return false
        if (healthLoaded) return false
        return !markerPresent || !pidAlive
    }

    fun shouldCancelStoppedNotification(phase: String): Boolean =
        phase == "loading" || phase == "loaded"

    fun isRunning(status: EngineStatus): Boolean =
        !status.userRequestedUnload && (status.phase == "loaded" || status.isLoaded)
}

/**
 * Drops the temporary "Loading …" banner once the engine reaches loaded/stopped/error.
 * Other notices (download complete, unload confirmation) are preserved.
 */
internal fun staleLoadingNotice(
    phase: String,
    isLoaded: Boolean,
    message: String?,
    loadingMessage: String?,
): String? {
    if (message == null || loadingMessage == null || message != loadingMessage) return message
    val terminal = isLoaded || phase == "loaded" || phase == "stopped" || phase == "error"
    return if (terminal) null else message
}

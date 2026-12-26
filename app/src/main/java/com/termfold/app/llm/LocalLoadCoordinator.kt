package com.termfold.app.llm

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Generous load budget. Slow Adreno OpenCL program/kernel upload and compile legitimately takes
 * 15-30s on a cold cache, so this is an *inactivity* timeout (no RSS progress), not a short
 * watchdog, and it never restarts the service or retries automatically.
 */
object LocalLoadTimeouts {
    const val LOAD_TIMEOUT_MS = 90_000L
    const val PENDING_DEDUP_MS = 5_000L
    const val SERVICE_READY_TIMEOUT_MS = 5_000L
    const val PROGRESS_RSS_DELTA_MB = 0.5
    const val PROGRESS_CPU_DELTA_MS = 50L
    const val STALE_LOADING_GRACE_MS = 5_000L
}

enum class LoadAdmission {
    START,
    DUPLICATE_LOADING,
    DUPLICATE_LOADED,
}

/**
 * Strict single-flight admission for one model load.
 *
 * All three sources of duplicate triggers — startup auto-load, service intent delivery and
 * UI resume/bind — funnel through [tryStart]. While the same model is already LOADING or LOADED
 * the duplicate is ignored instead of cancelling/restarting the native load. A different model
 * (or an explicit retry after an error) is admitted and supersedes the previous operation.
 *
 * The state is protected by a lock plus an [AtomicBoolean] so concurrent callers can never both
 * observe START. [noteProgress] is driven by the service refresh loop from RSS growth; the
 * inactivity timeout only fires after a full generous window without progress.
 */
class LocalSingleFlightGate(
    private val timeoutMs: Long = LocalLoadTimeouts.LOAD_TIMEOUT_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val stateLock = Any()
    private val loadInFlight = AtomicBoolean(false)

    @Volatile
    var loadingModelId: String? = null
        private set

    @Volatile
    var loadedModelId: String? = null
        private set

    private var startedAt: Long = 0L
    private var lastProgressAt: Long = 0L
    private var lastRssMb: Double = 0.0
    private var lastCpuMs: Long = -1L

    fun tryStart(modelId: String): LoadAdmission = synchronized(stateLock) {
        val currentLoading = loadingModelId
        if (loadInFlight.get() && currentLoading == modelId) {
            return@synchronized LoadAdmission.DUPLICATE_LOADING
        }
        if (!loadInFlight.get() && loadedModelId == modelId) {
            return@synchronized LoadAdmission.DUPLICATE_LOADED
        }
        loadingModelId = modelId
        loadedModelId = null
        loadInFlight.set(true)
        val timestamp = now()
        startedAt = timestamp
        lastProgressAt = timestamp
        lastRssMb = 0.0
        lastCpuMs = -1L
        LoadAdmission.START
    }

    /**
     * Records live load activity. Slow OpenCL kernel compilation can hold RSS flat while doing
     * CPU work, so either RSS growth or process CPU-time growth counts as a heartbeat and keeps
     * the generous inactivity timeout from firing during a legitimate cold load.
     */
    fun noteProgress(
        modelId: String,
        rssMb: Double? = null,
        cpuMs: Long? = null,
    ): Boolean = synchronized(stateLock) {
        if (loadingModelId != modelId || !loadInFlight.get()) return@synchronized false
        var progressed = false
        if (rssMb != null) {
            if (rssMb > lastRssMb + LocalLoadTimeouts.PROGRESS_RSS_DELTA_MB) progressed = true
            if (rssMb > lastRssMb) lastRssMb = rssMb
        }
        if (cpuMs != null) {
            if (lastCpuMs >= 0L &&
                cpuMs - lastCpuMs >= LocalLoadTimeouts.PROGRESS_CPU_DELTA_MS
            ) {
                progressed = true
            }
            if (cpuMs > lastCpuMs) lastCpuMs = cpuMs
        }
        if (progressed) lastProgressAt = now()
        progressed
    }

    fun markLoaded(modelId: String) = synchronized(stateLock) {
        if (loadingModelId == modelId) {
            loadingModelId = null
            loadedModelId = modelId
            loadInFlight.set(false)
            lastProgressAt = now()
            startedAt = 0L
        }
    }

    fun markFailed(modelId: String? = loadingModelId) = synchronized(stateLock) {
        if (modelId == null || loadingModelId == modelId) {
            loadingModelId = null
            loadedModelId = null
            loadInFlight.set(false)
            startedAt = 0L
            lastProgressAt = 0L
        }
    }

    fun cancelPending() = synchronized(stateLock) {
        loadingModelId = null
        loadedModelId = null
        loadInFlight.set(false)
        startedAt = 0L
        lastProgressAt = 0L
    }

    fun isTimedOut(modelId: String? = loadingModelId): Boolean = synchronized(stateLock) {
        if (modelId == null || loadingModelId != modelId || !loadInFlight.get()) {
            return@synchronized false
        }
        now() - lastProgressAt >= timeoutMs
    }

    fun elapsedMs(modelId: String? = loadingModelId): Long = synchronized(stateLock) {
        if (modelId == null || loadingModelId != modelId || startedAt <= 0L) 0L
        else now() - startedAt
    }

    fun sinceProgressMs(modelId: String? = loadingModelId): Long = synchronized(stateLock) {
        if (modelId == null || loadingModelId != modelId || lastProgressAt <= 0L) 0L
        else now() - lastProgressAt
    }

    fun isInFlight(): Boolean = loadInFlight.get()

    fun snapshot(): LoadGateSnapshot = synchronized(stateLock) {
        LoadGateSnapshot(
            loadingModelId = loadingModelId,
            loadedModelId = loadedModelId,
            startedAt = startedAt,
            lastProgressAt = lastProgressAt,
            lastRssMb = lastRssMb,
            inFlight = loadInFlight.get(),
        )
    }
}

data class LoadGateSnapshot(
    val loadingModelId: String?,
    val loadedModelId: String?,
    val startedAt: Long,
    val lastProgressAt: Long,
    val lastRssMb: Double,
    val inFlight: Boolean,
)

/**
 * Small JSON record shared between the main process and `:local_llm` so concurrent startup/UI
 * triggers are deduplicated before a second service intent is even sent. The service owns the
 * authoritative lifecycle; this record bridges the tiny window before status.json updates.
 */
data class LoadFlight(
    val modelId: String,
    val phase: String,
    val startedAt: Long,
    val updatedAt: Long,
    val detail: String? = null,
) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject()
        .put("modelId", modelId)
        .put("phase", phase)
        .put("startedAt", startedAt)
        .put("updatedAt", updatedAt)
        .put("detail", detail ?: org.json.JSONObject.NULL)

    companion object {
        fun fromJson(json: org.json.JSONObject): LoadFlight = LoadFlight(
            modelId = json.optString("modelId"),
            phase = json.optString("phase", "pending"),
            startedAt = json.optLong("startedAt", 0L),
            updatedAt = json.optLong("updatedAt", 0L),
            detail = if (json.has("detail") && !json.isNull("detail")) {
                json.optString("detail").takeIf { it.isNotBlank() }
            } else {
                null
            },
        )
    }
}

/** Pure admission check used by the main-process client before sending any service intent. */
object LoadFlightRules {
    fun shouldSkip(
        requestModelId: String,
        status: EngineStatus,
        flight: LoadFlight?,
        serviceAlive: Boolean,
        now: Long,
        timeoutMs: Long = LocalLoadTimeouts.LOAD_TIMEOUT_MS,
        pendingDedupMs: Long = LocalLoadTimeouts.PENDING_DEDUP_MS,
    ): Boolean {
        if (requestModelId.isBlank()) return false
        val statusAge = now - status.updatedAt
        val sameStatusModel = status.modelId == requestModelId
        if (sameStatusModel) {
            if (status.phase == "loaded" && serviceAlive) return true
            // If the engine process is alive, a loading model is actively progressing; never
            // restart it. A dead process can only own a stale loading status after a short grace.
            if (status.phase == "loading" &&
                (serviceAlive || statusAge in 0..LocalLoadTimeouts.STALE_LOADING_GRACE_MS)
            ) {
                return true
            }
        }
        if (flight != null && flight.modelId == requestModelId) {
            val flightAge = now - flight.updatedAt
            if (flight.phase == "pending" && flightAge in 0..pendingDedupMs) return true
            if (flight.phase == "loading" &&
                (serviceAlive || flightAge in 0..LocalLoadTimeouts.STALE_LOADING_GRACE_MS)
            ) {
                return true
            }
        }
        return false
    }
}

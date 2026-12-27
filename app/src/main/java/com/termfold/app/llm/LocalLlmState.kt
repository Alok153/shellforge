package com.termfold.app.llm

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single live status snapshot shared by the Local Models ACTIVE MODEL card, the terminal
 * bottom-bar status key and its quick sheet. Every surface collects this exact StateFlow, so a
 * healthy `/health` response (or live `phase == loaded`) always clears stale prior errors and
 * renders green `Loaded` everywhere at the same time.
 */
data class LocalLlmState(
    val status: EngineStatus = EngineStatus(),
    val localModeOn: Boolean = false,
    val serviceAlive: Boolean = false,
    val lastModelName: String? = null,
    val lastBackend: String? = null,
    val lastContextSize: Int = 0,
    /** True when the loopback `/health` endpoint confirmed the model is loaded. */
    val healthConfirmed: Boolean = false,
    val updatedAt: Long = 0L,
) {
    /** Status with stale error fields stripped whenever live health/phase confirms Loaded. */
    val effectiveStatus: EngineStatus
        get() {
            val liveLoaded = status.phase == "loaded" && !status.userRequestedUnload ||
                (healthConfirmed && !status.userRequestedUnload)
            return if (liveLoaded) {
                status.copy(
                    phase = "loaded",
                    error = null,
                    errorDetails = null,
                    serverError = null,
                    serverErrorDetails = null,
                    userRequestedUnload = false,
                ).sanitized()
            } else {
                status
            }
        }

    val visual: LocalModelStatusVisual
        get() = LocalModelStatusIndicator.visual(
            status = effectiveStatus,
            localModeOn = localModeOn,
            serviceAlive = serviceAlive || healthConfirmed,
        )

    val statusLabel: String
        get() = LocalModelStatusIndicator.statusLabel(
            status = effectiveStatus,
            localModeOn = localModeOn,
            serviceAlive = serviceAlive || healthConfirmed,
        )
}

/**
 * Process-wide holder and poller for [LocalLlmState]. The service itself runs in `:local_llm`;
 * this side reconciles the persisted status with live `/health`, wiring mode, service liveness
 * and last-load metadata in one place.
 */
object LocalLlmStateStore {
    private val _state = MutableStateFlow(LocalLlmState())
    val state: StateFlow<LocalLlmState> = _state.asStateFlow()

    /** Reconciles status/health/wiring and publishes one immutable snapshot. */
    suspend fun refresh(context: Context): LocalLlmState = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stored = runCatching { LocalModelStore.readStatusRaw(app) }
            .getOrDefault(EngineStatus())
        val manualUnload = stored.userRequestedUnload && stored.phase == "stopped"
        val health = if (manualUnload) null else runCatching { LocalHealthProbe.probe(app) }.getOrNull()
        val healthLoaded = !manualUnload && health != null && !health.userRequestedUnload &&
            (health.loaded || health.phase == "loaded")
        val reconciled = when {
            manualUnload -> stored
            healthLoaded -> LocalStatusReconciler.reconcile(stored, health)
            else -> runCatching { LocalModelStore.readStatusLive(app) }
                .getOrDefault(runCatching { LocalModelStore.readStatus(app) }.getOrDefault(stored))
        }
        val liveLoaded = healthLoaded ||
            (reconciled.phase == "loaded" && !reconciled.userRequestedUnload)
        val status = if (liveLoaded) {
            reconciled.copy(
                phase = "loaded",
                error = null,
                errorDetails = null,
                serverError = null,
                serverErrorDetails = null,
                userRequestedUnload = false,
            ).sanitized()
        } else {
            reconciled
        }
        val alive = runCatching { LocalModelStore.isServiceAlive(app) }.getOrDefault(false) ||
            health != null
        val wiring = runCatching { LocalModelStore.isWiringEnabled(app) }.getOrDefault(false)
        val last = runCatching { LocalModelStore.readLastLoad(app) }.getOrNull()
        val snapshot = LocalLlmState(
            status = status,
            localModeOn = wiring,
            serviceAlive = alive,
            lastModelName = last?.modelName?.takeIf { it.isNotBlank() } ?: last?.modelId,
            lastBackend = last?.backend?.label,
            lastContextSize = last?.contextSize ?: 0,
            healthConfirmed = healthLoaded,
            updatedAt = System.currentTimeMillis(),
        )
        _state.value = snapshot
        snapshot
    }

    /** Publishes an optimistic/immediate snapshot (manual unload, load start, refresh). */
    fun publish(
        status: EngineStatus? = null,
        localModeOn: Boolean? = null,
        serviceAlive: Boolean? = null,
        healthConfirmed: Boolean? = null,
    ) {
        _state.update { current ->
            val nextStatus = status ?: current.status
            val nextLoaded = nextStatus.isLoaded && !nextStatus.userRequestedUnload
            current.copy(
                status = nextStatus,
                localModeOn = localModeOn ?: current.localModeOn,
                serviceAlive = serviceAlive ?: current.serviceAlive,
                healthConfirmed = healthConfirmed ?: (if (nextLoaded) current.healthConfirmed || nextStatus.phase == "loaded" else false),
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    fun start(context: Context, scope: CoroutineScope, intervalMs: Long = 1200L): Job =
        scope.launch {
            val app = context.applicationContext
            while (isActive) {
                runCatching { refresh(app) }
                delay(intervalMs)
            }
        }
}

/** App-scoped live status repository (same singleton StateFlow as [LocalLlmStateStore]). */
typealias LocalLlmStatusRepository = LocalLlmStateStore

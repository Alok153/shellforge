package com.termfold.app.llm

/** Visual state of the compact terminal Local Model status key. */
enum class LocalModelStatusVisual {
    /** Model loaded and service alive: green dot. */
    RUNNING,
    /** Model loading/unloading: amber pulse. */
    LOADING,
    /** Stopped/crashed/error while Use Local Model is ON: red dot. */
    ERROR,
    /** Model loaded in memory but "Use Local Model" wiring is OFF: amber dot. */
    CLI_OFF,
    /** Idle or no loaded model with Local Mode OFF: muted gray. */
    IDLE,
}

/**
 * Pure status-to-indicator mapping shared by the terminal extra-keys bar and JVM unit tests.
 * Unexpected engine death (loaded status but dead service) while wiring is ON stays red so the
 * user notices inside the terminal instead of tapping into nothing.
 */
object LocalModelStatusIndicator {
    /** Any stopped phase without an explicit user unload is an unexpected stop/crash. */
    fun isCrashStopped(status: EngineStatus): Boolean =
        status.phase == "stopped" && !status.userRequestedUnload

    fun visual(
        status: EngineStatus,
        localModeOn: Boolean,
        serviceAlive: Boolean = true,
    ): LocalModelStatusVisual {
        val loaded = (status.phase == "loaded" || status.phase == "running") && !status.userRequestedUnload
        if (!localModeOn) {
            return if (loaded) LocalModelStatusVisual.CLI_OFF else LocalModelStatusVisual.IDLE
        }
        return when (status.phase) {
            "loaded", "running" -> if (!status.userRequestedUnload && serviceAlive) {
                LocalModelStatusVisual.RUNNING
            } else {
                LocalModelStatusVisual.ERROR
            }
            "loading", "unloading" -> LocalModelStatusVisual.LOADING
            "error" -> LocalModelStatusVisual.ERROR
            "stopped" -> if (isCrashStopped(status)) {
                LocalModelStatusVisual.ERROR
            } else {
                LocalModelStatusVisual.IDLE
            }
            else -> LocalModelStatusVisual.IDLE
        }
    }

    /**
     * Status text derived only from the live engine phase (plus local-mode and service liveness),
     * never from stale stored error fields. Shared by the terminal bar description/quick sheet.
     */
    fun statusLabel(
        status: EngineStatus,
        localModeOn: Boolean,
        serviceAlive: Boolean = true,
    ): String {
        return when (visual(status, localModeOn, serviceAlive)) {
            LocalModelStatusVisual.RUNNING ->
                if (status.phase == "running") "Running" else "Loaded"
            LocalModelStatusVisual.CLI_OFF -> "Loaded · CLI OFF"
            LocalModelStatusVisual.LOADING -> "Loading"
            LocalModelStatusVisual.ERROR ->
                if (status.phase == "stopped") "Stopped" else "Error"
            LocalModelStatusVisual.IDLE -> "Unloaded"
        }
    }

    fun labelKey(visual: LocalModelStatusVisual): String = when (visual) {
        LocalModelStatusVisual.RUNNING -> "Running"
        LocalModelStatusVisual.CLI_OFF -> "Loaded · CLI OFF"
        LocalModelStatusVisual.LOADING -> "Loading"
        LocalModelStatusVisual.ERROR -> "Error"
        LocalModelStatusVisual.IDLE -> "Unloaded"
    }

    /** Compact GPU/CPU backend label for the quick-control sheet. */
    fun backendShortLabel(backend: String?): String {
        val lower = backend?.lowercase().orEmpty()
        return when {
            lower.contains("npu") -> "NPU"
            lower.contains("gpu") || lower.contains("opencl") || lower.contains("adreno") -> "GPU"
            else -> "CPU"
        }
    }
}

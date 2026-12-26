package com.termfold.app.llm

import java.io.File
import java.util.Locale

/**
 * Compact runtime diagnostics shown in Settings -> Local Models -> Backend diagnostics.
 * Keeping these pure makes the mmproj / OpenCL-cache decisions JVM-testable without native code.
 */
object LocalRuntimeDiagnostics {
    const val MMPROJ_SAVING_MB = 644
    const val MMPROJ_DEFERRED = "deferred (vision off · ~${MMPROJ_SAVING_MB} MB saved)"

    fun mmprojStatus(config: LoadConfig?): String? {
        if (config == null) return null
        val path = config.mmprojPath?.trim()
        if (config.engine == EngineKind.MNN) {
            return "deferred (not supported by MNN)"
        }
        if (path.isNullOrBlank()) {
            return if (config.engine == EngineKind.LITERT_LM) {
                "deferred (vision off)"
            } else {
                MMPROJ_DEFERRED
            }
        }
        return if (path == "builtin") {
            "loaded (builtin)"
        } else {
            "loaded (${File(path).name})"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}

package com.termfold.app.llm

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.StatFs
import java.io.File
import java.util.Locale
import kotlin.math.max

/**
 * Real RAM + free-storage preflight used before every model download and load.
 *
 * The arithmetic is kept in a pure function so JVM tests can pin the 75% rule, KV-cache growth
 * and storage headroom without an Android device.
 */
data class PreflightRequest(
    val modelBytes: Long,
    val contextSize: Int,
    val availableRamBytes: Long,
    val availableStorageBytes: Long,
    val kvBytesPerToken: Long = PreflightGuard.DEFAULT_KV_BYTES_PER_TOKEN,
    val runtimeOverheadBytes: Long = PreflightGuard.DEFAULT_RUNTIME_OVERHEAD_BYTES,
    val storageHeadroomBytes: Long = PreflightGuard.DEFAULT_STORAGE_HEADROOM_BYTES,
    val ramBudgetFraction: Double = PreflightGuard.RAM_BUDGET_FRACTION,
    val ramWarnFraction: Double = PreflightGuard.RAM_WARN_FRACTION,
)

data class PreflightResult(
    val estimatedKvBytes: Long,
    /** Full estimated resident cost: model bytes + KV cache + fixed runtime overhead. */
    val estimatedRamBytes: Long,
    val ramLimitBytes: Long,
    val requiredStorageBytes: Long,
    val availableRamBytes: Long,
    val availableStorageBytes: Long,
    val availableRamOk: Boolean,
    val freeSpaceOk: Boolean,
    val ramWarning: Boolean,
    val ramOverLimitBytes: Long,
    val storageShortfallBytes: Long,
    val warning: String?,
    val blockReason: String?,
) {
    val canLoad: Boolean get() = availableRamOk && freeSpaceOk
    val canDownload: Boolean get() = freeSpaceOk
}

object PreflightGuard {

    /** 75% of real ActivityManager.MemoryInfo.availMem. */
    const val RAM_BUDGET_FRACTION = 0.75
    const val RAM_WARN_FRACTION = 0.60

    /** 2 (K+V) * 32 layers * 8 KV heads * 128 head-dim * ~1.06 bytes for q8_0. */
    const val DEFAULT_KV_BYTES_PER_TOKEN = 69_632L
    const val DEFAULT_RUNTIME_OVERHEAD_BYTES = 64L * 1024 * 1024
    const val DEFAULT_STORAGE_HEADROOM_BYTES = 128L * 1024 * 1024

    fun defaultKvBytesPerToken(engine: EngineKind): Long = when (engine) {
        EngineKind.LLAMA_CPP -> DEFAULT_KV_BYTES_PER_TOKEN
        EngineKind.LITERT_LM -> 32_768L
        EngineKind.MNN -> 32_768L
    }

    fun check(request: PreflightRequest): PreflightResult {
        val modelBytes = max(0L, request.modelBytes)
        val nCtx = max(1, request.contextSize).toLong()
        val kvBytes = max(0L, request.kvBytesPerToken) * nCtx
        val overhead = max(0L, request.runtimeOverheadBytes)
        val estimatedRam = modelBytes + kvBytes + overhead
        val budgetFraction = request.ramBudgetFraction.coerceIn(0.05, 1.0)
        val limit = (max(0L, request.availableRamBytes) * budgetFraction).toLong()
        val availableRamOk = estimatedRam <= limit
        val requiredStorage = modelBytes + max(0L, request.storageHeadroomBytes)
        val freeSpaceOk = max(0L, request.availableStorageBytes) >= requiredStorage
        val warnLimit = (max(0L, request.availableRamBytes) * request.ramWarnFraction.coerceIn(0.0, budgetFraction)).toLong()
        val warning = when {
            !availableRamOk -> "Estimated RAM ${formatBytes(estimatedRam)} exceeds the 75% safe limit " +
                "${formatBytes(limit)} of ${formatBytes(request.availableRamBytes)} available."
            estimatedRam > warnLimit -> "Estimated RAM ${formatBytes(estimatedRam)} is above " +
                "${(request.ramWarnFraction * 100).toInt()}% of currently available RAM."
            else -> null
        }
        val blockReason = when {
            !freeSpaceOk -> "Not enough free storage: need ${formatBytes(requiredStorage)}, " +
                "${formatBytes(max(0L, request.availableStorageBytes))} free."
            !availableRamOk -> "Not enough available RAM: estimated ${formatBytes(estimatedRam)} " +
                "(model + KV cache + runtime) exceeds 75% of ${formatBytes(request.availableRamBytes)} available."
            else -> null
        }
        return PreflightResult(
            estimatedKvBytes = kvBytes,
            estimatedRamBytes = estimatedRam,
            ramLimitBytes = limit,
            requiredStorageBytes = requiredStorage,
            availableRamBytes = max(0L, request.availableRamBytes),
            availableStorageBytes = max(0L, request.availableStorageBytes),
            availableRamOk = availableRamOk,
            freeSpaceOk = freeSpaceOk,
            ramWarning = warning != null && availableRamOk,
            ramOverLimitBytes = max(0L, estimatedRam - limit),
            storageShortfallBytes = max(0L, requiredStorage - max(0L, request.availableStorageBytes)),
            warning = warning,
            blockReason = blockReason,
        )
    }

    /** Reads real `ActivityManager.MemoryInfo.availMem` and the real free bytes on app storage. */
    fun preflight(
        context: Context,
        modelBytes: Long,
        contextSize: Int,
        engine: EngineKind,
        storagePath: File = context.filesDir,
    ): PreflightResult {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val availableStorage = runCatching { StatFs(storagePath.absolutePath).availableBytes }.getOrDefault(0L)
        return check(
            PreflightRequest(
                modelBytes = modelBytes,
                contextSize = contextSize,
                availableRamBytes = info.availMem.coerceAtLeast(0L),
                availableStorageBytes = availableStorage,
                kvBytesPerToken = defaultKvBytesPerToken(engine),
            ),
        )
    }

    /** Current process RSS in MB, preferring /proc/self/statm and falling back to Debug.MemoryInfo. */
    fun currentRssMb(): Double {
        val pageKb = 4096L
        runCatching {
            val statm = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
            val residentPages = statm.getOrNull(1)?.toLongOrNull() ?: 0L
            if (residentPages > 0L) {
                return residentPages * pageKb / 1024.0
            }
        }
        return runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            info.totalPss / 1024.0
        }.getOrDefault(0.0)
    }

    fun availableRamBytes(context: Context): Long {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem.coerceAtLeast(0L)
    }

    /** Real host-wide available RAM in MB from `/proc/meminfo` (used inside `:local_llm`). */
    fun availableRamMb(): Long? {
        val text = runCatching { File("/proc/meminfo").readText() }.getOrNull() ?: return null
        val kb = Regex("""(?m)^MemAvailable:\s*(\d+)\s*kB""").find(text)?.groupValues?.getOrNull(1)
            ?.toLongOrNull() ?: return null
        return kb / 1024L
    }

    fun availableStorageBytes(context: Context, path: File = context.filesDir): Long =
        runCatching { StatFs(path.absolutePath).availableBytes }.getOrDefault(0L)

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.0f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}

package com.termfold.app.llm

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Environment
import android.os.StatFs
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Real RAM + free-storage preflight used before every model download and load.
 *
 * Downloads are gated by storage only: Android's momentary `availMem` is a cache-accounting
 * number, not a reason to refuse a multi-GB download on a 16 GB phone. Loading is gated by the
 * 65% total-RAM budget and, when free RAM is momentarily tight on a >=12 GB device, asks for an
 * explicit "load anyway" confirmation instead of hard-blocking.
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
    /** ActivityManager.MemoryInfo.totalMem; 0 keeps the legacy availMem-only rule for tests. */
    val totalRamBytes: Long = 0L,
    val totalRamBudgetFraction: Double = PreflightGuard.TOTAL_RAM_BUDGET_FRACTION,
    /** Large MoE disk streaming: keep routed experts mmap-backed and budget only resident RAM. */
    val moeStreaming: Boolean = false,
    /** True when shared AKN ForgeFactory was requested but All Files Access is not granted. */
    val storageAccessRequired: Boolean = false,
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
    val totalRamBytes: Long = 0L,
    val totalRamLimitBytes: Long = 0L,
    val totalRamOk: Boolean = true,
    val needsLowRamConfirmation: Boolean = false,
    /** Yellow, non-blocking download note when RAM is tight but storage is fine. */
    val downloadAdvisory: String? = null,
    val moeStreaming: Boolean = false,
    val residentModelBytes: Long = 0L,
    /** Shared AKN ForgeFactory is unwritable because MANAGE_EXTERNAL_STORAGE is missing. */
    val storageAccessRequired: Boolean = false,
) {
    /** Load needs storage plus the hard total-RAM budget; low momentary RAM may be overridden. */
    val canLoad: Boolean get() = freeSpaceOk && totalRamOk && (availableRamOk || needsLowRamConfirmation)

    /** Download is deliberately independent of momentary availMem. */
    val canDownload: Boolean get() = freeSpaceOk
}

object PreflightGuard {

    /** 75% of real ActivityManager.MemoryInfo.availMem. */
    const val RAM_BUDGET_FRACTION = 0.75
    const val RAM_WARN_FRACTION = 0.60

    /** A model should never ask for more than 65% of the device's physical RAM. */
    const val TOTAL_RAM_BUDGET_FRACTION = 0.65

    /** Phones with at least 12 GB can usually reclaim cached pages; smaller phones stay strict. */
    const val LOW_RAM_OVERRIDE_MIN_TOTAL_BYTES = 12L * 1024 * 1024 * 1024

    const val LOW_RAM_NOW_WARNING = "Low free RAM right now — close background apps or load anyway"

    const val FORGE_FACTORY_ACCESS_PROMPT = "Grant All Files Access for AKN ForgeFactory"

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
        val streaming = request.moeStreaming
        // Streaming large MoE models only keep the non-expert/resident share in RAM; full weights
        // remain mmap-backed in shared storage and are budgeted by the storage check below.
        val residentModel = if (streaming) MoeDetector.residentEstimateBytes(modelBytes) else modelBytes
        val nCtx = max(1, request.contextSize).toLong()
        val kvBytes = max(0L, request.kvBytesPerToken) * nCtx
        val overhead = max(0L, request.runtimeOverheadBytes)
        val estimatedRam = residentModel + kvBytes + overhead
        val budgetFraction = request.ramBudgetFraction.coerceIn(0.05, 1.0)
        val limit = (max(0L, request.availableRamBytes) * budgetFraction).toLong()
        val availableRamOk = estimatedRam <= limit

        val totalRam = max(0L, request.totalRamBytes)
        val hasTotalRam = totalRam > 0L
        val totalBudgetFraction = request.totalRamBudgetFraction.coerceIn(0.05, 1.0)
        val totalLimit = if (hasTotalRam) (totalRam * totalBudgetFraction).toLong() else 0L
        val streamingNeedsLargePhone = streaming && hasTotalRam &&
            totalRam < MoeDetector.MIN_STREAMING_TOTAL_RAM_BYTES
        val totalRamOk = (!hasTotalRam || estimatedRam <= totalLimit) && !streamingNeedsLargePhone
        val lowFreeRamOverride = hasTotalRam &&
            totalRam >= LOW_RAM_OVERRIDE_MIN_TOTAL_BYTES &&
            !availableRamOk &&
            totalRamOk

        val storageAccessMissing = request.storageAccessRequired
        val rawStorage = max(0L, request.availableStorageBytes)
        val requiredStorage = modelBytes + max(0L, request.storageHeadroomBytes)
        val freeSpaceOk = !storageAccessMissing && rawStorage >= requiredStorage
        val warnLimit = (max(0L, request.availableRamBytes) * request.ramWarnFraction.coerceIn(0.0, budgetFraction)).toLong()
        val warning = when {
            streamingNeedsLargePhone -> "MoE Disk Streaming needs at least 12 GB of total RAM " +
                "(${formatBytes(totalRam)} detected). Choose a smaller model."
            !totalRamOk -> "Estimated RAM ${formatBytes(estimatedRam)} exceeds 65% of this device's " +
                "${formatBytes(totalRam)} total RAM (${formatBytes(totalLimit)}). Choose a smaller model or quant."
            lowFreeRamOverride -> LOW_RAM_NOW_WARNING
            !availableRamOk -> "Estimated RAM ${formatBytes(estimatedRam)} exceeds the 75% safe limit " +
                "${formatBytes(limit)} of ${formatBytes(request.availableRamBytes)} available."
            estimatedRam > warnLimit -> "Estimated RAM ${formatBytes(estimatedRam)} is above " +
                "${(request.ramWarnFraction * 100).toInt()}% of currently available RAM."
            else -> null
        }
        val blockReason = when {
            storageAccessMissing -> FORGE_FACTORY_ACCESS_PROMPT
            !freeSpaceOk -> "Not enough free storage: need ${formatBytes(requiredStorage)}, " +
                "${formatBytes(rawStorage)} free."
            streamingNeedsLargePhone -> "MoE Disk Streaming needs at least 12 GB total RAM " +
                "(device has ${formatBytes(totalRam)})."
            !totalRamOk -> "Not enough device RAM: estimated ${formatBytes(estimatedRam)} " +
                "(model + KV cache + runtime) exceeds 65% of ${formatBytes(totalRam)} total RAM."
            !availableRamOk && !lowFreeRamOverride -> "Not enough available RAM: estimated ${formatBytes(estimatedRam)} " +
                "(model + KV cache + runtime) exceeds 75% of ${formatBytes(request.availableRamBytes)} available."
            else -> null
        }
        val downloadAdvisory = when {
            storageAccessMissing -> null
            !freeSpaceOk -> null
            streamingNeedsLargePhone -> null
            !totalRamOk -> "This model is estimated at ${formatBytes(estimatedRam)}, above the 65% " +
                "device-RAM budget (${formatBytes(totalLimit)}). You can still download it, but it may not load here."
            !availableRamOk -> "Low free RAM right now. You can still download it; close background apps before loading."
            else -> null
        }
        return PreflightResult(
            estimatedKvBytes = kvBytes,
            estimatedRamBytes = estimatedRam,
            ramLimitBytes = limit,
            requiredStorageBytes = requiredStorage,
            availableRamBytes = max(0L, request.availableRamBytes),
            availableStorageBytes = rawStorage,
            availableRamOk = availableRamOk,
            freeSpaceOk = freeSpaceOk,
            ramWarning = warning != null && availableRamOk,
            ramOverLimitBytes = max(0L, estimatedRam - limit),
            storageShortfallBytes = if (storageAccessMissing) 0L else max(0L, requiredStorage - rawStorage),
            warning = warning,
            blockReason = blockReason,
            totalRamBytes = totalRam,
            totalRamLimitBytes = totalLimit,
            totalRamOk = totalRamOk,
            needsLowRamConfirmation = lowFreeRamOverride,
            downloadAdvisory = downloadAdvisory,
            moeStreaming = streaming,
            residentModelBytes = residentModel,
            storageAccessRequired = storageAccessMissing,
        )
    }

    /** Reads real `ActivityManager.MemoryInfo.availMem`/`totalMem` and real free app storage. */
    fun preflight(
        context: Context,
        modelBytes: Long,
        contextSize: Int,
        engine: EngineKind,
        storagePath: File = context.filesDir,
        moeStreaming: Boolean = false,
        storageAccessRequired: Boolean = false,
    ): PreflightResult {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val missingForgeAccess = storageAccessRequired ||
            (isForgeFactoryPath(storagePath) && !LocalModelStore.hasStoragePermission(context))
        val availableStorage = if (missingForgeAccess) 0L else probeStorage(context, storagePath).availableBytes
        return check(
            PreflightRequest(
                modelBytes = modelBytes,
                contextSize = contextSize,
                availableRamBytes = info.availMem.coerceAtLeast(0L),
                availableStorageBytes = availableStorage,
                kvBytesPerToken = defaultKvBytesPerToken(engine),
                totalRamBytes = totalRamBytes(context, info),
                moeStreaming = moeStreaming,
                storageAccessRequired = missingForgeAccess,
            ),
        )
    }

    /**
     * Converts a `/proc/self/statm` resident-page count to MiB (shown as MB). One 4 KiB page is
     * 4096 bytes, so the byte count must be divided by 1024 * 1024 — never by 1024 alone, which
     * reports KiB as MB (e.g. 4.67 GB showed up as 4,893,760 MB).
     */
    fun residentPagesToMb(residentPages: Long, pageBytes: Long = 4096L): Double {
        if (residentPages <= 0L || pageBytes <= 0L) return 0.0
        return residentPages.toDouble() * pageBytes.toDouble() / (1024.0 * 1024.0)
    }

    /** Converts a KiB figure (`VmRSS`/`totalPss`) to MiB; 4,893,760 KiB -> 4,779.0625 MB. */
    fun rssKiBToMb(rssKiB: Long): Double {
        if (rssKiB <= 0L) return 0.0
        return rssKiB.toDouble() / 1024.0
    }

    /** Compact MB label, e.g. 4779.0625 -> "4779 MB". */
    fun formatRssMb(rssMb: Double): String {
        val mb = if (rssMb.isFinite() && rssMb > 0.0) rssMb.roundToLong() else 0L
        return "$mb MB"
    }

    /** GB label when RSS is at least 1 GiB, e.g. 4779.0625 -> "4.67 GB". */
    fun formatRssGb(rssMb: Double): String? {
        if (!rssMb.isFinite() || rssMb < 1024.0) return null
        return String.format(Locale.US, "%.2f GB", rssMb / 1024.0)
    }

    /** Full telemetry label, e.g. "4779 MB · 4.67 GB". */
    fun formatRssLabel(rssMb: Double): String =
        listOfNotNull(formatRssMb(rssMb), formatRssGb(rssMb)).joinToString(" · ")

    /** Short label for compact subtitles, e.g. "4.67 GB" or "512 MB". */
    fun formatRssShort(rssMb: Double): String =
        formatRssGb(rssMb) ?: formatRssMb(rssMb)

    /** Current process RSS in MB, preferring /proc/self/statm and falling back to Debug.MemoryInfo. */
    fun currentRssMb(): Double {
        val pageBytes = 4096L
        runCatching {
            val statm = File("/proc/self/statm").readText().trim().split(Regex("\\s+"))
            val residentPages = statm.getOrNull(1)?.toLongOrNull() ?: 0L
            if (residentPages > 0L) {
                return residentPagesToMb(residentPages, pageBytes)
            }
        }
        return runCatching {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            rssKiBToMb(info.totalPss.toLong())
        }.getOrDefault(0.0)
    }

    fun availableRamBytes(context: Context): Long {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem.coerceAtLeast(0L)
    }

    fun totalRamBytes(context: Context): Long {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return totalRamBytes(context, info)
    }

    private fun totalRamBytes(context: Context, info: ActivityManager.MemoryInfo): Long {
        if (info.totalMem > 0L) return info.totalMem
        runCatching {
            val text = File("/proc/meminfo").readText()
            Regex("""(?m)^MemTotal:\s*(\d+)\s*kB""").find(text)?.groupValues?.get(1)
                ?.toLongOrNull()?.let { return it * 1024L }
        }
        return 0L
    }

    /** Real host-wide available RAM in MB from `/proc/meminfo` (used inside `:local_llm`). */
    fun availableRamMb(): Long? {
        val text = runCatching { File("/proc/meminfo").readText() }.getOrNull() ?: return null
        val kb = Regex("""(?m)^MemAvailable:\s*(\d+)\s*kB""").find(text)?.groupValues?.getOrNull(1)
            ?.toLongOrNull() ?: return null
        return kb / 1024L
    }

    /**
     * 64-bit free-space probe for [path]. Non-existent folders (such as a fresh
     * `AKN ForgeFactory/gguf/`) are walked up to their nearest existing parent; if `StatFs` still
     * cannot run, the external-storage root, app `filesDir`, and finally `File.usableSpace` are
     * tried. Every byte count stays a Long so large volumes above 2 GiB are never truncated.
     */
    fun probeStorage(context: Context, path: File = context.filesDir): StorageProbeResult {
        val fallbacks = ArrayList<File>(2)
        runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { fallbacks += it }
        runCatching { context.filesDir }.getOrNull()?.let { fallbacks += it }
        return probeStorage(
            path = path,
            fallbackPaths = fallbacks,
        )
    }

    internal fun nearestExistingDirectory(
        path: File,
        isDirectory: (File) -> Boolean = { it.isDirectory },
    ): File? {
        var current: File? = path.absoluteFile
        val visited = HashSet<String>()
        while (current != null && visited.add(current.path)) {
            if (isDirectory(current)) return current
            current = current.parentFile
        }
        return null
    }

    internal fun probeStorage(
        path: File,
        fallbackPaths: List<File> = emptyList(),
        isDirectory: (File) -> Boolean = { it.isDirectory },
        statAvailableBytes: (File) -> Long = { dir -> StatFs(dir.absolutePath).availableBytes },
        usableSpaceBytes: (File) -> Long = { dir -> dir.usableSpace },
    ): StorageProbeResult {
        val candidates = ArrayList<File>()
        nearestExistingDirectory(path, isDirectory)?.let { candidates += it }
        fallbackPaths.forEach { fallback ->
            nearestExistingDirectory(fallback, isDirectory)?.let { dir ->
                if (candidates.none { it.absolutePath == dir.absolutePath }) candidates += dir
            }
        }
        var resolved: String? = null
        // First try 64-bit StatFs on every candidate directory (requested parent, external root,
        // app files dir). Only if all of those throw do we fall back to File.usableSpace.
        for (dir in candidates) {
            resolved = dir.absolutePath
            val stat = runCatching { statAvailableBytes(dir).coerceAtLeast(0L) }.getOrNull()
            if (stat != null) return StorageProbeResult(stat, dir.absolutePath)
        }
        for (dir in candidates) {
            val usable = runCatching { usableSpaceBytes(dir).coerceAtLeast(0L) }.getOrNull()
            if (usable != null) return StorageProbeResult(usable, dir.absolutePath)
        }
        return StorageProbeResult(0L, resolved)
    }

    internal fun isForgeFactoryPath(path: File): Boolean {
        var current: File? = path.absoluteFile
        val visited = HashSet<String>()
        while (current != null && visited.add(current.path)) {
            if (current.name == ForgeFactory.ROOT_NAME) return true
            current = current.parentFile
        }
        return false
    }

    fun availableStorageBytes(context: Context, path: File = context.filesDir): Long =
        probeStorage(context, path).availableBytes

    data class StorageProbeResult(
        val availableBytes: Long,
        val resolvedPath: String? = null,
    )

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.0f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}

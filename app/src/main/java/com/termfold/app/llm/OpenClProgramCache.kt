package com.termfold.app.llm

import android.content.Context
import android.system.Os
import java.io.File

/**
 * Keeps llama.cpp's OpenCL program/kernel cache inside app-private storage in the isolated
 * `:local_llm` process. The cache is keyed by driver/device/kernel source, so later loads reuse
 * compiled binaries instead of recompiling OpenCL programs from source every time.
 *
 * `ggml-opencl` reads `GGML_OPENCL_KERNEL_CACHE_DIR`; the older/alias names are exported as well
 * for runtimes built from different upstream snapshots. Android leaves `TMPDIR` unset, so the
 * upstream default (`std::filesystem::temp_directory_path`) can disable the cache unless this is
 * configured before the native backend initializes.
 */
object OpenClProgramCache {
    const val CACHE_SUBDIR = "opencl_cache"
    const val KERNEL_CACHE_ENV = "GGML_OPENCL_KERNEL_CACHE_DIR"

    val CACHE_ENV_KEYS = listOf(
        KERNEL_CACHE_ENV,
        "GGML_OPENCL_CACHE_DIR",
        "CL_CACHE_DIR",
        "XDG_CACHE_HOME",
        "TMPDIR",
    )

    @Volatile
    private var configuredDirPath: String? = null

    data class CacheStats(
        val path: String,
        val fileCount: Int,
        val totalBytes: Long,
    ) {
        val hit: Boolean get() = fileCount > 0
        val label: String
            get() = "${if (hit) "hit" else "miss"} · $fileCount files · " +
                LocalRuntimeDiagnostics.formatBytes(totalBytes)
    }

    fun stats(dir: File): CacheStats {
        val files = runCatching {
            dir.walkTopDown().filter { it.isFile }.toList()
        }.getOrDefault(emptyList())
        return CacheStats(
            path = dir.absolutePath,
            fileCount = files.size,
            totalBytes = files.sumOf { it.length() },
        )
    }

    /** Compact diagnostics line for Backend diagnostics; null until configure() ran. */
    fun diagnosticLine(): String? {
        val path = configuredDirPath ?: return null
        return stats(File(path)).label
    }

    fun cacheDir(context: Context): File =
        File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }

    internal fun environment(cacheDirPath: String): Map<String, String> =
        CACHE_ENV_KEYS.associateWith { cacheDirPath }

    /**
     * Creates the cache directory and exports its absolute path to the current (`:local_llm`)
     * process environment. Must run before the first engine/model load.
     */
    fun configure(
        context: Context,
        setenv: (String, String) -> Unit = { name, value -> Os.setenv(name, value, true) },
    ): File {
        val dir = cacheDir(context)
        val path = dir.absolutePath
        configuredDirPath = path
        environment(path).forEach { (name, value) ->
            runCatching { setenv(name, value) }
        }
        return dir
    }
}

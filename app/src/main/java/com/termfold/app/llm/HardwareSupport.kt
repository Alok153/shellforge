package com.termfold.app.llm

import java.io.File
import java.util.Locale

/**
 * Pure hardware/runtime capability probes used by the hardware selector and the engine config
 * builders. Everything that touches the Android system is isolated behind injectable callbacks so
 * JVM unit tests can cover every branch deterministically.
 */
data class LlamaRuntimeCapabilities(
    val openClAvailable: Boolean = false,
    val adreno: Boolean = false,
    val npuAvailable: Boolean = false,
    val openClNote: String = "",
    val npuNote: String = "",
)

object OpenClRuntime {
    val vendorLibraryCandidates: List<String> = listOf(
        "/vendor/lib64/libOpenCL_adreno.so",
        "/vendor/lib64/libOpenCL.so",
        "/system/lib64/libOpenCL.so",
        "/odm/lib64/libOpenCL.so",
    )

    val icdVendorDirectories: List<String> = listOf(
        "/system/vendor/Khronos/OpenCL/vendors",
        "/vendor/etc/OpenCL/vendors",
        "/system/etc/OpenCL/vendors",
        "/odm/etc/OpenCL/vendors",
        "/etc/OpenCL/vendors",
    )

    private val adrenoHints = listOf(
        "adreno", "qcom", "qualcomm", "kalama", "taro", "lahaina", "sun", "pineapple",
        "dipper", "crow", "rodin", "cliffs", "monaco", "vienna", "parrot", "sm6", "sm7",
        "sm8", "sm9", "msm", "sdm",
    )

    /** True when a vendor OpenCL library or an ICD manifest directory is present. */
    fun hasDeviceOpenCl(
        exists: (String) -> Boolean,
        listDir: (String) -> List<String> = { emptyList() },
    ): Boolean {
        if (vendorLibraryCandidates.any(exists)) return true
        return icdVendorDirectories.any { dir ->
            runCatching { listDir(dir).any { it.endsWith(".icd", ignoreCase = true) } }.getOrDefault(false)
        }
    }

    /** Best-effort Adreno detection from hardware/build strings. */
    fun isAdreno(hardware: String, soc: String = "", gpu: String = ""): Boolean {
        val text = "$hardware $soc $gpu".lowercase(Locale.US)
        if (text.isBlank()) return false
        return adrenoHints.any { text.contains(it) }
    }

    data class DeviceOpenCl(
        val openClAvailable: Boolean,
        val adreno: Boolean,
        val note: String,
    )

    /**
     * Production probe. Called from the `:local_llm` process (or GPU-capable backend). Never
     * throws when a path is missing; a missing runtime simply means CPU fallback.
     */
    fun detectDevice(
        exists: (String) -> Boolean = { path -> runCatching { File(path).exists() }.getOrDefault(false) },
        listDir: (String) -> List<String> = { dir ->
            runCatching { File(dir).listFiles()?.map { it.name } ?: emptyList() }.getOrDefault(emptyList())
        },
        hardware: String = runCatching { android.os.Build.HARDWARE ?: "" }.getOrDefault(""),
        soc: String = runCatching { android.os.Build.SOC_MODEL ?: "" }.getOrDefault(""),
        gpu: String = runCatching { readSystemProperty("ro.hardware.egl") }.getOrDefault("")
            .ifBlank { runCatching { readSystemProperty("ro.hardware.vulkan") }.getOrDefault("") }
            .ifBlank { hardware },
    ): DeviceOpenCl {
        val vendor = hasDeviceOpenCl(exists, listDir)
        val adreno = vendor && isAdreno(hardware, soc, gpu)
        val note = when {
            !vendor -> "No OpenCL ICD or vendor libOpenCL found; CPU fallback"
            adreno -> "Adreno OpenCL runtime detected"
            else -> "OpenCL runtime detected (non-Adreno GPU)"
        }
        return DeviceOpenCl(vendor, adreno, note)
    }

    private fun readSystemProperty(key: String): String =
        runCatching {
            val process = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().use { it.readText().trim() }
        }.getOrDefault("")
}

object NpuRuntime {
    val vendorNpuCandidates: List<String> = listOf(
        "/vendor/lib64/liblitert_npu.so",
        "/vendor/lib64/liblitert_dispatch.so",
        "/vendor/lib64/libQnnHtp.so",
        "/vendor/lib64/libQnnHtpV73Stub.so",
        "/vendor/lib64/libQnnHtpV75Stub.so",
        "/vendor/lib64/libQnnHtpV79Stub.so",
        "/vendor/lib64/libNeuroPilot.so",
        "/vendor/lib64/libapu_mdw.so",
        "/vendor/lib64/libmtk_npu.so",
        "/vendor/lib64/libDsp.so",
        "/vendor/lib64/libdsp.so",
    )

    @Suppress("UNUSED_PARAMETER")
    fun detect(
        exists: (String) -> Boolean = { path -> runCatching { File(path).exists() }.getOrDefault(false) },
        hardware: String = runCatching { android.os.Build.HARDWARE ?: "" }.getOrDefault(""),
        soc: String = runCatching { android.os.Build.SOC_MODEL ?: "" }.getOrDefault(""),
        extraNativeLibs: List<String> = emptyList(),
    ): Boolean {
        if (vendorNpuCandidates.any(exists)) return true
        val libs = extraNativeLibs.map { it.lowercase(Locale.US) }
        if (libs.any { name ->
                name.contains("npu") || name.contains("neuropilot") || name.contains("qnn") ||
                    name.contains("apu") || (name.contains("litert") && name.contains("dispatch"))
            }
        ) {
            return true
        }
        // Device model/hardware strings alone are not sufficient without an accelerator runtime
        // library; flagships without a bundled NPU runtime stay on CPU/GPU rather than claiming NPU.
        return false
    }

    fun explanation(supported: Boolean, engine: EngineKind? = null): String = when {
        engine == EngineKind.LLAMA_CPP -> "NPU acceleration is only available for LiteRT-LM models."
        engine == EngineKind.MNN -> "MNN models use CPU or OpenCL; NPU is only available for LiteRT-LM."
        supported -> "LiteRT-LM NPU / accelerator runtime detected."
        else -> "No supported LiteRT-LM NPU runtime found on this device; use Auto, GPU or CPU."
    }
}

/** Detects sparse/large Mixture-of-Experts models and decides streaming eligibility. */
object MoeDetector {
    const val MIN_STREAMING_TOTAL_RAM_BYTES = 12L * 1024 * 1024 * 1024
    const val LARGE_GGUF_TOTAL_RAM_FRACTION = 0.60
    const val STREAMING_RESIDENT_FRACTION = 0.35
    const val STREAMING_STORAGE_HEADROOM_BYTES = 128L * 1024 * 1024

    private val namePattern = Regex(
        """(?i)(?:\bA\d+(?:\.\d+)?B\b|\bMoE\b|\bmixtral\b|\bdeepseek[-_ ]?r1\b|\bgpt[-_ ]?oss\b|\bqwen3[-_ ]?next\b|\bmoe[-_ ])""",
    )

    private val archHints = setOf(
        "qwen3moe", "qwen2moe", "qwen3next", "deepseek2", "deepseek3", "mixtral", "olmoe",
        "gpt-oss", "gptoss", "gemma4moe", "phimoe", "granitemoe", "dbrx", "moe",
    )

    fun looksLikeMoe(
        name: String,
        tags: Collection<String> = emptyList(),
        architecture: String? = null,
    ): Boolean {
        val arch = architecture?.trim()?.lowercase(Locale.US).orEmpty()
        if (arch.isNotBlank() && archHints.any { arch == it || arch.contains(it) }) return true
        val text = name + " " + tags.joinToString(" ")
        if (namePattern.containsMatchIn(text)) return true
        // "30B A3B" / "35B-A3B" without a hyphen or with spaces is covered by A3B above; also
        // recognise explicit expert tags from Hugging Face / catalog metadata.
        return tags.any { it.equals("moe", ignoreCase = true) || it.contains("a3b", ignoreCase = true) }
    }

    /** A GGUF larger than 60% of physical RAM is treated as a streaming MoE candidate. */
    fun isLargeGguf(
        modelBytes: Long,
        totalRamBytes: Long,
        engine: EngineKind = EngineKind.LLAMA_CPP,
    ): Boolean = engine == EngineKind.LLAMA_CPP &&
        modelBytes > 0L &&
        totalRamBytes > 0L &&
        modelBytes > (totalRamBytes * LARGE_GGUF_TOTAL_RAM_FRACTION).toLong()

    fun isMoeModel(
        name: String,
        tags: Collection<String> = emptyList(),
        architecture: String? = null,
        engine: EngineKind = EngineKind.LLAMA_CPP,
        modelBytes: Long = 0L,
        totalRamBytes: Long = 0L,
        metadataMoe: Boolean = false,
    ): Boolean = metadataMoe ||
        looksLikeMoe(name, tags, architecture) ||
        isLargeGguf(modelBytes, totalRamBytes, engine)

    /**
     * Sparse MoE disk streaming needs a >= 12 GB device and enough free storage for the full
     * mmap-backed weights (experts are paged from storage instead of being copied to RAM).
     */
    fun streamingEligible(
        isMoe: Boolean,
        totalRamBytes: Long,
        availableStorageBytes: Long,
        modelBytes: Long,
        minTotalRamBytes: Long = MIN_STREAMING_TOTAL_RAM_BYTES,
    ): Boolean = isMoe &&
        totalRamBytes >= minTotalRamBytes &&
        modelBytes > 0L &&
        availableStorageBytes >= modelBytes + STREAMING_STORAGE_HEADROOM_BYTES

    fun residentEstimateBytes(modelBytes: Long): Long =
        (modelBytes.coerceAtLeast(0L) * STREAMING_RESIDENT_FRACTION).toLong()

    /** Heuristically scans the beginning of a GGUF file for MoE metadata keys/architecture names. */
    fun ggufFileLooksLikeMoe(file: File, maxBytes: Int = 4 * 1024 * 1024): Boolean {
        if (!file.isFile) return false
        return runCatching {
            val buffer = ByteArray(maxBytes)
            val read = file.inputStream().use { input ->
                var total = 0
                while (total < buffer.size) {
                    val n = input.read(buffer, total, buffer.size - total)
                    if (n <= 0) break
                    total += n
                }
                total
            }
            if (read <= 0) return@runCatching false
            val text = String(buffer, 0, read, Charsets.ISO_8859_1).lowercase(Locale.US)
            val keys = listOf(
                "expert_count", "expert_used_count", "expert_shared_count", "moe_",
                "qwen3moe", "qwen2moe", "deepseek2", "deepseek3", "mixtral", "olmoe",
                "gpt-oss", "gemma4moe", "phimoe", "granitemoe", "dbrx",
            )
            keys.any { text.contains(it) }
        }.getOrDefault(false)
    }
}

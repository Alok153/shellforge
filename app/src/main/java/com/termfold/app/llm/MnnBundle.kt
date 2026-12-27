package com.termfold.app.llm

import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Validated set of files required by an MNN-LLM model directory. */
data class MnnBundleValidation(
    val configFile: File,
    val llmConfigFile: File,
    val modelFile: File?,
    val weightFile: File?,
    val tokenizerFile: File?,
    val missing: List<String> = emptyList(),
    val zeroByte: List<String> = emptyList(),
    val invalidJson: List<String> = emptyList(),
) {
    val valid: Boolean get() = missing.isEmpty() && zeroByte.isEmpty() && invalidJson.isEmpty()

    /** Exact user-facing summary naming every missing/zero-byte file. */
    val summary: String
        get() = buildString {
            if (missing.isNotEmpty()) {
                append("Missing required file")
                if (missing.size > 1) append('s')
                append(": ").append(missing.joinToString(", "))
            }
            if (zeroByte.isNotEmpty()) {
                if (isNotEmpty()) append("; ")
                append("Zero-byte file")
                if (zeroByte.size > 1) append('s')
                append(": ").append(zeroByte.joinToString(", "))
            }
            if (invalidJson.isNotEmpty()) {
                if (isNotEmpty()) append("; ")
                append("Invalid JSON: ").append(invalidJson.joinToString(", "))
            }
        }.ifBlank { "MNN model bundle is valid" }
}

/**
 * Validates and prepares an MNN model folder without touching native code, so JVM tests cover
 * exact missing/zero-byte diagnostics and app-private runtime config generation.
 */
object MnnBundleValidator {
    private const val GEMMA_JSON = "config.json"
    private const val LLM_CONFIG = "llm_config.json"

    private fun safeFile(dir: File, name: String): File? {
        val clean = name.trim().replace('\\', '/')
        if (clean.isEmpty() || clean.startsWith("/") || clean.split('/').any { it == ".." }) return null
        return File(dir, clean)
    }

    private fun parseObject(file: File): JSONObject? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun validate(modelDir: File): MnnBundleValidation {
        val configFile = File(modelDir, GEMMA_JSON)
        val llmConfigFile = File(modelDir, LLM_CONFIG)
        val missing = ArrayList<String>()
        val zeroByte = ArrayList<String>()
        val invalidJson = ArrayList<String>()

        fun requireFile(file: File?, label: String): File? {
            if (file == null || !file.exists()) {
                if (label !in missing) missing += label
                return null
            }
            if (!file.isFile) {
                if (label !in missing) missing += label
                return null
            }
            if (file.length() <= 0L) {
                if (file.name !in zeroByte) zeroByte += file.name
            }
            return file
        }

        requireFile(configFile, GEMMA_JSON)
        requireFile(llmConfigFile, LLM_CONFIG)

        val configJson = parseObject(configFile)
        if (configFile.isFile && configFile.length() > 0L && configJson == null) {
            invalidJson += GEMMA_JSON
        }
        val llmJson = parseObject(llmConfigFile)
        if (llmConfigFile.isFile && llmConfigFile.length() > 0L && llmJson == null) {
            invalidJson += LLM_CONFIG
        }

        // config.json is the top-level bundle manifest when it names files; llm_config.json is
        // the fallback for models that keep path fields there instead.
        fun declared(key: String): String? =
            configJson?.optString(key)?.trim()?.takeIf { it.isNotEmpty() }
                ?: llmJson?.optString(key)?.trim()?.takeIf { it.isNotEmpty() }

        val declaredModel = declared("llm_model")
        val modelFile: File? = if (declaredModel != null) {
            requireFile(safeFile(modelDir, declaredModel), declaredModel)
        } else {
            val explicit = listOf("llm.mnn").map { File(modelDir, it) }.firstOrNull { it.isFile }
            val anyMnn = modelDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".mnn", ignoreCase = true) }
                ?.minByOrNull { it.name }
            requireFile(explicit ?: anyMnn, if (explicit != null) "llm.mnn" else "llm.mnn")
        }

        val declaredWeight = declared("llm_weight")
        val weightFile: File? = if (declaredWeight != null) {
            // A declared weight filename is authoritative: never silently fall back to another
            // .weight when the named file is missing or zero bytes.
            requireFile(safeFile(modelDir, declaredWeight), declaredWeight)
        } else {
            val weightCandidates = buildList {
                modelFile?.let { add(it.name + ".weight") }
                add("llm.mnn.weight")
                modelDir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".weight", ignoreCase = true) }
                    ?.sortedBy { it.name }
                    ?.forEach { if (it.name !in this) add(it.name) }
            }
            val weightName = weightCandidates.firstOrNull { name ->
                safeFile(modelDir, name)?.isFile == true
            } ?: weightCandidates.firstOrNull()
            if (weightName != null) {
                requireFile(safeFile(modelDir, weightName), weightName)
            } else {
                requireFile(null, "llm.mnn.weight")
            }
        }

        val declaredTokenizer = declared("tokenizer_file")
        val tokenizerFile: File? = if (declaredTokenizer != null) {
            requireFile(safeFile(modelDir, declaredTokenizer), declaredTokenizer)
        } else {
            val candidates = listOf("tokenizer.txt", "tokenizer.mtok")
            val picked = candidates.map { File(modelDir, it) }.firstOrNull { it.isFile }
            if (picked != null) requireFile(picked, picked.name) else requireFile(null, "tokenizer.txt")
        }
        return MnnBundleValidation(
            configFile = configFile,
            llmConfigFile = llmConfigFile,
            modelFile = modelFile,
            weightFile = weightFile,
            tokenizerFile = tokenizerFile,
            missing = missing,
            zeroByte = zeroByte,
            invalidJson = invalidJson,
        )
    }
}

/** Captures MNN runtime diagnostics for the Local Models Details sheet. */
object MnnDiagnostics {
    fun directoryListing(dir: File): String {
        val files = runCatching { dir.listFiles() }.getOrNull()
        if (files == null) return "(cannot read directory ${dir.absolutePath})"
        if (files.isEmpty()) return "(empty directory)"
        return files.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.US) })
            .joinToString("\n") { file ->
                if (file.isDirectory) "${file.name}/ (dir)"
                else "${file.name} (${file.length()} bytes)"
            }
    }

    fun logcatTail(pid: Int, maxLines: Int = 60): String {
        val raw = runCatching {
            val process = ProcessBuilder(
                "logcat", "-d", "--pid=$pid", "-t", maxLines.toString(),
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(2048)
                while (out.length < 128 * 1024) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    out.append(buffer, 0, read)
                }
                out.toString()
            }
            process.waitFor(1500, TimeUnit.MILLISECONDS)
            runCatching { process.destroy() }
            output
        }.getOrElse { "logcat unavailable: ${it.javaClass.simpleName}" }
        val filter = Regex("MNN|mnn|llm|OpenCL|E/")
        val lines = raw.lines()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() && filter.containsMatchIn(it) }
        return if (lines.isEmpty()) "(no matching logcat lines for pid $pid)" else lines.takeLast(maxLines).joinToString("\n")
    }

    fun failureDetails(
        modelDir: File,
        runtimeDir: File? = null,
        reason: String? = null,
        generatedConfig: String? = null,
        includeLogcat: Boolean = true,
        pid: Int = android.os.Process.myPid(),
    ): String = buildString {
        reason?.takeIf { it.isNotBlank() }?.let {
            append("Reason: ").append(it.trim()).append('\n')
        }
        append("Model directory: ").append(modelDir.absolutePath).append('\n')
        append("Directory listing:\n").append(directoryListing(modelDir)).append('\n')
        runtimeDir?.let { dir ->
            append("Runtime directory: ").append(dir.absolutePath).append('\n')
            if (File(dir, "config.json").isFile) {
                append("Runtime config:\n")
                    .append(runCatching { File(dir, "config.json").readText().take(4000) }.getOrDefault("(unreadable)"))
                    .append('\n')
            }
        }
        generatedConfig?.takeIf { it.isNotBlank() }?.let {
            if (it.length <= 4000) append("Generated config:\n").append(it).append('\n')
        }
        if (includeLogcat) {
            append("Logcat (last 60, filtered MNN|mnn|llm|OpenCL|E/, pid=$pid):\n")
            append(logcatTail(pid, 60)).append('\n')
        }
    }.trim()
}

/** Throwable carrying captured directory/logcat diagnostics to LocalLlmErrors.fromThrowable. */
class MnnLoadException(
    message: String,
    override val diagnostics: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause), DiagnosticThrowable

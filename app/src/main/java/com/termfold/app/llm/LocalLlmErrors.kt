package com.termfold.app.llm

import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import javax.net.ssl.SSLException

/**
 * A user-facing local-model failure: a friendly one-line [summary] and [reason], plus a
 * sanitized technical [details] log shown only in the collapsible Details / Copy log dialog.
 *
 * Raw `Throwable.message`, stack traces and internal package/class names never belong in
 * [summary] or [reason]. [details] is passed through [LocalLlmErrors] before it reaches the UI.
 */
/** Throwable that carries multi-line technical diagnostics for the Details sheet. */
interface DiagnosticThrowable {
    val diagnostics: String
}

data class LocalLlmError(
    val summary: String,
    val reason: String = "",
    val details: String = "",
) {
    val message: String
        get() {
            val cleanSummary = LocalLlmErrors.sanitizeText(summary)
            val cleanReason = LocalLlmErrors.sanitizeText(reason)
            return when {
                cleanSummary.isBlank() -> cleanReason.ifBlank { LocalLlmErrors.GENERIC_REASON }
                cleanReason.isBlank() || cleanReason.equals(cleanSummary, ignoreCase = true) -> cleanSummary
                else -> "$cleanSummary $cleanReason"
            }
        }

    fun logText(): String {
        val cleanSummary = LocalLlmErrors.sanitizeText(summary).ifBlank { LocalLlmErrors.GENERIC_REASON }
        val cleanReason = LocalLlmErrors.sanitizeText(reason)
        val cleanDetails = LocalLlmErrors.sanitizeDetails(details)
        return buildString {
            append("Summary: ").append(cleanSummary)
            if (cleanReason.isNotBlank() && !cleanReason.equals(cleanSummary, ignoreCase = true)) {
                append('\n').append("Reason: ").append(cleanReason)
            }
            if (cleanDetails.isNotBlank()) {
                append('\n').append("Details:\n").append(cleanDetails)
            }
        }.trim()
    }
}

/**
 * Shared error formatter for the isolated `:local_llm` service, backends, notifications and the
 * Local Models UI. It maps known native/file/network failures to short actionable sentences and
 * strips package names, class names, exception wrappers and stack frames from every detail log.
 */
object LocalLlmErrors {

    const val SUMMARY_GENERIC = "Local model error"
    const val SUMMARY_LOAD = "Could not load the local model."
    const val SUMMARY_SERVER = "Could not start the localhost server."
    const val NO_DIAGNOSTICS = "No native diagnostic output was captured."

    const val GENERIC_REASON =
        "The local engine reported an error. Open Details for the technical log."
    const val NATIVE_LOAD_REASON = "The native engine library could not be loaded on this device."
    const val OUT_OF_MEMORY_REASON = "Not enough memory is available to load this model."
    const val PERMISSION_REASON = "AKN Foundry does not have permission to open that file."
    const val FILE_NOT_FOUND_REASON = "A required model file or folder could not be found."
    const val MNN_CONFIG_REASON = "The MNN model folder is missing llm_config.json."
    const val GPU_REASON =
        "The GPU/OpenCL runtime could not start. Try the CPU backend or reload the model."
    const val INVALID_REASON = "The model file, configuration, or request is not valid."
    const val CONTEXT_REASON =
        "The request exceeded the loaded model's context window (maxNumTokens / OUT_OF_RANGE). Reduce context or start a new session."
    const val GENERATION_TIMEOUT_REASON =
        "Local generation timed out before completing. Try a smaller prompt or a longer client timeout."
    const val UNSUPPORTED_REASON = "That input or option is not supported by the selected model."
    const val STORAGE_FULL_REASON = "There is not enough free storage space to complete this action."
    const val IO_REASON = "The file or storage operation could not be completed."
    const val NETWORK_REASON = "The online catalog or download could not be reached."
    const val PORT_REASON = "The localhost port is already in use or cannot be opened."
    const val NO_MODEL_REASON = "No local model is loaded yet."
    const val EMPTY_HANDLE_REASON = "The engine did not return a usable model handle."
    const val CANCELLED_REASON = "The operation was cancelled."
    const val TIMEOUT_REASON =
        "The model load stopped making progress and timed out. Check the model file and free RAM, then retry."

    private const val MAX_DETAILS_CHARS = 4_000
    private const val MAX_INLINE_CHARS = 500

    private val CURATED_REASONS = listOf(
        NATIVE_LOAD_REASON,
        OUT_OF_MEMORY_REASON,
        PERMISSION_REASON,
        FILE_NOT_FOUND_REASON,
        MNN_CONFIG_REASON,
        GPU_REASON,
        INVALID_REASON,
        CONTEXT_REASON,
        GENERATION_TIMEOUT_REASON,
        UNSUPPORTED_REASON,
        STORAGE_FULL_REASON,
        IO_REASON,
        NETWORK_REASON,
        PORT_REASON,
        NO_MODEL_REASON,
        EMPTY_HANDLE_REASON,
        CANCELLED_REASON,
        TIMEOUT_REASON,
    )

    private val ANSI = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private val INTERNAL_PACKAGE = Regex(
        """(?i)\b(?:com\.termfold\.app|com\.akn\.shellforge|com\.google\.ai\.edge(?:\.litertlm)?|com\.alibaba\.mnnllm|com\.termux|com\.bytedance\.bytehook|org\.lsposed|java\.(?:lang|io|util|net)|javax\.net|kotlin)[\w.]*""",
    )
    private val QUALIFIED_CLASS = Regex("""\b(?:[a-z][a-z0-9_]*\.){2,}[A-Z][A-Za-z0-9_]*\b""")
    private val EXCEPTION_PREFIX = Regex("""^(?:[A-Za-z_][A-Za-z0-9_]*(?:Exception|Error|Throwable)\s*:\s*)+""")
    private val SENSITIVE_PACKAGE = Regex(
        """(?i)\b(?:com\.termfold\.app|com\.akn\.shellforge|com\.google\.ai\.edge|com\.alibaba\.mnnllm|org\.lsposed|com\.termux|java\.(?:lang|io|util|net)\.|javax\.net\.|kotlin\.)""",
    )
    private val RAW_THROWABLE_HINT = Regex(
        """(?:^|\s)[A-Z][A-Za-z0-9_]*(?:Exception|Error)\s*:|could not initialize class|dlopen failed|unsatisfiedlinkerror|caused by:|suppressed:|[ \t]+at\s+[\w.]+\(|^[ \t]*at\s+[\w.]+\(|\.\.\.\s+\d+\s+more""",
        RegexOption.MULTILINE,
    )
    private val MULTISPACE = Regex("""\s+""")
    private val MANY_BLANK_LINES = Regex("""\n{3,}""")

    /** Formats a caught failure with a caller-supplied friendly summary. */
    fun fromThrowable(
        throwable: Throwable?,
        summary: String,
        fallbackReason: String = GENERIC_REASON,
    ): LocalLlmError {
        val cleanSummary = sanitizeText(summary).ifBlank { SUMMARY_GENERIC }
        var reason = reasonForThrowable(throwable, fallbackReason)
        if (reason == GENERIC_REASON && fallbackReason == GENERIC_REASON) {
            reason = genericReasonWithNativeCause(throwable)
        }
        val details = throwableDetails(throwable)
            .ifBlank { sanitizeDetails(throwable?.message) }
            .ifBlank { NO_DIAGNOSTICS }
        return LocalLlmError(cleanSummary, reason, details)
    }

    /** Wraps an already-friendly message (for example a string resource) with a details log. */
    fun friendly(message: String, details: String? = null): LocalLlmError {
        val clean = sanitizeText(message).ifBlank { SUMMARY_GENERIC }
        val cleanDetails = details?.let { sanitizeDetails(it) }.orEmpty()
            .ifBlank { NO_DIAGNOSTICS }
        return LocalLlmError(summary = clean, reason = "", details = cleanDetails)
    }

    /**
     * Appends real diagnostics (native note/stderr/fallback/device details) to a formatted error
     * so the Details sheet never just repeats the summary/reason.
     */
    fun withDiagnostics(error: LocalLlmError, diagnostics: String?): LocalLlmError {
        val cleanSummary = sanitizeText(error.summary).ifBlank { SUMMARY_GENERIC }
        val cleanReason = sanitizeText(error.reason)
        val cleanExisting = sanitizeDetails(error.details)
        val cleanExtra = sanitizeDetails(diagnostics)
        val existingIsDuplicate = cleanExisting.isBlank() ||
            cleanExisting.equals(NO_DIAGNOSTICS, ignoreCase = true) ||
            cleanExisting.equals(cleanSummary, ignoreCase = true) ||
            cleanExisting.equals(cleanReason, ignoreCase = true) ||
            (cleanReason.isNotBlank() && cleanExisting.equals("Reason: $cleanReason", ignoreCase = true))
        val merged = buildString {
            if (!existingIsDuplicate) append(cleanExisting)
            if (cleanExtra.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(cleanExtra)
            }
        }.trim()
        return error.copy(
            summary = cleanSummary,
            reason = cleanReason,
            details = sanitizeDetails(merged).ifBlank {
                if (cleanReason.isNotBlank()) "Reason: $cleanReason" else NO_DIAGNOSTICS
            },
        )
    }

    /**
     * Converts a persisted/legacy status error into a safe report. Old builds wrote raw
     * `t.message` and class names into `status.json`; those are recognized and replaced with a
     * friendly summary/reason while the sanitized technical text stays behind Details.
     */
    fun fromStored(
        rawError: String?,
        rawDetails: String?,
        fallbackSummary: String,
    ): LocalLlmError? {
        if (rawError.isNullOrBlank() && rawDetails.isNullOrBlank()) return null
        val errorRaw = rawError?.takeIf { it.isNotBlank() }
        val detailRaw = rawDetails?.takeIf { it.isNotBlank() }
        val combined = listOfNotNull(errorRaw, detailRaw).joinToString("\n")
        val fallback = sanitizeText(fallbackSummary).ifBlank { SUMMARY_GENERIC }
        val errorSensitive = errorRaw?.let(::looksRawOrSensitive) == true
        val detailSensitive = detailRaw?.let(::looksRawOrSensitive) == true
        if (errorSensitive || detailSensitive) {
            val friendlySplit = if (!errorSensitive) errorRaw?.let(::splitCuratedMessage) else null
            val summary = if (!errorSensitive && errorRaw != null) {
                friendlySplit?.first ?: sanitizeText(errorRaw).ifBlank { fallback }
            } else {
                fallback
            }
            val reasonSource = if (errorSensitive) combined else detailRaw ?: combined
            val reason = (friendlySplit?.second ?: reasonForText(reasonSource, GENERIC_REASON))
                .takeUnless { it.equals(summary, ignoreCase = true) }
                .orEmpty()
            val detailSource = when {
                !errorSensitive && detailRaw != null -> detailRaw
                errorSensitive && detailRaw != null -> detailRaw
                else -> combined
            }
            val details = sanitizeDetails(detailSource)
                .takeUnless {
                    it.isBlank() ||
                        it.equals(summary, ignoreCase = true) ||
                        (reason.isNotBlank() && it.equals(reason, ignoreCase = true))
                }
                .orEmpty()
                .ifBlank { NO_DIAGNOSTICS }
            return LocalLlmError(summary, reason, details)
        }
        val summary = sanitizeText(errorRaw).ifBlank { fallback }
        val split = errorRaw?.let(::splitCuratedMessage)
        val resolvedSummary = split?.first ?: summary
        val resolvedReason = split?.second.orEmpty()
        val distinctDetail = detailRaw?.takeIf {
            it.trim().isNotEmpty() && !it.trim().equals(errorRaw?.trim(), ignoreCase = true)
        }
        val cleanDetail = sanitizeDetails(distinctDetail).takeUnless {
            // Never echo the friendly one-line summary/reason as the technical "Details" body.
            it.isBlank() ||
                it.equals(resolvedSummary, ignoreCase = true) ||
                it.equals(resolvedReason, ignoreCase = true) ||
                it.equals(errorRaw?.trim(), ignoreCase = true)
        }.orEmpty()
        val details = cleanDetail.ifBlank { NO_DIAGNOSTICS }
        return LocalLlmError(resolvedSummary, resolvedReason, details)
    }

    /** Splits a stored friendly `summary + reason` message back into its two display lines. */
    private fun splitCuratedMessage(raw: String): Pair<String, String>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        CURATED_REASONS.forEach { reason ->
            if (trimmed.length > reason.length && trimmed.endsWith(reason, ignoreCase = true)) {
                val summary = trimmed.dropLast(reason.length).trim()
                if (summary.isNotEmpty()) return summary to reason
            }
        }
        return null
    }

    /** One-line, package-free text that can be appended to friendly labels or API errors. */
    fun sanitizeText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val lines = normalizeLines(raw)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isStackFrame(it) }
        return stripSensitive(lines.joinToString(" ")).take(MAX_INLINE_CHARS).trim()
    }

    /** Multi-line technical log with class names, package paths and stack frames removed. */
    fun sanitizeDetails(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val lines = normalizeLines(raw)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isStackFrame(it) }
        var cleaned = lines.joinToString("\n") { stripSensitive(it) }
        cleaned = MANY_BLANK_LINES.replace(cleaned, "\n\n").trim()
        return if (cleaned.length > MAX_DETAILS_CHARS) {
            cleaned.take(MAX_DETAILS_CHARS).trimEnd() + "…"
        } else {
            cleaned
        }
    }

    /** Returns a curated reason sentence for a raw/legacy error string. */
    fun reasonForText(raw: String?, fallback: String = GENERIC_REASON): String {
        if (raw.isNullOrBlank()) return fallback
        val lower = normalizeLines(raw).joinToString(" ").lowercase(Locale.US)
        return when {
            lower.contains("outofmemory") ||
                lower.contains("out of memory") ||
                lower.contains("cannot allocate") ||
                lower.contains("failed to allocate") ||
                lower.contains("not enough memory") ||
                lower.contains("no memory") ||
                Regex("""\boom\b""").containsMatchIn(lower) -> OUT_OF_MEMORY_REASON

            lower.contains("noclassdeffound") ||
                lower.contains("unsatisfiedlink") ||
                lower.contains("exceptionininitializer") ||
                lower.contains("could not initialize class") ||
                lower.contains("dlopen failed") ||
                lower.contains("findlibrary returned null") ||
                lower.contains("failed to load native") ||
                lower.contains("native library") ||
                lower.contains("system.loadlibrary") ||
                lower.contains("loadlibrary") ||
                lower.contains("linkageerror") -> NATIVE_LOAD_REASON

            lower.contains("permission denied") ||
                lower.contains("eacces") ||
                lower.contains("operation not permitted") ||
                lower.contains("securityexception") -> PERMISSION_REASON

            lower.contains("address already in use") ||
                lower.contains("eaddrinuse") ||
                lower.contains("failed to bind") ||
                lower.contains("bind failed") ||
                lower.contains("could not bind") -> PORT_REASON

            lower.contains("llm_config.json") &&
                (lower.contains("missing") || lower.contains("not found") || lower.contains("no such")) ->
                MNN_CONFIG_REASON

            lower.contains("no such file") ||
                lower.contains("file not found") ||
                lower.contains("filenotfound") ||
                lower.contains("does not exist") ||
                lower.contains("not a directory") ||
                lower.contains("directory not found") ||
                lower.contains("model file not found") ||
                lower.contains("model directory not found") ||
                lower.contains("unable to open") ||
                lower.contains("failed to open") ||
                lower.contains("could not open") ||
                lower.contains("cannot open") -> FILE_NOT_FOUND_REASON

            (lower.contains("opencl") || lower.contains("adreno") || lower.contains("clbuildprogram") ||
                lower.contains("gpu backend") || lower.contains("egl")) &&
                (lower.contains("fail") || lower.contains("error") || lower.contains("unable") ||
                    lower.contains("unavailable") || lower.contains("could not") ||
                    lower.contains("not found") || lower.contains("init")) -> GPU_REASON

            lower.contains("no space left") ||
                lower.contains("enospc") ||
                lower.contains("disk full") ||
                lower.contains("insufficient storage") -> STORAGE_FULL_REASON

            lower.contains("maxnumtokens") ||
                lower.contains("max_num_tokens") ||
                lower.contains("out_of_range") ||
                lower.contains("out of range") ||
                ((lower.contains("context") || lower.contains("token")) &&
                    (lower.contains("exceed") || lower.contains("limit") ||
                        lower.contains("too long") || lower.contains("too many") ||
                        lower.contains("sequence length"))) -> CONTEXT_REASON

            (lower.contains("timed out") || lower.contains("timeout")) &&
                (lower.contains("generat") || lower.contains("prefill") || lower.contains("decode")) ->
                GENERATION_TIMEOUT_REASON

            lower.contains("invalid json") ||
                lower.contains("json parser") ||
                lower.contains("malformed") ||
                lower.contains("bad magic") ||
                lower.contains("invalid magic") ||
                lower.contains("corrupt") ||
                lower.contains("unsupported architecture") ||
                lower.contains("unknown architecture") ||
                lower.contains("unknown model") ||
                lower.contains("invalid config") ||
                lower.contains("legacy .task") ||
                lower.contains("failed to parse") ||
                lower.contains("parse error") ||
                lower.contains("invalid chat") ||
                lower.contains("invalid request") ||
                lower.contains("request body must be") ||
                lower.contains("missing required") ||
                lower.contains("gguf") && (lower.contains("invalid") || lower.contains("failed")) ->
                INVALID_REASON

            lower.contains("unsupported") ||
                lower.contains("not supported") ||
                lower.contains("not accept") -> UNSUPPORTED_REASON

            lower.contains("unknownhost") ||
                lower.contains("unable to resolve host") ||
                lower.contains("connectexception") ||
                lower.contains("connection refused") ||
                lower.contains("connection reset") ||
                lower.contains("sockettimeout") ||
                lower.contains("timed out") ||
                lower.contains("timeout") ||
                lower.contains("sslexception") ||
                lower.contains("ssl") ||
                lower.contains("network") ||
                lower.contains("failed to connect") ||
                lower.contains("no address associated") -> NETWORK_REASON

            lower.contains("ioexception") ||
                lower.contains("failed to read") ||
                lower.contains("failed to write") ||
                lower.contains("read failed") ||
                lower.contains("write failed") ||
                lower.contains("broken pipe") ||
                lower.contains("stream closed") -> IO_REASON

            lower.contains("empty model handle") ||
                lower.contains("empty handle") ||
                lower.contains("returned an empty") -> EMPTY_HANDLE_REASON

            lower.contains("no local model is loaded") ||
                lower.contains("no local model") ||
                lower.contains("no model is loaded") ||
                lower.contains("nothing to reload") -> NO_MODEL_REASON

            lower.contains("cancellationexception") ||
                lower.contains("was cancelled") ||
                lower.contains("cancelled") -> CANCELLED_REASON

            else -> fallback
        }
    }

    private fun genericReasonWithNativeCause(throwable: Throwable?): String {
        if (throwable == null) return GENERIC_REASON
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8 && seen.add(current)) {
            val message = sanitizeText(current.message)
            if (message.isNotBlank() &&
                !message.contains("generation failed", ignoreCase = true) &&
                !message.contains("reported an error", ignoreCase = true)
            ) {
                return "The local engine reported: $message"
            }
            current = current.cause
            depth++
        }
        return GENERIC_REASON
    }

    private fun reasonForThrowable(throwable: Throwable?, fallbackReason: String): String {
        if (throwable == null) return fallbackReason
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val parts = ArrayList<String>()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8 && seen.add(current)) {
            parts += current.javaClass.simpleName
            current.message?.takeIf { it.isNotBlank() }?.let { parts += it }
            current = current.cause
            depth++
        }
        return reasonForText(parts.joinToString(" "), fallbackReason)
    }

    private fun throwableDetails(throwable: Throwable?): String {
        if (throwable == null) return ""
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val lines = ArrayList<String>()
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 8 && seen.add(current)) {
            val label = throwableLabel(current)
            val message = sanitizeDetails(current.message).replace('\n', ' ').trim()
            val entry = if (message.isBlank()) label else "$label: $message"
            lines += if (lines.isEmpty()) entry else "Cause: $entry"
            current = current.cause
            depth++
        }
        val base = lines.joinToString("\n")
        val extra = if (throwable is DiagnosticThrowable) {
            sanitizeDetails(throwable.diagnostics)
        } else {
            ""
        }
        val combined = if (extra.isNotBlank()) {
            if (base.isNotBlank()) "$base\n$extra" else extra
        } else {
            base
        }
        return combined.take(MAX_DETAILS_CHARS)
    }

    private fun throwableLabel(t: Throwable): String = when (t) {
        is NoClassDefFoundError -> "Native class initialization failed"
        is ExceptionInInitializerError -> "Native class initializer failed"
        is UnsatisfiedLinkError -> "Native library load failed"
        is LinkageError -> "Runtime linkage error"
        is OutOfMemoryError -> "Out of memory"
        is SecurityException -> "Permission denied"
        is FileNotFoundException -> "File not found"
        is SocketTimeoutException -> "Network timeout"
        is UnknownHostException -> "Host lookup failed"
        is ConnectException -> "Connection failed"
        is SSLException -> "Secure connection failed"
        is IOException -> "I/O error"
        is IllegalArgumentException -> "Invalid request"
        is IllegalStateException -> "Operation failed"
        is kotlinx.coroutines.CancellationException -> "Cancelled"
        else -> "Unexpected error"
    }

    private fun looksRawOrSensitive(text: String): Boolean =
        SENSITIVE_PACKAGE.containsMatchIn(text) || RAW_THROWABLE_HINT.containsMatchIn(text)

    private fun normalizeLines(raw: String): List<String> =
        raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(ANSI, "")
            .split('\n')

    private fun isStackFrame(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.startsWith("at ") ||
            (trimmed.startsWith("... ") && trimmed.endsWith(" more"))
    }

    private fun stripSensitive(text: String): String {
        var value = Regex("""(?i)^(?:Caused by|Suppressed)\s*:\s*""").replace(text, "")
        value = INTERNAL_PACKAGE.replace(value, "[internal class]")
        value = QUALIFIED_CLASS.replace(value, "[class]")
        value = Regex("""(?i)could not initialize class""").replace(value, "could not initialize")
        value = EXCEPTION_PREFIX.replace(value, "")
        return MULTISPACE.replace(value, " ").trim()
    }
}

/** Sanitized copy of a status read from disk or passed across process boundaries. */
fun EngineStatus.sanitized(): EngineStatus {
    if (error == null && errorDetails == null && generationError == null &&
        generationErrorDetails == null && serverError == null && serverErrorDetails == null
    ) {
        return this
    }
    val errorReport = LocalLlmErrors.fromStored(error, errorDetails, LocalLlmErrors.SUMMARY_LOAD)
    val generationReport = LocalLlmErrors.fromStored(
        generationError,
        generationErrorDetails,
        "Local generation failed.",
    )
    val serverReport = LocalLlmErrors.fromStored(serverError, serverErrorDetails, LocalLlmErrors.SUMMARY_SERVER)
    return copy(
        error = errorReport?.message,
        errorDetails = errorReport?.details?.takeIf { it.isNotBlank() },
        generationError = generationReport?.message,
        generationErrorDetails = generationReport?.details?.takeIf { it.isNotBlank() },
        serverError = serverReport?.message,
        serverErrorDetails = serverReport?.details?.takeIf { it.isNotBlank() },
    )
}

/** Friendly, sanitized model-load error for the Local Models UI. */
fun EngineStatus.errorReport(): LocalLlmError? =
    LocalLlmErrors.fromStored(error, errorDetails, LocalLlmErrors.SUMMARY_LOAD)

/** Friendly, sanitized localhost-server error for the Local Models UI. */
fun EngineStatus.serverErrorReport(): LocalLlmError? =
    LocalLlmErrors.fromStored(serverError, serverErrorDetails, LocalLlmErrors.SUMMARY_SERVER)

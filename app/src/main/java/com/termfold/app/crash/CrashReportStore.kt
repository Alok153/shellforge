package com.termfold.app.crash

import android.content.Context
import com.termfold.app.shell.ShellPaths
import org.json.JSONObject
import java.io.File

/**
 * One crash sent by a debug build through ShellForge's zero-ADB bridge.
 *
 * The guest side of the bridge writes exactly this shape to
 * `~/.shellforge/crashes/<package>/latest.json` and `history.jsonl`; the agent CLI reads the same
 * files, so the app and the tools always agree.
 */
data class DeviceCrash(
    val packageName: String,
    val appVersion: String,
    val timestamp: Long,
    val threadName: String,
    val stackTrace: String,
    val logcat: String,
    val receivedAt: Long,
) {
    val id: String get() = packageName + "@" + timestamp

    fun toJson(): JSONObject = JSONObject()
        .put("package_name", packageName)
        .put("app_version", appVersion)
        .put("timestamp", timestamp)
        .put("thread_name", threadName)
        .put("stack_trace", stackTrace)
        .put("own_logcat", logcat)
        .put("received_at", receivedAt)

    companion object {
        fun fromJson(json: JSONObject): DeviceCrash = DeviceCrash(
            packageName = json.optString("package_name", "unknown"),
            appVersion = json.optString("app_version", "unknown"),
            timestamp = json.optLong("timestamp", 0L),
            threadName = json.optString("thread_name", "unknown"),
            stackTrace = json.optString("stack_trace", ""),
            logcat = json.optString("own_logcat", json.optString("logcat", "")),
            receivedAt = json.optLong("received_at", json.optLong("timestamp", 0L)),
        )
    }
}

/**
 * The persistent crash inbox inside the Debian environment.
 *
 * Keeping it under `~/.shellforge` means an installed debug APK, ShellForge's Settings screen,
 * and `shellforge-android-test crashes` all read one offline source. Writes are small and
 * serialized; the receiver runs on a short-lived background thread via `goAsync()`.
 */
object CrashReportStore {

    const val GUEST_DIR = "/root/.shellforge/crashes"
    private const val HISTORY = "history.jsonl"
    private const val LATEST = "latest.json"
    private const val MAX_HISTORY = 20
    private const val MAX_STACK = 64 * 1024
    private const val MAX_LOGCAT = 48 * 1024
    private val lock = Any()

    fun dir(context: Context): File =
        File(ShellPaths.rootfsDir(context), GUEST_DIR.trimStart('/'))

    fun appDir(context: Context, packageName: String): File =
        appDir(dir(context), packageName)

    private fun appDir(root: File, packageName: String): File =
        File(root, safeDirName(packageName))

    /** Package names become directory names; everything else is flattened safely. */
    internal fun safeDirName(packageName: String): String {
        val cleaned = packageName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(120)
        // "." and ".." are valid directory names but would escape the per-app folder.
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "unknown" else cleaned
    }

    fun save(context: Context, report: DeviceCrash): File = save(dir(context), report)

    internal fun save(root: File, report: DeviceCrash): File = synchronized(lock) {
        val clean = report.copy(
            packageName = report.packageName.trim().take(200).ifEmpty { "unknown" },
            appVersion = report.appVersion.take(200),
            threadName = report.threadName.take(200),
            stackTrace = report.stackTrace.take(MAX_STACK),
            logcat = report.logcat.take(MAX_LOGCAT),
        )
        val dir = appDir(root, clean.packageName).apply { mkdirs() }
        val json = clean.toJson()

        val latest = File(dir, LATEST)
        val temp = File(dir, "$LATEST.tmp")
        temp.writeText(json.toString(2))
        if (!temp.renameTo(latest)) {
            latest.writeText(json.toString(2))
            temp.delete()
        }

        val history = File(dir, HISTORY)
        val lines = runCatching { history.readLines() }.getOrDefault(emptyList())
            .filter { it.isNotBlank() }
            .toMutableList()
        lines += json.toString()
        val kept = if (lines.size > MAX_HISTORY) lines.takeLast(MAX_HISTORY) else lines
        history.writeText(kept.joinToString("\n", postfix = "\n"))
        latest
    }

    /** Newest first. Missing or torn JSON is skipped rather than taking the Settings screen down. */
    fun loadAll(context: Context, limit: Int = 30): List<DeviceCrash> = loadAll(dir(context), limit)

    internal fun loadAll(root: File, limit: Int = 30): List<DeviceCrash> = synchronized(lock) {
        val reports = mutableListOf<DeviceCrash>()
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.forEach { app ->
                runCatching {
                    File(app, HISTORY).takeIf { it.isFile }?.readLines()?.forEach { line ->
                        if (line.isNotBlank()) {
                            runCatching { reports += DeviceCrash.fromJson(JSONObject(line)) }
                        }
                    }
                    val latest = File(app, LATEST)
                    if (latest.isFile) {
                        val parsed = DeviceCrash.fromJson(JSONObject(latest.readText()))
                        val known = reports.any {
                            it.packageName == parsed.packageName &&
                                it.timestamp == parsed.timestamp &&
                                it.stackTrace == parsed.stackTrace
                        }
                        if (!known) reports += parsed
                    }
                }
            }
        reports.sortedByDescending { it.receivedAt }
            .distinctBy { it.id }
            .take(limit.coerceAtLeast(1))
    }

    fun clear(context: Context): Int = clear(dir(context))

    internal fun clear(root: File): Int = synchronized(lock) {
        val apps = root.listFiles()?.count { it.isDirectory } ?: 0
        root.deleteRecursively()
        apps
    }

    /** Number of saved reports, not just apps; history is capped at [MAX_HISTORY] per app. */
    fun count(context: Context): Int = count(dir(context))

    internal fun count(root: File): Int = synchronized(lock) {
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.sumOf { app ->
                val history = File(app, HISTORY)
                val lines = if (history.isFile) {
                    runCatching { history.readLines().count { it.isNotBlank() } }.getOrDefault(0)
                } else {
                    0
                }
                if (lines > 0) lines else if (File(app, LATEST).isFile) 1 else 0
            } ?: 0
    }
}

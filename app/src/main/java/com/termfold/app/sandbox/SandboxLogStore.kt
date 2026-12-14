package com.termfold.app.sandbox

import android.content.Context
import com.termfold.app.shell.ShellPaths
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Durable event log for the experimental APK sandbox.
 *
 * It lives beside the debug-crash inbox in the guest home (`~/.shellforge/crashes/sandbox`), so
 * `cat ~/.shellforge/crashes/sandbox/events.jsonl` inside the terminal and the Settings screen
 * show the same history. Both the app process and the two slot processes append here; each line is
 * a complete JSON object written in one call, which keeps interleaving harmless.
 */
object SandboxLogStore {

    const val GUEST_DIR = "/root/.shellforge/crashes/sandbox"
    const val GUEST_SNAPSHOTS = "$GUEST_DIR/snapshots"
    private const val EVENTS = "events.jsonl"
    private const val MAX_BYTES = 256L * 1024
    private const val MAX_KEEP_LINES = 400

    fun dir(context: Context): File =
        File(ShellPaths.rootfsDir(context), GUEST_DIR.trimStart('/'))

    fun eventsFile(context: Context): File = File(dir(context), EVENTS)

    /** Live guest screenshots, shared with the UI Snapshots gallery and the CLI. */
    fun snapshotsDir(context: Context): File =
        File(dir(context), GUEST_SNAPSHOTS.substringAfterLast('/')).apply { mkdirs() }

    /**
     * Clears the event history and the native signal breadcrumbs. Snapshots are deliberately
     * kept: they are user-visible UI captures, not log debris. Returns true when at least one
     * file was removed.
     */
    fun clear(context: Context): Boolean = runCatching {
        val root = dir(context)
        var removed = eventsFile(context).delete()
        root.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("native-") && file.name.endsWith(".txt")) {
                removed = file.delete() || removed
            }
        }
        removed
    }.getOrDefault(false)

    /**
     * True when the newest relevant event for this slot/package is a `guest_crash` rather than a
     * fresh `start`. Used by the stub to avoid reopening a dead pre-crash window. Scanning newest
     * first also means a later successful launch clears the crashed state naturally.
     */
    fun lastRunCrashed(context: Context, slot: String, packageName: String): Boolean =
        runCatching {
            val file = eventsFile(context)
            if (!file.isFile) return@runCatching false
            for (raw in file.readLines().asReversed()) {
                if (raw.isBlank()) continue
                val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if (json.optString("slot") != slot) continue
                val pkg = json.optString("package")
                if (packageName.isNotBlank() && pkg != packageName && pkg != "unknown") continue
                when (json.optString("stage")) {
                    "guest_crash" -> return@runCatching true
                    "start" -> return@runCatching false
                }
            }
            false
        }.getOrDefault(false)

    fun record(
        context: Context,
        slot: String,
        packageName: String,
        stage: String,
        message: String,
    ) {
        runCatching {
            val root = dir(context).apply { mkdirs() }
            val file = File(root, EVENTS)
            val now = Instant.now()
            val event = JSONObject()
                .put("time", now.toEpochMilli())
                .put("iso", ISO.format(now))
                .put("slot", slot)
                .put("package", packageName)
                .put("stage", stage)
                .put("message", message.take(4_000))
                .put("pid", android.os.Process.myPid())
                .put("sdk", android.os.Build.VERSION.SDK_INT)
            FileOutputStream(file, true).use { stream ->
                stream.write((event.toString() + "\n").toByteArray())
            }
            if (file.length() > MAX_BYTES) trim(file)
        }
    }

    private fun trim(file: File) {
        val kept = runCatching { file.readLines() }.getOrDefault(emptyList())
            .takeLast(MAX_KEEP_LINES)
        file.writeText(kept.joinToString("\n", postfix = "\n"))
    }

    /** Newest events last, matching the file itself. Missing files return an empty list. */
    fun tail(context: Context, lines: Int = 30): List<String> =
        runCatching {
            val file = eventsFile(context)
            if (!file.isFile) emptyList() else file.readLines()
                .filter { it.isNotBlank() }
                .takeLast(lines.coerceIn(1, 200))
                .map(::prettyLine)
        }.getOrDefault(emptyList())

    /**
     * The same events, limited to one package. Used by `sandbox_crash_log`; when the sandbox slot
     * could not even start, events recorded under "unknown" are still returned so the reason is
     * visible instead of an empty screen.
     */
    fun tailForPackage(context: Context, packageName: String, lines: Int = 40): List<String> =
        runCatching {
            val file = eventsFile(context)
            if (!file.isFile) return@runCatching emptyList()
            val wanted = packageName.trim()
            file.readLines()
                .filter { it.isNotBlank() }
                .mapNotNull { raw ->
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@mapNotNull raw
                    val pkg = json.optString("package")
                    raw.takeIf { wanted.isBlank() || pkg == wanted || pkg == "unknown" }
                }
                .takeLast(lines.coerceIn(1, 200))
                .map(::prettyLine)
        }.getOrDefault(emptyList())

    /** Raw JSON lines, for callers that need stage, pid or SDK rather than a display string. */
    fun rawTail(context: Context, lines: Int = 100): List<String> =
        runCatching {
            val file = eventsFile(context)
            if (!file.isFile) emptyList() else file.readLines()
                .filter { it.isNotBlank() }
                .takeLast(lines.coerceIn(1, 400))
        }.getOrDefault(emptyList())

    private fun prettyLine(raw: String): String = runCatching {
        val json = JSONObject(raw)
        val time = TIME.format(Instant.ofEpochMilli(json.optLong("time")))
        val slot = json.optString("slot").substringAfterLast('_')
        val stage = json.optString("stage")
        val message = json.optString("message")
        "$time [$slot/$stage] $message"
    }.getOrDefault(raw)

    private val ZONE = ZoneId.systemDefault()
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).withZone(ZONE)
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(ZONE)
}

package com.termfold.app.linux

import java.util.Locale

/** One state line written by `termfold-display.sh` while an app is starting. */
internal data class LaunchStatus(
    val kind: Kind,
    val exitCode: Int? = null,
    val elapsedMs: Long = 0,
) {
    enum class Kind { WINDOW_MAPPED, NO_WINDOW, CLIENT_EXIT }
}

/**
 * Parses the small status/log files the display wrapper writes. Kept Android-free so the
 * exact failure classification is covered by JVM tests.
 */
internal object LinuxLaunchLog {
    const val NO_WINDOW_TIMEOUT_MS = 10_000L

    private val statusLine = Regex("""^(window-mapped|no-window|client-exit)(?:\s+(-?\d+))?(?:\s+(\d+))?$""")

    fun parseStatusLine(line: String): LaunchStatus? {
        val match = statusLine.matchEntire(line.trim()) ?: return null
        return when (match.groupValues[1]) {
            "window-mapped" -> LaunchStatus(
                LaunchStatus.Kind.WINDOW_MAPPED,
                elapsedMs = match.groupValues[2].toLongOrNull() ?: 0L,
            )
            "no-window" -> LaunchStatus(
                LaunchStatus.Kind.NO_WINDOW,
                elapsedMs = match.groupValues[2].toLongOrNull() ?: NO_WINDOW_TIMEOUT_MS,
            )
            "client-exit" -> LaunchStatus(
                LaunchStatus.Kind.CLIENT_EXIT,
                exitCode = match.groupValues[2].toIntOrNull() ?: -1,
                elapsedMs = match.groupValues[3].toLongOrNull() ?: 0L,
            )
            else -> null
        }
    }

    fun parseStatus(text: String): LaunchStatus? =
        text.lineSequence().mapNotNull { parseStatusLine(it) }.lastOrNull()

    /** True when the app exited before its first window and failed. */
    fun isEarlyFailure(status: LaunchStatus?): Boolean = when (status?.kind) {
        LaunchStatus.Kind.CLIENT_EXIT ->
            (status.exitCode ?: 1) != 0 && status.elapsedMs <= NO_WINDOW_TIMEOUT_MS
        LaunchStatus.Kind.NO_WINDOW -> status.elapsedMs >= NO_WINDOW_TIMEOUT_MS
        else -> false
    }

    // Errors emitted by Mesa/GLX/VirGL and Wayland probes usually mean the GPU bridge is not
    // usable on this device; software rendering is the safe retry.
    private val graphicsFailure = Regex(
        """(?i)(virgl|virpipe|llvmpipe|glx|egl|dri3|mesa|libgl|gallium|opengl|vulkan|wayland|xcb.*gl|gbm|swrast)""",
    )

    fun suggestsSoftwareRendering(text: String): Boolean =
        graphicsFailure.containsMatchIn(text)

    private val ansi = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private val secret = Regex(
        """(?i)(authorization\s*[:=]\s*bearer\s+)\S+|\b(token|secret|password|api[-_]?key)\s*[:=]\s*\S+""",
    )

    /** Clean a single log line for display without hiding the useful error header. */
    fun cleanLine(line: String, width: Int = 300): String {
        val plain = ansi.replace(line, "").replace("\r", "").trimEnd()
        val safe = secret.replace(plain) { match ->
            val key = match.groupValues[1].ifBlank { match.groupValues[2] }
            "$key=[redacted]"
        }
        return safe.take(width)
    }

    fun tail(text: String, lines: Int = 12, width: Int = 300): String =
        text.lineSequence()
            .map { cleanLine(it, width) }
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(lines)
            .joinToString("\n")

    /** Build the error-sheet body, keeping the exit code and the most relevant stderr. */
    fun describe(
        app: String,
        log: String,
        status: LaunchStatus?,
        fallback: String? = null,
    ): String = buildString {
        append("$app did not open a window.")
        status?.let { s ->
            when (s.kind) {
                LaunchStatus.Kind.CLIENT_EXIT -> {
                    val code = s.exitCode ?: -1
                    append("\nExit code: $code after ${s.elapsedMs} ms")
                    if (code == 0) append(" (process exited before mapping a window)")
                }
                LaunchStatus.Kind.NO_WINDOW ->
                    append("\nNo X11 window was mapped within ${s.elapsedMs / 1000.0}s")
                LaunchStatus.Kind.WINDOW_MAPPED -> Unit
            }
        }
        val detail = tail(log, 12).ifBlank { fallback.orEmpty().trim() }
        if (detail.isNotEmpty()) append("\n\n$detail")
        if (suggestsSoftwareRendering(log.ifBlank { fallback.orEmpty() })) {
            append("\n\nGraphics diagnostics suggest the GPU/VirGL bridge is failing. Retry with software rendering.")
        }
    }

    /** Log file path label for the viewer. */
    fun header(app: String): String = String.format(Locale.ROOT, "~/.shellforge/logs/apps/%s", logFile(app))

    private fun logFile(app: String): String = LinuxLaunchEnvironment.logFileName(app)
}

/**
 * Builds the guest shell command used by the X11 log viewer's "Dump Thread Stack" action.
 * It walks `/proc` for the child `java` process (preferring one whose command line mentions the
 * app) and sends `kill -QUIT`, which makes HotSpot print a full thread dump to STDERR (the app log).
 */
internal object LinuxThreadDump {
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun command(appBin: String): String {
        val quotedBin = shellQuote(appBin)
        val name = appBin.substringAfterLast('/').ifBlank { appBin }
        val quotedName = shellQuote(name)
        return """
            app_bin=$quotedBin
            app_name=$quotedName
            find_java() {
              local comm pid candidate cmdline
              for comm in /proc/[0-9]*/comm; do
                [ -r "${'$'}comm" ] || continue
                [ "${'$'}(cat "${'$'}comm" 2>/dev/null || true)" = "java" ] || continue
                pid="${'$'}{comm#/proc/}"
                pid="${'$'}{pid%/comm}"
                cmdline="${'$'}(tr '\0' ' ' < "/proc/${'$'}pid/cmdline" 2>/dev/null || true)"
                case "${'$'}cmdline" in
                  *"${'$'}app_name"*) printf '%s\n' "${'$'}pid"; return 0 ;;
                esac
              done
              for comm in /proc/[0-9]*/comm; do
                [ -r "${'$'}comm" ] || continue
                [ "${'$'}(cat "${'$'}comm" 2>/dev/null || true)" = "java" ] || continue
                pid="${'$'}{comm#/proc/}"
                pid="${'$'}{pid%/comm}"
                printf '%s\n' "${'$'}pid"
                return 0
              done
              return 1
            }
            pid="${'$'}(find_java || true)"
            if [ -z "${'$'}pid" ]; then
              echo "No child java process found for ${'$'}app_bin"
              exit 2
            fi
            if kill -QUIT "${'$'}pid" 2>/dev/null; then
              echo "Sent kill -QUIT to java PID ${'$'}pid"
            else
              echo "Could not send kill -QUIT to java PID ${'$'}pid"
              exit 3
            fi
        """.trimIndent()
    }
}

package com.termfold.app.core

import java.io.File

/**
 * The guest-side Gradle setup ShellForge keeps in `~/.gradle` and `~/.shellforge`.
 *
 * Two things are handled here:
 *
 *  - `~/.gradle/gradle.properties` always gets `org.gradle.caching=true`, while every other
 *    property the user (or an agent) put in that file is left exactly as it was;
 *  - the optional "Centralize Gradle project caches" switch writes a tiny shell function that
 *    adds `--project-cache-dir "$HOME/.cache/gradle-projects/$(basename "$PWD")"` to `gradle`.
 *
 * The project-cache helper is a shell alias/function on purpose. Gradle's own start parameter for
 * the project cache is fixed before init scripts run, so a global init script cannot move it
 * reliably; the wrapper can. `./gradlew` is not a shell command, so it is deliberately unchanged.
 */
object GradleCaches {

    const val PROPERTIES_GUEST = "/root/.gradle/gradle.properties"
    const val PROJECT_CACHE_GUEST = "/root/.cache/gradle-projects"
    const val CACHING_PROPERTY = "org.gradle.caching=true"

    private const val HOOK_START = "# ShellForge gradle cache:start"
    private const val HOOK_END = "# ShellForge gradle cache:end"
    private const val SCRIPT_GUEST = "/root/.shellforge/gradle-cache.sh"
    private const val BASHRC_GUEST = "/root/.bashrc"

    private val CACHING_LINE = Regex("(?m)^\\s*org\\.gradle\\.caching\\s*=.*$")

    /** Adds the build-cache property once, preserving every other line in the file. */
    fun ensureProperties(rootfs: File) {
        val file = File(rootfs, PROPERTIES_GUEST.trimStart('/'))
        val current = runCatching { if (file.isFile) file.readText() else "" }.getOrDefault("")
        val match = CACHING_LINE.find(current)
        val updated = when {
            match == null -> {
                val header = "# ShellForge: reuse Gradle build outputs across runs.\n"
                when {
                    current.isBlank() -> header + CACHING_PROPERTY + "\n"
                    current.endsWith("\n") -> current + header + CACHING_PROPERTY + "\n"
                    else -> current + "\n\n" + header + CACHING_PROPERTY + "\n"
                }
            }
            match.value.substringAfter('=').trim().equals("true", ignoreCase = true) -> current
            else -> current.replaceRange(match.range, CACHING_PROPERTY)
        }
        writeIfChanged(file, updated)
    }

    /** True when the shell hook is installed in the guest's `~/.bashrc`. */
    fun isCentralized(rootfs: File): Boolean {
        val bashrc = File(rootfs, BASHRC_GUEST.trimStart('/'))
        val script = File(rootfs, SCRIPT_GUEST.trimStart('/'))
        if (!bashrc.isFile || !script.isFile) return false
        return runCatching { bashrc.readText().contains(HOOK_START) }.getOrDefault(false)
    }

    /** Installs or removes the optional `gradle` shell wrapper. */
    fun setCentralized(rootfs: File, enabled: Boolean) {
        val bashrc = File(rootfs, BASHRC_GUEST.trimStart('/'))
        val script = File(rootfs, SCRIPT_GUEST.trimStart('/'))
        val current = runCatching { if (bashrc.isFile) bashrc.readText() else "" }.getOrDefault("")
        if (enabled) {
            writeIfChanged(script, SCRIPT)
            writeIfChanged(bashrc, addHook(current))
        } else {
            writeIfChanged(bashrc, removeHook(current))
            if (script.isFile) script.delete()
        }
    }

    private fun addHook(current: String): String {
        val block = buildString {
            append(HOOK_START).append('\n')
            append("if [ -f \"\$HOME/.shellforge/gradle-cache.sh\" ]; then . \"\$HOME/.shellforge/gradle-cache.sh\"; fi\n")
            append(HOOK_END)
        }
        return when {
            current.contains(HOOK_START) && current.contains(HOOK_END) -> {
                val before = current.substringBefore(HOOK_START).trimEnd()
                val after = current.substringAfter(HOOK_END).trimStart()
                buildString {
                    if (before.isNotEmpty()) append(before).append("\n\n")
                    append(block).append('\n')
                    if (after.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(after)
                    }
                }
            }
            current.isBlank() -> block + "\n"
            current.endsWith("\n") -> current + "\n" + block + "\n"
            else -> current + "\n\n" + block + "\n"
        }
    }

    private fun removeHook(current: String): String {
        if (!current.contains(HOOK_START) || !current.contains(HOOK_END)) return current
        val before = current.substringBefore(HOOK_START).trimEnd()
        val after = current.substringAfter(HOOK_END).trimStart()
        return when {
            before.isEmpty() -> after
            after.isEmpty() -> before + "\n"
            else -> before + "\n\n" + after
        }
    }

    private val SCRIPT = """
        |# ShellForge: keep each project's Gradle cache out of the project folder.
        |# Installed by Settings > Linux environment > Centralize Gradle project caches.
        |shellforge_gradle() {
        |  command gradle --project-cache-dir "${'$'}HOME/.cache/gradle-projects/${'$'}(basename "${'$'}PWD")" "${'$'}@"
        |}
        |alias gradle=shellforge_gradle
        |""".trimMargin()

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) return
        file.writeText(content)
    }
}

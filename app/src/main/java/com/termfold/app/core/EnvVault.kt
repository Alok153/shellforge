package com.termfold.app.core

import java.io.File

/** One key the Settings vault offers. Custom keys already in the file are preserved too. */
data class EnvKey(
    val key: String,
    val label: String,
    val hint: String,
    val placeholder: String = "sk-…",
)

/**
 * The API-key vault.
 *
 * Values are written to `~/.shellforge/env.sh` inside the Debian environment as ordinary shell
 * exports. `~/.bashrc` and `/etc/profile.d` source that file, so every new shell, agent and build
 * tool sees the keys without the user exporting anything by hand. The file is the source of truth:
 * it can be edited from a shell as well as from Settings.
 */
object EnvVault {

    const val GUEST_PATH = "/root/.shellforge/env.sh"

    private const val HOOK_START = "# ShellForge env vault:start"
    private const val HOOK_END = "# ShellForge env vault:end"
    private const val HOOK_BODY =
        "if [ -f \"\$HOME/.shellforge/env.sh\" ]; then . \"\$HOME/.shellforge/env.sh\"; fi"

    /** The keys shown in Settings. Any other key found in the file is kept untouched. */
    val known: List<EnvKey> = listOf(
        EnvKey(
            "OPENROUTER_API_KEY",
            "OpenRouter",
            "Free models through OpenRouter. Used by Pi, Aider and other BYOK agents.",
        ),
        EnvKey(
            "GROQ_API_KEY",
            "Groq",
            "Fast free-tier models. Works with Pi, Aider and any OpenAI-compatible tool.",
        ),
        EnvKey(
            "GEMINI_API_KEY",
            "Gemini",
            "Google AI Studio key. Free tier for Gemini models and the Gemini CLI.",
            placeholder = "AIza…",
        ),
        EnvKey(
            "NVIDIA_API_KEY",
            "NVIDIA NIM",
            "Free build.nvidia.com key (nvapi-…). OpenAI-compatible endpoint: " +
                "https://integrate.api.nvidia.com/v1. Used by OpenCode and Pi from Free AI Hub.",
            placeholder = "nvapi-…",
        ),
        EnvKey(
            "GITHUB_TOKEN",
            "GitHub",
            "A personal access token for private clones, gists and GitHub-backed agents.",
            placeholder = "github_pat_…",
        ),
    )

    fun file(rootfs: File): File = File(rootfs, GUEST_PATH.trimStart('/'))

    /** Every `KEY=value` in the file, in file order. Missing files read as empty. */
    fun load(rootfs: File): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val file = file(rootfs)
        if (!file.isFile) return out
        runCatching {
            file.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                val match = LINE.matchEntire(line) ?: return@forEachLine
                val key = match.groupValues[1]
                out[key] = unquote(match.groupValues[2])
            }
        }
        return out
    }

    /** Rewrites the file with [values]. Blank values remove the key. */
    fun save(rootfs: File, values: Map<String, String>) {
        val file = file(rootfs)
        file.parentFile?.mkdirs()
        val ordered = LinkedHashMap<String, String>()
        known.forEach { entry ->
            values[entry.key]?.takeIf { it.isNotBlank() }?.let { ordered[entry.key] = it }
        }
        values.entries
            .filter { it.key !in ordered && it.value.isNotBlank() }
            .sortedBy { it.key }
            .forEach { ordered[it.key] = it.value }

        val text = buildString {
            append("# AKN Foundry API keys and tokens.\n")
            append("# Sourced by ~/.bashrc. Keep this file private (chmod 600).\n")
            ordered.forEach { (key, value) ->
                append("export ").append(key).append('=').append(quote(value)).append('\n')
            }
        }
        file.writeText(text)
        // Best effort: the file holds secrets, so only the owner should be able to read it.
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }

    /**
     * Makes new shells pick the vault up. `~/.bashrc` covers interactive shells; the profile
     * snippet covers `bash --login -c`, which is how sessions and agents are started.
     */
    fun ensureHook(rootfs: File) {
        val snippet = "$HOOK_START\n$HOOK_BODY\n$HOOK_END\n"
        val bashrc = File(rootfs, "root/.bashrc")
        val current = if (bashrc.isFile) bashrc.readText() else ""
        val updated = when {
            current.contains(HOOK_START) && current.contains(HOOK_END) -> {
                current.substringBefore(HOOK_START) +
                    snippet +
                    current.substringAfter(HOOK_END).trimStart('\n')
            }
            current.isBlank() -> snippet
            current.endsWith("\n") -> current + "\n" + snippet
            else -> current + "\n\n" + snippet
        }
        writeIfChanged(bashrc, updated)

        // Login shells read /etc/profile and its .d directory before ~/.bashrc.
        writeIfChanged(
            File(rootfs, "etc/profile.d/00-shellforge-env.sh"),
            "# AKN Foundry: load the API-key vault for login shells.\n$HOOK_BODY\n",
        )
    }

    private val LINE = Regex("""^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$""")

    private fun unquote(raw: String): String {
        val value = raw.trim()
        if (value.length >= 2 && value.first() == '\'' && value.last() == '\'') {
            return value.substring(1, value.length - 1).replace("'\\''", "'")
        }
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            return value.substring(1, value.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        return value.substringBefore(" #").trim()
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}

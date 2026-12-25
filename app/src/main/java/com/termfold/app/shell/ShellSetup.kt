package com.termfold.app.shell

import android.content.Context
import android.util.Log
import com.termfold.app.acp.AcpInstaller
import com.termfold.app.core.EnvVault
import com.termfold.app.core.GradleCaches
import com.termfold.app.core.ProjectSkills
import java.io.File

/**
 * The one-time setup that turns the bare Debian base image into a coding environment, and the
 * on-demand installers for the agent CLIs.
 *
 * The base image has no package lists, compiler, git or Node, so an agent CLI run straight after
 * installing the app fails. The setup itself is a shell script (assets/termfold-setup.sh) that the
 * first Shell session runs in front of the user, so progress and any failure are visible and it
 * can be re-run by hand with `shellforge-setup`.
 *
 * The agent CLIs are not installed up front — together they are several hundred MB. Instead a
 * small stand-in for each lives in /usr/local/bin: the first `claude` (or `codex`, ...) installs the
 * real package with npm and hands over to it. npm puts the real binary in /opt/node/bin, which is
 * ahead of /usr/local/bin on PATH, so from then on the stand-in is never reached.
 */
object ShellSetup {

    private const val TAG = "ShellSetup"

    /** Guest path of the setup script. */
    const val SCRIPT = "/opt/termfold/setup.sh"

    /** Written by the script when it completes; bump the name to make every install re-run it. */
    private const val MARKER = "var/lib/termfold/setup-v1"

    /** Command name to npm package, for the on-demand installers. */
    private val CLIS = linkedMapOf(
        "claude" to "@anthropic-ai/claude-code",
        "codex" to "@openai/codex",
        "gemini" to "@google/gemini-cli",
        "opencode" to "opencode-ai",
        "pi" to "@earendil-works/pi-coding-agent",
        "qwen" to "@qwen-code/qwen-code",
    )

    fun isDone(context: Context): Boolean = File(ShellPaths.rootfsDir(context), MARKER).isFile

    /**
     * Installs the script, the `shellforge-setup` command and the CLI stand-ins into the guest.
     * Cheap and idempotent: files are only rewritten when their content changed.
     */
    fun install(context: Context, rootfs: File) {
        runCatching {
            // A desktop session manager normally supplies this private socket directory.
            val runtime = File(rootfs, "run/user/0")
            if (!runtime.exists() && runtime.mkdirs()) android.system.Os.chmod(runtime.path, 448) // 0700
            val script = context.assets.open("termfold-setup.sh").use { it.readBytes().decodeToString() }
                // A Windows checkout may have given the asset CRLF endings, which bash rejects.
                .replace("\r\n", "\n")
                .replace("@NODE_VERSION@", AcpInstaller.NODE_VERSION)
            writeExecutable(File(rootfs, SCRIPT.trimStart('/')), script)
            writeExecutable(
                File(rootfs, "usr/local/bin/shellforge-setup"),
                "#!/bin/sh\n# Re-runs AKN Foundry's environment setup.\nexec /bin/bash $SCRIPT --force \"\$@\"\n",
            )
            // Older notes and scripts still call termfold-setup: keep a quiet alias. Prefer a
            // relative symlink; storage that refuses links gets an equivalent tiny wrapper.
            val legacySetup = File(rootfs, "usr/local/bin/termfold-setup")
            runCatching {
                if (legacySetup.exists() ||
                    java.nio.file.Files.isSymbolicLink(legacySetup.toPath())
                ) {
                    legacySetup.delete()
                }
            }
            runCatching {
                legacySetup.parentFile?.mkdirs()
                java.nio.file.Files.createSymbolicLink(
                    legacySetup.toPath(),
                    java.nio.file.Paths.get("shellforge-setup"),
                )
            }.onFailure {
                runCatching { java.nio.file.Files.deleteIfExists(legacySetup.toPath()) }
                writeExecutable(
                    legacySetup,
                    "#!/bin/sh\nexec /usr/local/bin/shellforge-setup \"\$@\"\n",
                )
            }
            CLIS.forEach { (bin, pkg) ->
                writeExecutable(File(rootfs, "usr/local/bin/$bin"), standIn(bin, pkg))
            }
            // Google Antigravity's ACP server cannot run here (see AcpRegistry); drop its
            // download (about 1 GB) and TermFold's experimental adapter if an earlier build left them.
            listOf("opt/acp/antigravity-acp", "usr/local/lib/termfold/agy-acp.js", "root/.termfold/agy-sessions.json")
                .map { File(rootfs, it) }
                .filter { it.exists() }
                .forEach { it.deleteRecursively() }
            installBrowserTools(context, rootfs)
            installAdbTools(context, rootfs)
            installAndroidTestTools(context, rootfs)
            installSandboxTools(context, rootfs)
            // The debug-only crash bridge: the Gradle init script stays in the guest even while
            // disabled; enabling it adds the link Gradle actually loads. Release builds never
            // see the provider (see the script's debug variant selector).
            com.termfold.app.crash.AndroidTestBridge.install(context, rootfs)
            // Debian's /etc/profile resets PATH for a login shell (Ubuntu's did not), which would
            // drop /opt/node/bin, where Node and every agent CLI live. /etc/profile.d runs after
            // that reset, so the directory is put back at the front from there.
            writeIfChanged(File(rootfs, "etc/profile.d/00-termfold-path.sh"), PROFILE_PATH)
            // The global skills library and the API-key vault: both live in the guest so shells,
            // agents and the Settings screens read the same files. migrate() moves the old flat
            // Markdown library into directory packages without losing anything the user wrote.
            ProjectSkills.migrate(rootfs)
            EnvVault.ensureHook(rootfs)
            // Builds are much faster with Gradle's build cache on. Keep any properties the user
            // already added and append only the one that is missing.
            GradleCaches.ensureProperties(rootfs)
            // Replacements for groupadd/useradd, which fail without hard links (see the assets);
            // the setup script swaps them in before installing packages.
            for (tool in listOf("groupadd", "useradd")) {
                writeExecutable(
                    File(rootfs, "usr/local/lib/termfold/shadow-lite/$tool"),
                    context.assets.open("termfold-$tool.sh").use { it.readBytes().decodeToString() }.replace("\r\n", "\n"),
                )
            }
        }.onFailure { Log.w(TAG, "Could not install the setup files", it) }
    }

    /** Where each agent reads its own global instructions; a marked section is kept up to date there. */
    private val AGENT_NOTES = listOf(
        "root/.codex/AGENTS.md",
        "root/.gemini/GEMINI.md",
        "root/.config/opencode/AGENTS.md",
        "root/.pi/agent/AGENTS.md",
        "root/.qwen/QWEN.md",
    )

    private const val NOTE_START = "<!-- termfold-browser:start -->"
    private const val NOTE_END = "<!-- termfold-browser:end -->"

    /**
     * The agent side of the preview browser: the `termfold-browser` command (also an MCP server),
     * a skill for Claude Code, and a short section in the other agents' global instructions.
     * Chat sessions get the MCP server directly when they start.
     */
    private fun installBrowserTools(context: Context, rootfs: File) {
        fun asset(name: String) = context.assets.open(name).use { it.readBytes().decodeToString() }.replace("\r\n", "\n")
        writeExecutable(File(rootfs, BROWSER_TOOL.trimStart('/')), asset("termfold-browser.js"))
        val skill = asset("termfold-browser-skill.md")
        writeIfChanged(File(rootfs, "root/.claude/skills/termfold-browser/SKILL.md"), skill)
        // The other agents get the same guide, without the skill header.
        val note = NOTE_START + "\n" + skill.substringAfter("\n---\n").trim() + "\n" + NOTE_END + "\n"
        AGENT_NOTES.forEach { path ->
            val file = File(rootfs, path)
            val current = if (file.isFile) file.readText() else ""
            val updated = if (current.contains(NOTE_START) && current.contains(NOTE_END)) {
                current.substringBefore(NOTE_START) + note + current.substringAfter(NOTE_END).trimStart('\n')
            } else {
                val gap = when {
                    current.isEmpty() || current.endsWith("\n\n") -> ""
                    current.endsWith("\n") -> "\n"
                    else -> "\n\n"
                }
                current + gap + note
            }
            writeIfChanged(file, updated)
        }
    }

    private const val ADB_NOTE_START = "<!-- shellforge-adb:start -->"
    private const val ADB_NOTE_END = "<!-- shellforge-adb:end -->"

    /**
     * The agent side of wireless ADB: the `shellforge-adb` command (also an MCP server), a skill
     * for Claude Code, and a marked section in every other agent's global instructions. The
     * command talks to Debian's adb directly; the Settings screen handles pairing.
     */
    private fun installAdbTools(context: Context, rootfs: File) {
        fun asset(name: String) = context.assets.open(name).use { it.readBytes().decodeToString() }.replace("\r\n", "\n")
        writeExecutable(File(rootfs, ADB_TOOL.trimStart('/')), asset("shellforge-adb.js"))
        // The documented interface is a command name, not the implementation path. A symlink is
        // preferred; app-private storage on a few devices refuses links, so fall back to a tiny
        // wrapper that execs the same script.
        val link = File(rootfs, "usr/local/bin/shellforge-adb")
        link.parentFile?.mkdirs()
        // Replace an older link or wrapper; this path belongs to ShellForge, never to npm.
        runCatching { link.delete() }
        runCatching {
            java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(ADB_TOOL))
        }.onFailure {
            runCatching { java.nio.file.Files.deleteIfExists(link.toPath()) }
            writeExecutable(link, "#!/bin/sh\nexec /opt/node/bin/node $ADB_TOOL \"\$@\"\n")
        }
        val skill = asset("shellforge-adb-skill.md")
        writeIfChanged(File(rootfs, "root/.claude/skills/shellforge-adb/SKILL.md"), skill)
        val note = ADB_NOTE_START + "\n" + skill.substringAfter("\n---\n").trim() + "\n" + ADB_NOTE_END + "\n"
        AGENT_NOTES.forEach { path ->
            val file = File(rootfs, path)
            val current = if (file.isFile) file.readText() else ""
            val updated = if (current.contains(ADB_NOTE_START) && current.contains(ADB_NOTE_END)) {
                current.substringBefore(ADB_NOTE_START) + note + current.substringAfter(ADB_NOTE_END).trimStart('\n')
            } else {
                val gap = when {
                    current.isEmpty() || current.endsWith("\n\n") -> ""
                    current.endsWith("\n") -> "\n"
                    else -> "\n\n"
                }
                current + gap + note
            }
            writeIfChanged(file, updated)
        }
    }

    private const val ANDROID_TEST_NOTE_START = "<!-- shellforge-android-test:start -->"
    private const val ANDROID_TEST_NOTE_END = "<!-- shellforge-android-test:end -->"

    /**
     * The agent side of zero-ADB Android testing: the `shellforge-android-test` command (also an
     * MCP server), a skill for Claude Code, and a marked section in the other agents' global
     * instructions. The command also enables the debug-only crash bridge.
     */
    private fun installAndroidTestTools(context: Context, rootfs: File) {
        fun asset(name: String) = context.assets.open(name).use { it.readBytes().decodeToString() }.replace("\r\n", "\n")
        writeExecutable(File(rootfs, ANDROID_TEST_TOOL.trimStart('/')), asset("shellforge-android-test.js"))
        // The documented interface is a command name. Prefer a symlink; app-private storage on
        // some devices refuses links, so fall back to a tiny wrapper that execs the same script.
        val link = File(rootfs, "usr/local/bin/shellforge-android-test")
        link.parentFile?.mkdirs()
        runCatching { link.delete() }
        runCatching {
            java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(ANDROID_TEST_TOOL))
        }.onFailure {
            runCatching { java.nio.file.Files.deleteIfExists(link.toPath()) }
            writeExecutable(link, "#!/bin/sh\nexec /opt/node/bin/node $ANDROID_TEST_TOOL \"\$@\"\n")
        }
        val skill = asset("shellforge-android-test-skill.md")
        writeIfChanged(File(rootfs, "root/.claude/skills/shellforge-android-test/SKILL.md"), skill)
        val note = ANDROID_TEST_NOTE_START + "\n" + skill.substringAfter("\n---\n").trim() + "\n" + ANDROID_TEST_NOTE_END + "\n"
        AGENT_NOTES.forEach { path ->
            val file = File(rootfs, path)
            val current = if (file.isFile) file.readText() else ""
            val updated = if (current.contains(ANDROID_TEST_NOTE_START) && current.contains(ANDROID_TEST_NOTE_END)) {
                current.substringBefore(ANDROID_TEST_NOTE_START) + note + current.substringAfter(ANDROID_TEST_NOTE_END).trimStart('\n')
            } else {
                val gap = when {
                    current.isEmpty() || current.endsWith("\n\n") -> ""
                    current.endsWith("\n") -> "\n"
                    else -> "\n\n"
                }
                current + gap + note
            }
            writeIfChanged(file, updated)
        }
    }

    /**
     * The guest side of the experimental APK sandbox: a command and MCP server that talks to
     * [com.termfold.app.sandbox.SandboxBridge] over loopback. The bridge file is created by the
     * app when the shell is ready; this script only reads it, so installation is side-effect free.
     */
    private fun installSandboxTools(context: Context, rootfs: File) {
        val script = context.assets.open("shellforge-sandbox.js").use { it.readBytes().decodeToString() }
            .replace("\r\n", "\n")
        writeExecutable(File(rootfs, SANDBOX_TOOL.trimStart('/')), script)
        val link = File(rootfs, "usr/local/bin/shellforge-sandbox")
        link.parentFile?.mkdirs()
        runCatching { link.delete() }
        runCatching {
            java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(SANDBOX_TOOL))
        }.onFailure {
            runCatching { java.nio.file.Files.deleteIfExists(link.toPath()) }
            writeExecutable(link, "#!/bin/sh\nexec /opt/node/bin/node $SANDBOX_TOOL \"\$@\"\n")
        }
    }

    private val PROFILE_PATH = """
        |# TermFold: keep Node.js and the agent CLIs ahead of the system ones.
        |case ":${'$'}PATH:" in
        |  *:/opt/node/bin:*) ;;
        |  *) PATH="/opt/node/bin:${'$'}PATH" ;;
        |esac
        |export PATH
        |""".trimMargin().trimStart('\n')

    /** Guest path of the browser command; chat sessions start it as an MCP server. */
    const val BROWSER_TOOL = "/usr/local/bin/termfold-browser"

    /** Guest path of the ADB command and MCP server; /usr/local/bin/shellforge-adb points here. */
    const val ADB_TOOL = "/opt/shellforge/shellforge-adb.js"

    /** Guest path of the zero-ADB Android test command and MCP server. */
    const val ANDROID_TEST_TOOL = "/opt/shellforge/shellforge-android-test.js"

    /** Guest path of the APK sandbox command and MCP server. */
    const val SANDBOX_TOOL = "/opt/shellforge/shellforge-sandbox.js"

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && file.readText() == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    /**
     * Prefixes a session's shell command with the setup when it has not completed yet. The
     * result is a `bash -c` script; [then] is what the session runs afterwards.
     */
    fun wrap(then: String): String =
        "/bin/bash $SCRIPT\n$then"

    /**
     * A stand-in for an npm-distributed CLI. Installs the package on first use, checks that the
     * result actually runs (npm silently skips a failed platform-specific optional dependency,
     * which leaves a binary that cannot start) and retries once, then execs the real thing.
     */
    private fun standIn(bin: String, pkg: String): String = """
        |#!/bin/sh
        |# TermFold: installs $pkg the first time `$bin` is run, then gets out of the way.
        |# npm puts the real $bin in /opt/node/bin, ahead of this file on PATH.
        |real=/opt/node/bin/$bin
        |if [ ! -x "${'$'}real" ]; then
        |  if [ ! -x /opt/node/bin/npm ]; then
        |    echo "Node.js is not set up yet. Run: shellforge-setup" >&2
        |    exit 1
        |  fi
        |  printf '\033[38;5;208m==>\033[0m Installing %s (one time)\n' "$pkg"
        |  /opt/node/bin/npm install -g "$pkg" || { echo "Installing $pkg failed. Check the connection and run $bin again." >&2; exit 1; }
        |  if ! "${'$'}real" --version >/dev/null 2>&1; then
        |    echo "Retrying the install of $pkg..."
        |    /opt/node/bin/npm install -g "$pkg" >/dev/null 2>&1
        |  fi
        |fi
        |exec "${'$'}real" "${'$'}@"
        |""".trimMargin()

    private fun writeExecutable(file: File, content: String) {
        if (file.isFile && file.readText() == content) return
        file.parentFile?.mkdirs()
        // A symlink left by an earlier npm install (a real CLI) must not be overwritten.
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) return
        file.writeText(content)
        file.setExecutable(true, false)
    }
}

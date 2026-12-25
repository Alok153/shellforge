package com.termfold.app.crash

import android.content.Context
import com.termfold.app.BuildConfig
import com.termfold.app.shell.ShellPaths
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Installs and toggles the zero-ADB crash bridge's Gradle init script.
 *
 * The script lives at the documented guest path
 * `~/.shellforge/init.d/shellforge-crash-bridge.gradle`. Gradle only loads it while
 * `~/.gradle/init.d/shellforge-crash-bridge.gradle` points at it, so "off" is just the absence of
 * that link. The script adds a provider to the debug variant only; release builds never see it.
 *
 * The toggle and the `shellforge-android-test enable-bridge` command both edit the same symlink,
 * so either one can turn the bridge on and the Settings screen immediately reflects it.
 */
object AndroidTestBridge {

    const val SCRIPT_GUEST = "/root/.shellforge/init.d/shellforge-crash-bridge.gradle"
    const val TEMPLATE_GUEST = "/opt/shellforge/shellforge-crash-bridge.gradle"
    const val LINK_GUEST = "/root/.gradle/init.d/shellforge-crash-bridge.gradle"
    private const val MARKER = "ShellForge zero-ADB crash bridge"

    /** The script text with this app's package baked into the broadcast target. */
    fun scriptText(context: Context): String =
        context.assets.open("shellforge-crash-bridge.gradle").use { it.readBytes().decodeToString() }
            .replace("\r\n", "\n")
            .replace("@SHELLFORGE_PACKAGE@", BuildConfig.APPLICATION_ID)

    /**
     * Writes the latest script during normal environment setup. An existing enabled link keeps
     * working because the file it points at is replaced in place.
     */
    fun install(context: Context, rootfs: File) {
        val script = scriptText(context)
        writeIfChanged(File(rootfs, SCRIPT_GUEST.trimStart('/')), script)
        writeIfChanged(File(rootfs, TEMPLATE_GUEST.trimStart('/')), script)
        if (isEnabled(context)) ensureLink(rootfs) { script }
    }

    fun isEnabled(context: Context): Boolean = linkState(context).ours

    /**
     * Enables or disables the bridge. A foreign file at the init path is never overwritten; that
     * is the user's Gradle setup, not ours.
     */
    fun setEnabled(context: Context, enabled: Boolean): Result<Unit> = runCatching {
        val rootfs = ShellPaths.rootfsDir(context)
        val script = scriptText(context)
        if (enabled) {
            writeIfChanged(File(rootfs, SCRIPT_GUEST.trimStart('/')), script)
            writeIfChanged(File(rootfs, TEMPLATE_GUEST.trimStart('/')), script)
            ensureLink(rootfs) { script }
        } else {
            val link = File(rootfs, LINK_GUEST.trimStart('/'))
            val state = linkState(context)
            if (state.exists) {
                require(state.ours) { "Refusing to remove $LINK_GUEST: it is not an AKN Foundry bridge." }
                Files.deleteIfExists(link.toPath())
            }
        }
    }

    private data class LinkState(val exists: Boolean, val ours: Boolean)

    private fun linkState(context: Context): LinkState =
        linkStateFor(File(ShellPaths.rootfsDir(context), LINK_GUEST.trimStart('/')))

    private fun ensureLink(rootfs: File, script: () -> String) {
        val link = File(rootfs, LINK_GUEST.trimStart('/'))
        val state = linkStateFor(link)
        if (state.exists) {
            require(state.ours) { "Refusing to replace $LINK_GUEST: it is not an AKN Foundry bridge." }
            Files.deleteIfExists(link.toPath())
        }
        link.parentFile?.mkdirs()
        runCatching {
            Files.createSymbolicLink(link.toPath(), Paths.get(SCRIPT_GUEST))
        }.onFailure {
            // Some Android-backed filesystems refuse links. A copy still works; Gradle loads it
            // from the same path.
            link.writeText(script())
        }
    }

    private fun linkStateFor(link: File): LinkState {
        if (!link.exists() && !Files.isSymbolicLink(link.toPath())) return LinkState(false, false)
        val ours = runCatching {
            if (Files.isSymbolicLink(link.toPath())) {
                val target = Files.readSymbolicLink(link.toPath()).toString()
                target == SCRIPT_GUEST || target.endsWith(SCRIPT_GUEST)
            } else {
                link.isFile && link.readText().contains(MARKER)
            }
        }.getOrDefault(false)
        return LinkState(true, ours)
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && runCatching { file.readText() }.getOrDefault("") == content) return
        file.parentFile?.mkdirs()
        file.writeText(content)
    }
}

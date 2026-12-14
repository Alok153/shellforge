package com.termfold.app.core

import androidx.annotation.StringRes
import com.termfold.app.R

/**
 * A session preset.
 *
 * Every preset is interactive, because every preset now runs inside the app's own terminal: the
 * shell, and the agents, are just commands started in the bundled Debian environment.
 */
enum class SessionPreset(
    @param:StringRes val labelRes: Int,
    val defaultCommand: String,
) {
    SHELL(R.string.session_preset_shell, ""),
    OPENCODE(R.string.session_preset_opencode, "opencode"),
    PI(R.string.session_preset_pi, "pi"),
    CLAUDE(R.string.session_preset_claude, "claude"),
    CUSTOM(R.string.session_preset_custom, ""),
}

/** How a session starts: a shell command in the terminal, or a native ACP agent chat. */
enum class SessionKind { SHELL, ACP }

data class Session(
    val id: String,
    val name: String,
    val command: String,
    val tint: Int,
    /**
     * Registry id of the ACP agent this session runs as (e.g. "opencode"). Blank means the
     * session opens as an ordinary shell in the terminal.
     */
    val acpAgentId: String = "",
    /**
     * Optional command that installs [command] the first time the session starts and the binary
     * is missing. Empty means the app only prints a hint (the old behaviour).
     */
    val installCommand: String = "",
)

/**
 * A global session template. New projects copy the enabled entries into their session list, and
 * "Apply to existing projects" adds any that are missing.
 */
data class DefaultSession(
    val id: String,
    val name: String,
    val command: String,
    val kind: SessionKind = SessionKind.SHELL,
    val installCommand: String = "",
    val enabled: Boolean = true,
    /** Seeded by the app rather than created by the user. */
    val builtIn: Boolean = false,
    /** Stable key for the seeded presets (empty for custom entries); used by "Restore presets". */
    val presetKey: String = "",
)

data class Folder(
    val id: String,
    val name: String,
    /** The project directory, a host path inside the Debian environment (~/projects/<dir>). */
    val path: String,
    val tint: Int,
    val sessions: List<Session> = emptyList(),
)

data class AppData(
    val folders: List<Folder> = emptyList(),
    /** The global session templates, persisted beside the projects in the same DataStore blob. */
    val defaultSessions: List<DefaultSession> = DefaultSessions.initial(),
) {
    fun folder(id: String?): Folder? = folders.firstOrNull { it.id == id }

    fun session(sessionId: String?): Pair<Folder, Session>? {
        if (sessionId == null) return null
        for (folder in folders) {
            folder.sessions.firstOrNull { it.id == sessionId }?.let { return folder to it }
        }
        return null
    }
}

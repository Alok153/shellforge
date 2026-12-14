package com.termfold.app.core

/**
 * The global session templates every new project starts with.
 *
 * The list lives in the same DataStore JSON blob as the projects, so it survives restarts and
 * app updates. The built-in entries are the free AI agents this app knows how to install; users
 * can switch them on or off, edit them, or add their own.
 */
object DefaultSessions {

    const val PRESET_SHELL = "shell"
    const val PRESET_OPENCODE = "opencode"
    const val PRESET_FREE_PI = "free-pi"
    const val PRESET_ANTIGRAVITY = "antigravity"
    const val PRESET_COPILOT = "copilot"
    const val PRESET_PI = "pi"

    /**
     * Seed entries for a fresh install. The first three are on so a new project is immediately
     * useful; the rest are one tap away in Settings when a provider hits a rate or daily limit.
     */
    fun builtIns(): List<DefaultSession> = listOf(
        DefaultSession(
            id = "default-shell",
            name = "Shell",
            command = "",
            kind = SessionKind.SHELL,
            installCommand = "",
            enabled = true,
            builtIn = true,
            presetKey = PRESET_SHELL,
        ),
        DefaultSession(
            id = "default-opencode",
            name = "OpenCode",
            command = "opencode",
            kind = SessionKind.SHELL,
            installCommand = "",
            enabled = true,
            builtIn = true,
            presetKey = PRESET_OPENCODE,
        ),
        DefaultSession(
            id = "default-free-pi",
            name = "Free-Pi",
            command = "free-pi-cli",
            kind = SessionKind.SHELL,
            installCommand = "npm install -g free-pi-cli@latest",
            enabled = true,
            builtIn = true,
            presetKey = PRESET_FREE_PI,
        ),
        DefaultSession(
            id = "default-antigravity",
            name = "Antigravity",
            command = "agy",
            kind = SessionKind.SHELL,
            installCommand = "curl -fsSL https://antigravity.google/cli/install.sh | bash",
            enabled = false,
            builtIn = true,
            presetKey = PRESET_ANTIGRAVITY,
        ),
        DefaultSession(
            id = "default-copilot",
            name = "Copilot CLI",
            command = "copilot",
            kind = SessionKind.SHELL,
            installCommand = "npm install -g @github/copilot",
            enabled = false,
            builtIn = true,
            presetKey = PRESET_COPILOT,
        ),
        DefaultSession(
            id = "default-pi",
            name = "Pi",
            command = "pi",
            kind = SessionKind.SHELL,
            // The setup script's stand-in is used when present; this covers a bare environment.
            installCommand = "npm install -g --ignore-scripts @earendil-works/pi-coding-agent",
            enabled = false,
            builtIn = true,
            presetKey = PRESET_PI,
        ),
    )

    fun initial(): List<DefaultSession> = builtIns()

    /** Shell is the one template that must always exist, so it is restored if a stored list lost it. */
    fun ensureBase(stored: List<DefaultSession>): List<DefaultSession> {
        val cleaned = stored.distinctBy { it.id }
        if (cleaned.any { it.presetKey == PRESET_SHELL }) return cleaned
        val shell = builtIns().first { it.presetKey == PRESET_SHELL }
        return listOf(shell) + cleaned
    }

    /** Adds any built-in preset that is no longer in [stored], without touching the user's edits. */
    fun restoreMissing(stored: List<DefaultSession>): List<DefaultSession> {
        val keys = stored.map { it.presetKey }.filter { it.isNotBlank() }.toSet()
        return ensureBase(stored + builtIns().filter { it.presetKey !in keys })
    }

    /** The sessions a new project starts with, in template order. */
    fun forNewProject(defaults: List<DefaultSession>): List<Session> =
        defaults.filter { it.enabled }.mapIndexed { index, template ->
            toSession(template, tint = index % 6)
        }

    /** Converts a template into a project session, keeping its one-time install command. */
    fun toSession(template: DefaultSession, tint: Int, id: String = Ids.new()): Session {
        val command = template.command.trim()
        return Session(
            id = id,
            name = template.name.trim(),
            command = if (template.kind == SessionKind.SHELL) command else "",
            tint = tint,
            acpAgentId = if (template.kind == SessionKind.ACP) command else "",
            installCommand = if (template.kind == SessionKind.SHELL) template.installCommand.trim() else "",
        )
    }

    /**
     * Enabled templates that [folder] does not already have. A session matches by label, by
     * shell command, or by ACP agent id, so applying twice never duplicates anything.
     */
    fun missingIn(folder: Folder, defaults: List<DefaultSession>): List<DefaultSession> {
        val names = folder.sessions.map { it.name.trim().lowercase() }.toSet()
        val commands = folder.sessions.map { it.command.trim() }.filter { it.isNotEmpty() }.toSet()
        val agents = folder.sessions.map { it.acpAgentId.trim() }.filter { it.isNotEmpty() }.toSet()
        return defaults.filter { template ->
            if (!template.enabled) return@filter false
            val name = template.name.trim().lowercase()
            val command = template.command.trim()
            // A command can also appear as an ACP agent id (the same provider is offered both
            // ways), so both are checked whichever kind the template is.
            val commandPresent = command.isNotEmpty() && (command in commands || command in agents)
            name !in names && !commandPresent
        }
    }

    /** Returns [folder] with every missing enabled template appended. */
    fun addMissing(folder: Folder, defaults: List<DefaultSession>): Folder {
        val missing = missingIn(folder, defaults)
        if (missing.isEmpty()) return folder
        val start = folder.sessions.size
        val added = missing.mapIndexed { index, template ->
            toSession(template, tint = (start + index) % 6)
        }
        return folder.copy(sessions = folder.sessions + added)
    }
}

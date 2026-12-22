package com.termfold.app.shell

import com.termfold.app.core.Folder
import com.termfold.app.core.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * The standalone shell on `~`.
 *
 * It deliberately has no project folder: [Folder.path] is blank, so [ShellSessions] starts the
 * guest bash at `$HOME` instead of a project directory. The live PTY lives in [TerminalHost] like
 * every other shell, which is what lets the user leave the screen and keep a build or an agent
 * running in the background.
 */
object UniversalShell {
    const val ID = "universal-shell"
    const val PRIMARY = "home"
    const val TITLE = "Universal Shell"

    private val _sessions = MutableStateFlow(listOf(Session(PRIMARY, TITLE, "", 0)))

    /** The shells shown as tabs. The primary shell is always present. */
    val sessions: StateFlow<List<Session>> = _sessions.asStateFlow()

    /** A folder-shaped view for [com.termfold.app.ui.screens.TerminalScreen], rooted at home. */
    fun folder(sessions: List<Session> = _sessions.value): Folder =
        Folder(ID, TITLE, "", 0, sessions)

    /** The terminal spec for one of the universal shells; a null workspace means `$HOME`. */
    fun spec(id: String = PRIMARY): TerminalHost.Spec? {
        val session = _sessions.value.firstOrNull { it.id == id } ?: return null
        return TerminalHost.Spec(
            workspace = null,
            initialCommand = session.command,
            title = session.name,
            installCommand = session.installCommand,
        )
    }

    /** Adds another home-rooted shell and returns its id. */
    fun add(): String {
        val used = _sessions.value.map { it.name }.toSet()
        val number = generateSequence(2) { it + 1 }.first { "Shell $it" !in used }
        val id = UUID.randomUUID().toString()
        _sessions.value = _sessions.value + Session(id, "Shell $number", "", 0)
        return id
    }

    /** Removes an extra shell. The primary shell is never deleted, so `~` always remains. */
    fun remove(id: String) {
        if (id == PRIMARY) return
        _sessions.value = _sessions.value.filterNot { it.id == id }
    }

    /** The [TerminalHost] key for one of the universal shells. */
    fun key(id: String = PRIMARY): String = TerminalHost.sessionKey(ID, id)

    /** True while any universal shell still has a live PTY. */
    fun running(): Boolean = _sessions.value.any {
        TerminalHost.sessionFor(key(it.id))?.isRunning == true
    }
}

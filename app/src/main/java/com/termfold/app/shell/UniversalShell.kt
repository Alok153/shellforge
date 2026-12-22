package com.termfold.app.shell

import android.content.Context
import android.util.Log
import com.termfold.app.core.Folder
import com.termfold.app.core.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializes Universal Shell restarts. A restart tears down a live PTY and forks a replacement,
 * so rapid taps or concurrent callers must never enter that sequence twice: [inFlight] admits one
 * caller at a time and [debounceMs] drops immediate repeats after a completed attempt. Both the
 * in-flight flag and [restarting] are safe to observe from Compose.
 */
class RestartCoordinator(
    private val debounceMs: Long = 750L,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val inFlight = AtomicBoolean(false)
    private val mutex = Mutex()
    private val _restarting = MutableStateFlow(false)
    val restarting: StateFlow<Boolean> = _restarting.asStateFlow()

    private var lastAttemptMs: Long? = null

    suspend fun run(block: suspend () -> Boolean): Boolean {
        // A caller arriving while another restart is in flight is dropped immediately.
        if (!inFlight.compareAndSet(false, true)) return false
        try {
            return mutex.withLock {
                val now = clock()
                val previous = lastAttemptMs
                if (previous != null && now - previous < debounceMs) return@withLock false
                lastAttemptMs = now
                _restarting.value = true
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                } finally {
                    _restarting.value = false
                }
            }
        } finally {
            inFlight.set(false)
        }
    }
}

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

    /** Guards UI restarts against double taps and overlapping background work. */
    val restarts = RestartCoordinator()
    val restarting: StateFlow<Boolean> get() = restarts.restarting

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

    /**
     * Restarts the primary Universal Shell off the main thread. When no PTY is stored yet this
     * starts one in the background; when the old process is alive [TerminalHost.restart] tears it
     * down inside its synchronized lifecycle lock before opening the replacement. Repeated or
     * concurrent calls are debounced/serialized and never throw to the UI.
     */
    suspend fun restart(context: Context): Boolean = restarts.run {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val key = key()
            try {
                if (TerminalHost.sessionFor(key) != null) {
                    val ok = TerminalHost.restart(app, key)
                    if (!ok) Log.w("UniversalShell", "Universal Shell restart returned false")
                    ok
                } else {
                    val spec = spec()
                    if (spec == null) {
                        false
                    } else {
                        TerminalHost.ensureStarted(app, key, spec)
                        true
                    }
                }
            } catch (t: Throwable) {
                // The coordinator also catches, but log here so the cause survives when the
                // restart was triggered from the UI.
                Log.e("UniversalShell", "Universal Shell restart failed", t)
                false
            }
        }
    }
}

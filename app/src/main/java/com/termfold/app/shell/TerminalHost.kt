package com.termfold.app.shell

import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The slice of [TerminalHost] that [TerminalBridge] drives. */
interface TerminalHostCallbacks {
    /** The session to write keystrokes to, or null when nothing is running. */
    fun terminalSession(): TerminalSession?
    fun onScreenUpdated()
    fun onTitleChanged(title: String)

    /**
     * The user zoomed the terminal text by [steps] size steps (positive = larger). Pinch gestures
     * arrive as a stream of small scale factors, so the bridge turns them into discrete steps and
     * the host keeps the resulting size.
     */
    fun onFontStep(steps: Int)
    fun onTap()
    fun onBackPressed()

    /** A one-shot Shift was used by a keystroke; the UI turns its active state off again. */
    fun onShiftConsumed()

    /**
     * A session's process has ended. The session is part of the call because several sessions can
     * be alive at once: a background one exiting must not be reported as if the visible one had.
     */
    fun onSessionFinished(session: TerminalSession)

    /** The program in [session] rang the terminal bell (CLI agents do this when they need you). */
    fun onBell(session: TerminalSession)
}

/**
 * Owns the live terminal sessions.
 *
 * A shell has to outlive the Composable that displays it: recomposition, rotation, and navigating
 * back to the folder list all happen while the guest process keeps running. Holding the sessions
 * here, instead of in Compose state, is what makes that true — the UI attaches to an existing
 * session rather than starting a new one.
 *
 * Sessions are keyed by folder *and* the folder's session entry, so every terminal the user opens
 * keeps its process until it is restarted from inside or the app itself goes away. Opening a
 * second session therefore never kills the first: each tile attaches its own `TerminalView` to a
 * stored session, and each live session remains a real process tree of its own.
 */
object TerminalHost : TerminalHostCallbacks {

    private const val TAG = "TerminalHost"

    /** Everything needed to start a session, kept so an exited one can be restarted. */
    data class Spec(
        val workspace: String?,
        val initialCommand: String,
        val title: String,
        val installCommand: String = "",
    )

    /** A stored session and the bridge that drives it. */
    private class Entry(
        val session: TerminalSession,
        val bridge: TerminalBridge,
        var spec: Spec,
    )

    /**
     * Bumped whenever the set of sessions or the displayed one changes — started, exited, or
     * switched. The UI uses it to re-read what is running; tiles keep their views across focus
     * changes.
     */
    private val _generation = MutableStateFlow(0L)
    val generation: StateFlow<Long> = _generation.asStateFlow()

    /** True once the displayed session's process has exited, so the UI can offer a restart. */
    private val _exited = MutableStateFlow(false)
    val exited: StateFlow<Boolean> = _exited.asStateFlow()

    /** The displayed session's current title, usually set by the shell through OSC escape sequences. */
    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title.asStateFlow()

    /**
     * The terminal font size, shared by every session so zooming one terminal zooms them all, and
     * kept here rather than in Compose state so it survives navigating away and back.
     */
    private val _fontSize = MutableStateFlow(DEFAULT_FONT_SP)
    val fontSize: StateFlow<Int> = _fontSize.asStateFlow()

    /** All stored sessions, keyed by "folderId/sessionId". Guarded by [lock]. */
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Serializes session-map mutations and PTY lifecycle transitions. Restarts can be requested
     * from background work or rapid UI taps; holding this lock around teardown + start keeps a
     * session key from being opened twice or its native PTY descriptor closed twice.
     */
    private val lock = Any()

    private var currentKey: String? = null
    private var bridge: TerminalBridge? = null

    // A tile owns its view only while mounted. The session survives layout changes.
    private val views = mutableMapOf<String, com.termux.view.TerminalView>()
    private fun viewFor(key: String) = synchronized(lock) { views[key] }
    fun attach(key: String, view: com.termux.view.TerminalView) = synchronized(lock) { views[key] = view }
    fun detach(key: String, view: com.termux.view.TerminalView) = synchronized(lock) { views.remove(key, view) }
    fun sessionFor(key: String) = synchronized(lock) { entries[key]?.session }
    fun bridgeFor(key: String) = synchronized(lock) { entries[key]?.bridge }

    /**
     * UI hooks. They are functions rather than direct references because the UI can be detached
     * while the shell keeps running, and a detached terminal must not be written to.
     */
    var onTap: (() -> Unit)? = null
    var onBackPressed: (() -> Unit)? = null
    var onShiftConsumed: (() -> Unit)? = null

    /** Ctrl+Shift+F in the terminal: the screen opens its find bar. */
    var onFindRequested: (() -> Unit)? = null

    /** Terminal text sizes, in sp. */
    const val MIN_FONT_SP = 7
    const val MAX_FONT_SP = 28
    const val DEFAULT_FONT_SP = 13

    val session: TerminalSession? get() = synchronized(lock) { entries[currentKey]?.session }

    val currentBridge: TerminalBridge? get() = synchronized(lock) { bridge }

    /** A stored shell as the notification watcher sees it. */
    data class LiveSession(
        val key: String,
        val title: String,
        val folderLabel: String,
        val running: Boolean,
        val working: Boolean,
    )

    fun liveSessions(): List<LiveSession> = synchronized(lock) {
        entries.map { (key, entry) ->
            LiveSession(
                key = key,
                title = entry.spec.title,
                folderLabel = entry.spec.workspace?.substringAfterLast('/').orEmpty(),
                running = entry.session.isRunning,
                working = entry.session.isRunning && entry.bridge.isWorking,
            )
        }
    }

    /**
     * The window that owns the terminal display. The main window and the bubble can both have a
     * terminal screen composed, but only one of them is on screen; the one that resumes last
     * claims the display so the output is drawn where the user is looking.
     */
    @Volatile
    var displayOwner: Any? = null
        private set

    fun claimDisplay(owner: Any) {
        if (displayOwner === owner) return
        displayOwner = owner
        // Recreates the terminal views, and only the owner registers its views.
        _generation.value += 1
    }

    /** Whether the stored session for [key] is running something right now (see TerminalBridge). */
    fun isWorking(key: String): Boolean = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized false
        entry.session.isRunning && entry.bridge.isWorking
    }

    /** The host key under which a folder's session entry is stored. */
    fun sessionKey(folderId: String, sessionId: String): String = "$folderId/$sessionId"

    /**
     * Ends the session stored for [key] and forgets it, releasing its PRoot process tree so an
     * idle shell stops consuming memory. The next open of this session starts a fresh one.
     */
    fun closeSession(key: String) = synchronized(lock) {
        if (key !in entries) return@synchronized
        destroyLocked(key)
        _generation.value += 1
    }

    /**
     * Makes the session for [key] the displayed one, starting a fresh process only when none is
     * stored yet or the stored one has died. Cheap when the terminal is already up, so it is safe
     * to call from a Composable effect.
     */
    fun ensureStarted(context: Context, key: String, spec: Spec) = synchronized(lock) {
        val entry = entries[key]
        if (entry != null && entry.session.isRunning && entry.spec.copy(title = spec.title) == spec) {
            entry.spec = spec
            if (currentKey == key && entry.session.title.isNullOrBlank()) _title.value = spec.title
            if (currentKey != key) switchToLocked(key)
            return@synchronized
        }
        // Nothing usable is stored: replace an exited (or stale-spec) entry with a fresh process.
        destroyLocked(key)
        openLocked(context.applicationContext, key, spec)
    }

    /** Points the UI at an already-stored live session without touching any process. */
    private fun switchToLocked(key: String) {
        val entry = entries[key] ?: return
        currentKey = key
        bridge = entry.bridge
        _exited.value = !entry.session.isRunning
        _title.value = entry.session.title?.takeIf { it.isNotBlank() } ?: entry.spec.title
        _generation.value += 1
        Log.i(TAG, "Attached '${entry.spec.title}' (${entries.size} stored)")
    }

    private fun openLocked(context: Context, key: String, spec: Spec) {
        val callbacks = object : TerminalHostCallbacks by this {
            override fun terminalSession() = sessionFor(key)
            private var drawPending = false
            override fun onScreenUpdated() {
                val view = viewFor(key) ?: return
                if (drawPending) return
                drawPending = true
                view.postOnAnimation {
                    drawPending = false
                    viewFor(key)?.onScreenUpdated()
                }
            }
            override fun onTitleChanged(title: String) {
                if (currentKey == key) _title.value = title
            }
            override fun onTap() {
                if (currentKey == key) this@TerminalHost.onTap()
            }
        }
        val client = TerminalBridge(context, callbacks)
        val started = ShellSessions.start(
            context = context,
            client = client,
            workspace = spec.workspace,
            initialCommand = spec.initialCommand,
            sessionName = spec.title,
            installCommand = spec.installCommand,
        )

        entries[key] = Entry(started, client, spec)
        currentKey = key
        bridge = client
        _exited.value = false
        _title.value = spec.title
        _generation.value += 1
        Log.i(TAG, "Started '${spec.title}' workspace=${spec.workspace}")
    }

    /**
     * Ends one stored session and forgets it, which also ends its PRoot process tree. Removing
     * the entry first makes this idempotent: a repeated close/restart cannot finish the same
     * native PTY twice, and any cleanup error is logged instead of crashing the caller.
     */
    private fun destroyLocked(key: String): Boolean {
        val entry = entries.remove(key) ?: return false
        runCatching { entry.session.finishIfRunning() }
            .onFailure { Log.w(TAG, "Could not finish the session cleanly", it) }
        if (currentKey == key) {
            currentKey = null
            bridge = null
        }
        views.remove(key)
        return true
    }

    /**
     * The colour scheme changed: every stored session goes back to the (new) default colours,
     * and every visible terminal repaints with the new background.
     */
    fun recolor() {
        val snapshot = synchronized(lock) { entries.values.toList() }
        snapshot.forEach { entry -> runCatching { entry.session.emulator?.mColors?.reset() } }
        val snapshotViews = synchronized(lock) { views.values.toList() }
        snapshotViews.forEach { view ->
            view.setBackgroundColor(ShellTheme.windowBackground)
            view.onScreenUpdated()
        }
    }

    /** Ends the displayed session and starts a fresh one with the same spec. */
    fun restart(context: Context): Boolean {
        val key = synchronized(lock) { currentKey } ?: return false
        return restart(context, key)
    }

    /**
     * Ends the stored session for [key] and starts a fresh one with the same spec. Teardown and
     * replacement happen under [lock] so concurrent callers cannot race the PTY close, and a
     * failed start is logged and reported instead of crashing the UI thread.
     */
    fun restart(context: Context, key: String): Boolean = synchronized(lock) {
        val spec = entries[key]?.spec ?: return@synchronized false
        destroyLocked(key)
        try {
            openLocked(context.applicationContext, key, spec)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not restart session '$key'", t)
            _generation.value += 1
            false
        }
    }

    /** Sends raw text to the displayed shell, as if it had been typed. */
    fun write(text: String) {
        session?.write(text)
    }

    /**
     * Pastes the clipboard into the shell.
     *
     * Text goes through the emulator's own paste, which wraps it in bracketed-paste markers
     * whenever the program asked for them (bash, Claude Code, OpenCode and vim all do), so a
     * multi-line snippet arrives as one paste instead of being run line by line, and TUIs keep
     * its newlines.
     *
     * An image is saved into the guest and its path is typed instead: terminal agents take an
     * image by path, and there is no other way to hand one across a PTY.
     *
     * Returns false when the clipboard held nothing usable.
     */
    fun paste(context: Context): Boolean {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val item = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return false
        val uri = item.uri
        if (uri != null && com.termfold.app.acp.PastedImages.isImage(context, uri)) {
            insertImage(context, uri)
            return true
        }
        val text = item.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() } ?: return false
        val emulator = session?.emulator
        if (emulator != null) emulator.paste(text) else write(text)
        return true
    }

    /**
     * Copies an image into the guest's /tmp and types its path at the cursor. Decoding happens
     * off the main thread; the path is typed when it is ready.
     */
    fun insertImage(context: Context, uri: android.net.Uri) {
        val target = session ?: return
        val app = context.applicationContext
        Thread {
            val encoded = com.termfold.app.acp.PastedImages.load(app, uri) ?: return@Thread
            val dir = java.io.File(ShellPaths.rootfsDir(app), "tmp/termfold")
            dir.mkdirs()
            val name = "image-${System.currentTimeMillis()}.${encoded.extension}"
            java.io.File(dir, name).writeBytes(encoded.bytes)
            // Delivered as a paste (bracketed), not typed: Codex and Claude Code turn a *pasted*
            // image path into an image attachment. The emulator is not thread-safe, hence main.
            val path = "/tmp/termfold/$name"
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val emulator = target.emulator
                if (emulator != null) emulator.paste(path) else target.write("$path ")
            }
        }.start()
    }

    // --- TerminalHostCallbacks ------------------------------------------------------------------

    override fun terminalSession(): TerminalSession? = session

    override fun onScreenUpdated() {
        synchronized(lock) { views[currentKey] }?.onScreenUpdated()
    }

    override fun onTitleChanged(title: String) {
        _title.value = title
    }

    override fun onFontStep(steps: Int) {
        _fontSize.value = (_fontSize.value + steps).coerceIn(MIN_FONT_SP, MAX_FONT_SP)
    }

    override fun onTap() {
        onTap?.invoke()
    }

    override fun onBackPressed() {
        onBackPressed?.invoke()
    }

    override fun onShiftConsumed() {
        onShiftConsumed?.invoke()
    }

    /** Set by the app so the bell can reach the notification watcher without a dependency cycle. */
    var onBellRung: ((key: String, title: String) -> Unit)? = null

    override fun onBell(session: TerminalSession) {
        val found = synchronized(lock) {
            entries.entries.firstOrNull { it.value.session === session }?.let { it.key to it.value.spec.title }
        } ?: return
        onBellRung?.invoke(found.first, found.second)
    }

    override fun onSessionFinished(session: TerminalSession) {
        // Several sessions run side by side, so the exit only counts as *the* terminal's exit when
        // it happened to the session currently on screen. A background shell dying just sits in
        // its entry until the user next opens it, and is then replaced with a fresh process.
        synchronized(lock) {
            if (entries[currentKey]?.session === session) {
                _exited.value = true
            } else if (entries.values.any { it.session === session }) {
                _generation.value += 1
            }
        }
    }
}

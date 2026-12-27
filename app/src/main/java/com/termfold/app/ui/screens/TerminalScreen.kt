package com.termfold.app.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.automirrored.outlined.KeyboardTab
import androidx.compose.material.icons.automirrored.outlined.LastPage
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FirstPage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.R
import com.termfold.app.core.Folder
import com.termfold.app.shell.ShellTheme
import com.termfold.app.shell.TerminalHost
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.PhysicalKeyboard
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.launch

/**
 * The terminal screen: a real Debian shell rendered in-app.
 *
 * The shell is a full PTY running inside the bundled Linux environment, so full-screen TUIs such
 * as OpenCode and Pi work here directly. Nothing is handed off to another app.
 *
 * A folder can hold several shells. Their numbered tabs stay above the grid, and up to four
 * running shells share the screen as tiles; the focused tile has the accent border and receives
 * typing. The compact extra-keys bar stays underneath in every layout.
 */
@Composable
fun TerminalScreen(
    folder: Folder,
    sessionId: String,
    onNewShell: () -> String,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onDeleteShell: ((String, String?) -> Unit)? = null,
    modifier: Modifier = Modifier,
    filesOpen: Boolean = false,
    onToggleFiles: () -> Unit = {},
    onOpenLocalModels: () -> Unit = {},
) {
    val context = LocalContext.current
    val exited by TerminalHost.exited.collectAsStateWithLifecycle()
    val fontSize by TerminalHost.fontSize.collectAsStateWithLifecycle()
    val generation by TerminalHost.generation.collectAsStateWithLifecycle()

    val windows = remember(folder.sessions) { folder.sessions.filter { it.acpAgentId.isBlank() } }
    var pendingShell by rememberSaveable(folder.id) { mutableStateOf<String?>(null) }
    var selected by rememberSaveable(folder.id, sessionId) { mutableStateOf(sessionId) }
    val active = windows.find { it.id == selected } ?: windows.find { it.id == sessionId } ?: return
    val sessionName = active.name
    val initialCommand = active.command
    var maximized by rememberSaveable { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var sessionMenu by remember { mutableStateOf(false) }

    var controlDown by remember { mutableStateOf(false) }
    var altDown by remember { mutableStateOf(false) }
    var shiftDown by remember { mutableStateOf(false) }
    var shiftLocked by remember { mutableStateOf(false) }
    var terminalView by remember { mutableStateOf<com.termux.view.TerminalView?>(null) }

    val keyboard = LocalSoftwareKeyboardController.current

    // The image key: the picked image is copied into the guest and its path typed at the cursor,
    // which is how terminal agents (Claude Code, OpenCode, Pi) take an image.
    val pickImage = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri -> if (uri != null) TerminalHost.insertImage(context, uri) }

    // Start (or adopt) the session for the active tab. The spec is stable for a given entry, so
    // returning to a live session reuses it rather than restarting PRoot. Keying by the pair is
    // what lets several sessions of one folder keep their shells side by side.
    val sessionKey = TerminalHost.sessionKey(folder.id, active.id)
    val spec = remember(folder.id, folder.path, initialCommand, active.installCommand, sessionName) {
        TerminalHost.Spec(
            workspace = folder.path.takeIf { it.isNotBlank() },
            initialCommand = initialCommand,
            title = sessionName,
            installCommand = active.installCommand,
        )
    }

    LaunchedEffect(sessionKey, spec) {
        TerminalHost.ensureStarted(context, sessionKey, spec)
    }

    // Focus immediately on a tile switch so the first keystroke reaches the new shell.
    LaunchedEffect(sessionKey, terminalView) {
        val view = terminalView ?: return@LaunchedEffect
        requestTerminalFocus(view, keyboard)
        // A newly mounted AndroidView may not yet have a window token.
        if (!view.isAttachedToWindow) {
            androidx.compose.runtime.withFrameNanos { }
            requestTerminalFocus(view, keyboard)
        }
    }

    // The UI hooks are re-registered on every entry, because the previous screen may have left
    // them pointing at a Composable that no longer exists.
    // Search through the scrollback (header button or Ctrl+Shift+F).
    var findOpen by remember { mutableStateOf(false) }
    val findQuery = androidx.compose.foundation.text.input.rememberTextFieldState()
    var matches by remember { mutableStateOf<List<TermMatch>>(emptyList()) }
    var currentMatch by remember { mutableStateOf(-1) }
    fun goTo(index: Int) {
        val view = terminalView ?: return
        if (matches.isEmpty()) return
        currentMatch = (index + matches.size) % matches.size
        scrollToMatch(view, matches[currentMatch])
    }
    fun closeFind() {
        findOpen = false
        matches = emptyList()
        currentMatch = -1
        terminalView?.let { scrollToBottom(it); requestTerminalFocus(it, keyboard) }
    }
    LaunchedEffect(findOpen, generation, terminalView) {
        if (!findOpen) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { findQuery.text.toString() }.collect { q ->
            kotlinx.coroutines.delay(120)
            val view = terminalView ?: return@collect
            matches = findInTerminal(view, q)
            // Start from the newest match, the way terminals search upward from the prompt.
            if (matches.isEmpty()) currentMatch = -1 else goTo(matches.lastIndex)
        }
    }

    fun focus(id: String) {
        if (id == active.id) return
        TerminalHost.currentBridge?.setControlKey(false)
        TerminalHost.currentBridge?.setAltKey(false)
        TerminalHost.currentBridge?.setShiftKey(false)
        TerminalHost.currentBridge?.setShiftLocked(false)
        controlDown = false
        altDown = false
        shiftDown = false
        shiftLocked = false
        findOpen = false
        matches = emptyList()
        terminalView = null
        selected = id
    }

    // Wait for the saved entry before switching. The original preset may run a command.
    LaunchedEffect(windows, pendingShell) {
        val id = pendingShell ?: return@LaunchedEffect
        if (windows.any { it.id == id }) {
            pendingShell = null
            maximized = false
            focus(id)
        }
    }

    DisposableEffect(folder.id) {
        val host = TerminalHost
        val find = { findOpen = true }
        val tap = { requestTerminalFocus(terminalView, keyboard) }
        val back = { onBack() }
        val shiftUsed = { shiftDown = false }
        host.onFindRequested = find
        host.onTap = tap
        host.onBackPressed = back
        host.onShiftConsumed = shiftUsed
        onDispose {
            // The bubble and the main window can both have this screen; only clear our own hooks.
            if (host.onTap === tap) host.onTap = null
            if (host.onFindRequested === find) host.onFindRequested = null
            if (host.onBackPressed === back) host.onBackPressed = null
            if (host.onShiftConsumed === shiftUsed) host.onShiftConsumed = null
            // The keyboard was raised for the terminal, so it leaves with it. Otherwise it stays
            // up over the folder screen and covers half of the session list.
            runCatching { keyboard?.hide() }
            terminalView?.let { view ->
                runCatching {
                    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as? android.view.inputmethod.InputMethodManager
                    imm?.hideSoftInputFromWindow(view.windowToken, 0)
                }
            }
        }
    }

    fun applyShift(down: Boolean, locked: Boolean) {
        shiftDown = down
        shiftLocked = locked
        TerminalHost.currentBridge?.setShiftKey(down)
        TerminalHost.currentBridge?.setShiftLocked(locked)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))
            .imePadding(),
    ) {
        var closing by remember(sessionKey) { mutableStateOf(false) }
        val running = remember(generation, windows, active) {
            windows.filter {
                it == active || TerminalHost.sessionFor(TerminalHost.sessionKey(folder.id, it.id))?.isRunning == true
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 700.dp
            if (closing) {
                fun stop(delete: Boolean) {
                    closing = false
                    val next = windows.firstOrNull {
                        it != active && TerminalHost.sessionFor(TerminalHost.sessionKey(folder.id, it.id))?.isRunning == true
                    }
                    TerminalHost.closeSession(sessionKey)
                    if (next == null) onBack() else focus(next.id)
                    if (delete) onDeleteShell?.invoke(active.id, next?.id)
                }
                AlertDialog(
                    onDismissRequest = { closing = false },
                    shape = androidx.compose.ui.graphics.RectangleShape,
                    title = { Text(active.name) },
                    text = { Text(if (onDeleteShell != null) stringResource(R.string.close_shell_body) else "This stops running commands.") },
                    confirmButton = {
                        TextButton(onClick = { stop(false) }) {
                            Text(stringResource(R.string.close_shell))
                        }
                    },
                    dismissButton = {
                        Row {
                            TextButton(onClick = { closing = false }) { Text(stringResource(android.R.string.cancel)) }
                            if (onDeleteShell != null) TextButton(onClick = { stop(true) }) {
                                Text(stringResource(R.string.delete_shell), color = Palette.Pink)
                            }
                        }
                    },
                )
            }
            val liveTitle by TerminalHost.title.collectAsStateWithLifecycle()
            val title = if (exited) stringResource(R.string.terminal_exited)
                else "${folder.name} / ${liveTitle.ifBlank { sessionName }}"
            Column {
                Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                    BareIconButton(TermFoldIcons.Back, stringResource(R.string.cd_back), onBack)
                    val scroll = rememberScrollState()
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    LaunchedEffect(active, scroll.maxValue) {
                        scroll.scrollTo(with(density) { (44 * windows.indexOf(active)).dp.roundToPx() })
                    }
                    Row(Modifier.weight(1f).horizontalScroll(scroll)) {
                        windows.forEachIndexed { i, window ->
                            Box(Modifier.size(44.dp).semantics { contentDescription = window.name }
                                .clickable { focus(window.id) }, contentAlignment = Alignment.Center) {
                                Text((i + 1).toString(), fontFamily = Mono, fontSize = 15.sp,
                                    color = when {
                                        window == active -> Palette.Accent
                                        window in running -> Palette.Text
                                        else -> Palette.TextFaint
                                    })
                                if (window == active) Box(Modifier.align(Alignment.BottomCenter)
                                    .size(22.dp, 2.dp).background(Palette.Accent))
                            }
                        }
                    }
                    BareIconButton(TermFoldIcons.Plus, stringResource(R.string.new_shell_window), {
                        if (pendingShell == null) pendingShell = onNewShell()
                    })
                    BareIconButton(TermFoldIcons.Close, stringResource(R.string.close_shell), { closing = true })
                    if (!compact) Text(title, Modifier.weight(1f).padding(horizontal = 10.dp),
                        fontFamily = Mono, fontSize = 13.sp, color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (running.size > 1) {
                        val label = stringResource(if (maximized) R.string.tile_windows else R.string.maximize_window)
                        Box(Modifier.size(44.dp).semantics { contentDescription = label }
                            .clickable { maximized = !maximized }, contentAlignment = Alignment.Center) {
                            Row(Modifier.size(20.dp, 16.dp).border(1.dp, Palette.Text), horizontalArrangement = Arrangement.Center) {
                                if (!maximized) Box(Modifier.size(1.dp, 16.dp).background(Palette.Text))
                            }
                        }
                    }
                    if (!compact) {
                        HeaderToggle(TermFoldIcons.Search, stringResource(R.string.terminal_find), findOpen) {
                            if (findOpen) closeFind() else findOpen = true
                        }
                        PreviewButton(com.termfold.app.shell.Projects.guestPath(context, folder.path))
                        FilesButton(open = filesOpen, onClick = onToggleFiles)
                    }
                    BareIconButton(TermFoldIcons.Sliders, stringResource(R.string.terminal_controls), { tools = !tools })
                    // The session's own actions live in a top-right menu, divided into SESSION
                    // (shell lifecycle and search) and CONFIG (layout/panel toggles).
                    Box {
                        BareIconButton(TermFoldIcons.More, "Session menu", { sessionMenu = true }, tint = Palette.Text)
                        DropdownMenu(
                            expanded = sessionMenu,
                            onDismissRequest = { sessionMenu = false },
                            containerColor = Palette.Card,
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            TerminalMenuLabel("SESSION")
                            TerminalMenuEntry(TermFoldIcons.Plus, stringResource(R.string.new_shell_window)) {
                                sessionMenu = false
                                if (pendingShell == null) pendingShell = onNewShell()
                            }
                            TerminalMenuEntry(TermFoldIcons.Refresh, stringResource(R.string.action_restart)) {
                                sessionMenu = false
                                onRestart()
                            }
                            TerminalMenuEntry(
                                TermFoldIcons.Search,
                                stringResource(R.string.terminal_find),
                            ) {
                                sessionMenu = false
                                if (findOpen) closeFind() else findOpen = true
                            }
                            TerminalMenuEntry(
                                TermFoldIcons.Close,
                                stringResource(R.string.close_shell),
                                tint = Palette.Pink,
                            ) {
                                sessionMenu = false
                                closing = true
                            }
                            HorizontalDivider(
                                color = Palette.BorderSoft,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                            TerminalMenuLabel("CONFIG")
                            TerminalMenuEntry(
                                TermFoldIcons.Sliders,
                                stringResource(R.string.terminal_controls),
                            ) {
                                sessionMenu = false
                                tools = !tools
                            }
                            if (running.size > 1) {
                                TerminalMenuEntry(
                                    TermFoldIcons.Grid,
                                    stringResource(
                                        if (maximized) R.string.tile_windows else R.string.maximize_window
                                    ),
                                ) {
                                    sessionMenu = false
                                    maximized = !maximized
                                }
                            }
                            TerminalMenuEntry(
                                TermFoldIcons.Files,
                                stringResource(R.string.files_toggle),
                            ) {
                                sessionMenu = false
                                onToggleFiles()
                            }
                            TerminalMenuEntry(
                                TermFoldIcons.Globe,
                                stringResource(R.string.preview_title),
                            ) {
                                sessionMenu = false
                                com.termfold.app.preview.Preview.open(
                                    projectDir = com.termfold.app.shell.Projects.guestPath(context, folder.path)
                                )
                            }
                        }
                    }
                }
                if (compact && (tools || exited)) Text(title, Modifier.padding(start = 10.dp, bottom = 4.dp),
                    color = if (exited) Palette.Pink else Palette.TextDim, fontFamily = Mono,
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (tools || exited) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (compact) {
                        HeaderToggle(TermFoldIcons.Search, stringResource(R.string.terminal_find), findOpen) {
                            if (findOpen) closeFind() else findOpen = true
                        }
                        PreviewButton(com.termfold.app.shell.Projects.guestPath(context, folder.path))
                        FilesButton(open = filesOpen, onClick = onToggleFiles)
                    }
                    ToolButton("−", { TerminalHost.onFontStep(-1) })
                    ToolButton("+", { TerminalHost.onFontStep(1) })
                    ToolButton(stringResource(if (exited) R.string.action_restart else R.string.action_reset), onRestart)
                }
            }
        }

        if (findOpen) {
            TerminalFindBar(
                state = findQuery,
                count = matches.size,
                current = currentMatch,
                onPrevious = { goTo(currentMatch - 1) },
                onNext = { goTo(currentMatch + 1) },
                onClose = ::closeFind,
            )
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val columns = if (maxWidth >= 660.dp) 2 else 1
            val rows = if (maxHeight >= 440.dp) 2 else 1
            val capacity = if (maximized) 1 else columns * rows
            val visible = running.take(capacity).toMutableList()
            if (active !in visible) visible[visible.lastIndex] = active
            val theme by ShellTheme.current
            val gap = if (columns == 2) 8.dp else 4.dp
            // Keep every tile under one parent. Moving a focused terminal into another
            // Column during an IME resize would replace its AndroidView and reopen the IME.
            val count = minOf(columns, visible.size)
            val width = ((maxWidth - gap * (count + 1)) / count).coerceAtLeast(0.dp)
            visible.forEachIndexed { index, window ->
                val column = index % count
                val row = index / count
                val depth = if (column + count < visible.size) 2 else 1
                val height = ((maxHeight - gap * (depth - 1)) / depth).coerceAtLeast(0.dp)
                val focused = window == active
                val id = TerminalHost.sessionKey(folder.id, window.id)
                key(id) {
                    Box(
                        Modifier.offset(gap + (width + gap) * column, (height + gap) * row)
                            .size(width, height)
                            .border(1.dp, if (focused) Palette.Accent else Palette.Border)
                            .padding(1.dp).background(androidx.compose.ui.graphics.Color(theme.background)),
                    ) {
                        EmbeddedTerminal(
                            modifier = Modifier.fillMaxSize().padding(vertical = 3.dp),
                            sessionKey = id,
                            focused = focused,
                            fontSizeSp = fontSize,
                            onReady = { view -> terminalView = view },
                            highlights = if (focused && findOpen) matches else emptyList(),
                            currentHighlight = currentMatch,
                        )
                        if (!focused) Box(Modifier.fillMaxSize()
                            .semantics { contentDescription = window.name }.clickable { focus(window.id) })
                    }
                }
            }
        }

        if (!PhysicalKeyboard.inUse) KeyRow(
            onOpenLocalModels = onOpenLocalModels,
            controlDown = controlDown,
            altDown = altDown,
            shiftDown = shiftDown,
            shiftLocked = shiftLocked,
            onToggleControl = {
                controlDown = !controlDown
                TerminalHost.currentBridge?.setControlKey(controlDown)
            },
            onToggleAlt = {
                altDown = !altDown
                TerminalHost.currentBridge?.setAltKey(altDown)
            },
            onShiftTap = {
                // A tap turns a one-shot Shift on or off; tapping a locked Shift releases it.
                if (shiftLocked || shiftDown) applyShift(false, false) else applyShift(true, false)
            },
            onShiftLock = {
                // Double-tap or long-press keeps Shift on like Caps Lock.
                if (shiftLocked) applyShift(false, false) else applyShift(true, true)
            },
            onKey = { key ->
                if (key == SpecialKey.IMAGE) {
                    pickImage.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                        ),
                    )
                    return@KeyRow
                }
                TerminalHost.currentBridge?.let { bridge ->
                    when (key) {
                        SpecialKey.ESC -> bridge.sendEscape()
                        SpecialKey.TAB -> bridge.sendTab()
                        SpecialKey.ENTER -> bridge.sendEnter()
                        SpecialKey.CTRL_C -> bridge.sendControl('C')
                        SpecialKey.CTRL_D -> bridge.sendControl('D')
                        SpecialKey.PASTE -> TerminalHost.paste(context)
                        SpecialKey.PIPE -> bridge.sendCharacter('|')
                        SpecialKey.DASH -> bridge.sendCharacter('-')
                        SpecialKey.SLASH -> bridge.sendCharacter('/')
                        // Cursor keys switch to their Shift (selection) forms automatically.
                        SpecialKey.UP -> bridge.sendArrow('A')
                        SpecialKey.DOWN -> bridge.sendArrow('B')
                        SpecialKey.RIGHT -> bridge.sendArrow('C')
                        SpecialKey.LEFT -> bridge.sendArrow('D')
                        SpecialKey.HOME -> bridge.sendHome()
                        SpecialKey.END -> bridge.sendEnd()
                        SpecialKey.PAGE_UP -> bridge.sendSequence("\u001b[5~")
                        SpecialKey.PAGE_DOWN -> bridge.sendSequence("\u001b[6~")
                        SpecialKey.IMAGE -> Unit
                    }
                }
            },
        )
    }
}

/** A compact menu section label inside the terminal session menu. */
@Composable
private fun TerminalMenuLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = Palette.TextFaint,
    )
}

@Composable
private fun TerminalMenuEntry(
    icon: ImageVector,
    label: String,
    tint: androidx.compose.ui.graphics.Color = Palette.Accent,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(label, color = Palette.Text, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = { Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp)) },
        onClick = onClick,
    )
}

/** A compact tool button in the terminal's controls strip. */
@Composable
private fun ToolButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(Palette.Card)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Palette.Text,
        )
    }
}

/** One key of the extra-keys row. */
private data class ExtraKey(
    val label: String,
    val key: SpecialKey? = null,
    val primary: Boolean = false,
    /** Material vector glyph; when null the short text [label] is drawn instead. */
    val icon: ImageVector? = null,
    /** Share of the row, relative to a plain key. */
    val weight: Float = 1f,
    /** Keeps firing while held, like a hardware key (the arrows). */
    val repeats: Boolean = false,
)

/**
 * The extra keys a touch keyboard cannot provide.
 *
 * Landscape keeps the two-row bar (modifiers/commands above, navigation below) at 32dp keys and
 * 4dp outer padding. Wide portrait keeps the original three-row bar. On a compact portrait phone
 * the first row is a clipped, horizontally scrollable strip with fixed 36–44dp keys, while the
 * arrow block is pinned at the right: `↑` is directly above `↓` and orange Enter directly above
 * `→`. The navigation row underneath keeps Home/End/PgUp/PgDn and the punctuation keys aligned
 * with that same three-column block.
 */
@Composable
private fun KeyRow(
    onOpenLocalModels: () -> Unit,
    controlDown: Boolean,
    altDown: Boolean,
    shiftDown: Boolean,
    shiftLocked: Boolean,
    onToggleControl: () -> Unit,
    onToggleAlt: () -> Unit,
    onShiftTap: () -> Unit,
    onShiftLock: () -> Unit,
    onKey: (SpecialKey) -> Unit,
) {
    val esc = ExtraKey(stringResource(R.string.key_esc), SpecialKey.ESC)
    val tab = ExtraKey(stringResource(R.string.key_tab), SpecialKey.TAB, icon = Icons.AutoMirrored.Outlined.KeyboardTab)
    val commands = listOf(
        ExtraKey(stringResource(R.string.key_ctrl_c), SpecialKey.CTRL_C),
        ExtraKey(stringResource(R.string.key_ctrl_d), SpecialKey.CTRL_D),
        ExtraKey(stringResource(R.string.key_paste), SpecialKey.PASTE, icon = Icons.Outlined.ContentPaste),
        ExtraKey(stringResource(R.string.key_image), SpecialKey.IMAGE, icon = Icons.Outlined.Image),
    )
    val enter = ExtraKey(
        stringResource(R.string.key_enter),
        SpecialKey.ENTER,
        primary = true,
        icon = Icons.AutoMirrored.Outlined.KeyboardReturn,
        weight = 1.2f,
    )
    val bottom = listOf(
        ExtraKey(stringResource(R.string.key_home), SpecialKey.HOME, icon = Icons.Outlined.FirstPage),
        ExtraKey(stringResource(R.string.key_end), SpecialKey.END, icon = Icons.AutoMirrored.Outlined.LastPage),
        ExtraKey(stringResource(R.string.key_pgup), SpecialKey.PAGE_UP),
        ExtraKey(stringResource(R.string.key_pgdn), SpecialKey.PAGE_DOWN),
        ExtraKey(stringResource(R.string.key_pipe), SpecialKey.PIPE, weight = 0.8f),
        ExtraKey(stringResource(R.string.key_slash), SpecialKey.SLASH, weight = 0.8f),
        ExtraKey(stringResource(R.string.key_dash), SpecialKey.DASH, weight = 0.8f),
    )
    val config = LocalConfiguration.current
    val landscape = config.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // Only the compact portrait keyboard changes. Tablets in portrait and every landscape
    // layout keep the original three-row bar.
    val compactPortrait = !landscape && config.screenWidthDp < 600

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                horizontal = if (compactPortrait) 2.dp else 6.dp,
                vertical = if (landscape) 4.dp else 6.dp,
            ),
    ) {
        val wide = maxWidth >= 600.dp
        val keyHeight = when {
            landscape -> 32.dp
            wide -> 40.dp
            else -> 38.dp
        }
        val gap = 4.dp
        val arrowWidth = if (landscape) 38.dp else 36.dp

        if (landscape) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    KeyLine(gap) {
                        ModifierKeys(
                            controlDown, altDown, shiftDown, shiftLocked,
                            keyHeight, wide,
                            onToggleControl, onToggleAlt, onShiftTap, onShiftLock,
                        )
                        listOf(esc, tab).forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                        commands.forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                        ExtraKeyButton(enter, keyHeight, wide, onKey)
                    }
                    KeyLine(gap) {
                        bottom.forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                    }
                }
                ArrowCluster(keyHeight, arrowWidth, gap, wide, onKey, onOpenLocalModels)
            }
        } else if (compactPortrait) {
            // The arrow block is pinned so ↑ sits directly above ↓ and Enter directly above →.
            // The remaining first-row keys scroll horizontally at a readable fixed width instead
            // of being squeezed until their labels disappear.
            val rowHeight = 34.dp
            val blockWidth = arrowWidth * 3 + gap * 2
            val scrollWidth = (maxWidth - blockWidth - gap).coerceAtLeast(0.dp)
            val scrollKeyWidth = ((scrollWidth - gap * 5) / 6f).coerceIn(36.dp, 44.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clipToBounds()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ModifierKeys(
                            controlDown, altDown, shiftDown, shiftLocked,
                            rowHeight, wide,
                            onToggleControl, onToggleAlt, onShiftTap, onShiftLock,
                            keyWidth = scrollKeyWidth,
                            shiftLabel = "⇧",
                        )
                        ExtraKeyButton(
                            esc, rowHeight, wide, onKey, keyWidth = scrollKeyWidth,
                        )
                        ExtraKeyButton(
                            tab, rowHeight, wide, onKey, keyWidth = scrollKeyWidth,
                        )
                        commands.forEach { key ->
                            ExtraKeyButton(
                                key, rowHeight, wide, onKey, keyWidth = scrollKeyWidth,
                            )
                        }
                    }
                    KeyLine(gap) {
                        bottom.forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                    }
                }
                PortraitArrowBlock(
                    keyWidth = arrowWidth,
                    topHeight = rowHeight,
                    bottomHeight = keyHeight,
                    gap = gap,
                    wide = wide,
                    enter = enter,
                    onKey = onKey,
                    onOpenLocalModels = onOpenLocalModels,
                )
            }
        } else {
            KeyLine(gap) {
                ModifierKeys(
                    controlDown, altDown, shiftDown, shiftLocked,
                    keyHeight, wide,
                    onToggleControl, onToggleAlt, onShiftTap, onShiftLock,
                )
                ExtraKeyButton(esc, keyHeight, wide, onKey)
                ExtraKeyButton(tab, keyHeight, wide, onKey)
            }
            Spacer(Modifier.height(gap))
            Row(
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    KeyLine(gap) {
                        commands.forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                        ExtraKeyButton(enter, keyHeight, wide, onKey)
                    }
                    KeyLine(gap) {
                        bottom.forEach { key ->
                            ExtraKeyButton(key, keyHeight, wide, onKey)
                        }
                    }
                }
                ArrowCluster(keyHeight, arrowWidth, gap, wide, onKey, onOpenLocalModels)
            }
        }
    }
}

/** Ctrl, Alt and sticky Shift, always the first three keys of a row. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.ModifierKeys(
    controlDown: Boolean,
    altDown: Boolean,
    shiftDown: Boolean,
    shiftLocked: Boolean,
    keyHeight: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onToggleControl: () -> Unit,
    onToggleAlt: () -> Unit,
    onShiftTap: () -> Unit,
    onShiftLock: () -> Unit,
    keyWidth: androidx.compose.ui.unit.Dp? = null,
    shiftLabel: String? = null,
) {
    val keyModifier = if (keyWidth == null) {
        Modifier.weight(1f)
    } else {
        Modifier.width(keyWidth)
    }
    ModifierKey(
        label = stringResource(R.string.key_ctrl),
        active = controlDown,
        height = keyHeight,
        wide = wide,
        onClick = onToggleControl,
        modifier = keyModifier,
    )
    ModifierKey(
        label = stringResource(R.string.key_alt),
        active = altDown,
        height = keyHeight,
        wide = wide,
        onClick = onToggleAlt,
        modifier = keyModifier,
    )
    ShiftKey(
        active = shiftDown || shiftLocked,
        locked = shiftLocked,
        height = keyHeight,
        wide = wide,
        onTap = onShiftTap,
        onLock = onShiftLock,
        modifier = keyModifier,
        label = shiftLabel ?: stringResource(R.string.key_shift),
    )
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.ExtraKeyButton(
    key: ExtraKey,
    keyHeight: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onKey: (SpecialKey) -> Unit,
    keyWidth: androidx.compose.ui.unit.Dp? = null,
) {
    KeyButton(
        label = key.label,
        icon = key.icon,
        onClick = { key.key?.let(onKey) },
        primary = key.primary,
        height = keyHeight,
        wide = wide,
        modifier = if (keyWidth == null) Modifier.weight(key.weight) else Modifier.width(keyWidth),
        repeats = key.repeats,
    )
}

/**
 * The cursor keys as an inverted T: up over down, with left and right beside it. Keeping the
 * cluster in its own fixed-width column is what stops it from drifting into the text keys as the
 * weighted rows divide the remaining width.
 */
@Composable
private fun ArrowCluster(
    keyHeight: androidx.compose.ui.unit.Dp,
    keyWidth: androidx.compose.ui.unit.Dp,
    gap: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onKey: (SpecialKey) -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(gap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            LocalModelStatusKey(
                height = keyHeight,
                wide = wide,
                onOpenLocalModels = onOpenLocalModels,
                modifier = Modifier.width(keyWidth),
            )
            KeyButton(
                label = "↑",
                onClick = { onKey(SpecialKey.UP) },
                height = keyHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            Spacer(Modifier.width(keyWidth))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            KeyButton(
                label = "←",
                onClick = { onKey(SpecialKey.LEFT) },
                height = keyHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            KeyButton(
                label = "↓",
                onClick = { onKey(SpecialKey.DOWN) },
                height = keyHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            KeyButton(
                label = "→",
                onClick = { onKey(SpecialKey.RIGHT) },
                height = keyHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
        }
    }
}

/**
 * Compact portrait cursor block: a three-column inverted T plus the orange Enter key.
 *
 * `↑` and `↓` share the middle column, and Enter shares the third column with `→`, so the
 * arrow block lines up with the navigation row below it. The empty top-left cell keeps the
 * block exactly three key widths wide while leaving `←` on the second row.
 */
@Composable
private fun PortraitArrowBlock(
    keyWidth: androidx.compose.ui.unit.Dp,
    topHeight: androidx.compose.ui.unit.Dp,
    bottomHeight: androidx.compose.ui.unit.Dp,
    gap: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    enter: ExtraKey,
    onKey: (SpecialKey) -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            LocalModelStatusKey(
                height = topHeight,
                wide = wide,
                onOpenLocalModels = onOpenLocalModels,
                modifier = Modifier.width(keyWidth),
            )
            KeyButton(
                label = "↑",
                onClick = { onKey(SpecialKey.UP) },
                height = topHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            KeyButton(
                label = enter.label,
                icon = enter.icon,
                onClick = { onKey(SpecialKey.ENTER) },
                height = topHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                primary = true,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            KeyButton(
                label = "←",
                onClick = { onKey(SpecialKey.LEFT) },
                height = bottomHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            KeyButton(
                label = "↓",
                onClick = { onKey(SpecialKey.DOWN) },
                height = bottomHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
            KeyButton(
                label = "→",
                onClick = { onKey(SpecialKey.RIGHT) },
                height = bottomHeight,
                wide = wide,
                modifier = Modifier.width(keyWidth),
                repeats = true,
            )
        }
    }
}

/**
 * One weighted row of keys. Every child gets `Modifier.weight(...)` from the caller, so the row
 * always fits the width it is given: there is no horizontal scrolling or off-screen key.
 */
@Composable
private fun KeyLine(
    gap: androidx.compose.ui.unit.Dp,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * Moves input focus to the terminal and raises the keyboard.
 *
 * The soft keyboard follows the focused view, and the focusable here is the `TerminalView`, which
 * is created outside Compose. So focus is requested on the View directly rather than through the
 * focus system: that is what tells `TerminalView` to return an input connection and therefore
 * what makes the IME appear. The Compose controller is asked first, and the platform input
 * manager is asked directly as a fallback, because either alone can silently do nothing
 * depending on what currently holds focus.
 */
private fun requestTerminalFocus(
    view: com.termux.view.TerminalView?,
    keyboard: androidx.compose.ui.platform.SoftwareKeyboardController?,
) {
    if (view == null) return
    view.requestFocus()
    // Typing goes to the focused view either way; with a physical keyboard attached the
    // on-screen one would only cover the terminal.
    if (PhysicalKeyboard.inUse) return
    runCatching { keyboard?.show() }
    runCatching {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.showSoftInput(view, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }
}

/** Every key the on-screen row can send. */
private enum class SpecialKey {    ESC,
    TAB,
    ENTER,
    CTRL_C,
    CTRL_D,
    PASTE,
    IMAGE,
    UP,
    DOWN,
    LEFT,
    RIGHT,
    HOME,
    END,
    PAGE_UP,
    PAGE_DOWN,
    PIPE,
    DASH,
    SLASH,
}

/** Delay before a held key starts repeating, and the interval between repeats after that. */
private const val REPEAT_DELAY_MS = 380L
private const val REPEAT_INTERVAL_MS = 55L

/** How quickly a second tap of Shift must follow the first to lock it. */
private const val SHIFT_DOUBLE_TAP_MS = 320L

/**
 * The shared key surface: a visible press state (a lighter fill and a slight sink) and a light
 * haptic tick, so a tap reads as a key press even when the terminal reacts a moment later.
 * [repeats] keys fire again and again while held.
 */
@Composable
private fun KeySurface(
    fill: androidx.compose.ui.graphics.Color,
    pressedFill: androidx.compose.ui.graphics.Color,
    height: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    repeats: Boolean = false,
    content: @Composable () -> Unit,
) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = androidx.compose.animation.core.tween(70),
        label = "keyScale",
    )
    val currentOnClick by androidx.compose.runtime.rememberUpdatedState(onClick)

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(if (wide) 11.dp else 9.dp))
            .background(if (pressed) pressedFill else fill)
            .pointerInput(repeats) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                        if (repeats) {
                            // Fire now, then keep firing while the finger stays down.
                            currentOnClick()
                            kotlinx.coroutines.coroutineScope {
                                val job = launch {
                                    kotlinx.coroutines.delay(REPEAT_DELAY_MS)
                                    while (true) {
                                        currentOnClick()
                                        kotlinx.coroutines.delay(REPEAT_INTERVAL_MS)
                                    }
                                }
                                tryAwaitRelease()
                                job.cancel()
                            }
                        } else {
                            if (tryAwaitRelease()) currentOnClick()
                        }
                        pressed = false
                    },
                )
            }
            .padding(horizontal = if (wide) 6.dp else 2.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun ModifierKey(
    label: String,
    active: Boolean,
    height: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KeySurface(
        fill = if (active) Palette.Accent else Palette.Card,
        pressedFill = if (active) Palette.Accent.copy(alpha = 0.8f) else Palette.CardPressed,
        height = height,
        wide = wide,
        onClick = onClick,
        modifier = modifier,
    ) {
        KeyLabel(label, wide, if (active) Palette.OnAccent else Palette.Text)
    }
}

/**
 * Sticky Shift: one tap arms it for the next key, a second tap inside the double-tap window (or
 * a long press) locks it on like Caps Lock, and a tap while locked releases it.
 *
 * Kept separate from [KeySurface] because it needs to distinguish a tap from a double tap and a
 * long press while still showing the pressed state immediately.
 */
@Composable
private fun ShiftKey(
    active: Boolean,
    locked: Boolean,
    height: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    onTap: () -> Unit,
    onLock: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Shift",
) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    var lastTapAt by remember { mutableStateOf(0L) }
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = androidx.compose.animation.core.tween(70),
        label = "shiftScale",
    )
    val currentTap by androidx.compose.runtime.rememberUpdatedState(onTap)
    val currentLock by androidx.compose.runtime.rememberUpdatedState(onLock)

    Box(
        modifier = modifier
            .height(height)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(if (wide) 11.dp else 9.dp))
            .background(if (pressed) Palette.Accent.copy(alpha = 0.8f) else if (active) Palette.Accent else Palette.Card)
            .pointerInput(locked) {
                var longPressed = false
                var doubleTapped = false
                detectTapGestures(
                    onPress = {
                        pressed = true
                        longPressed = false
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                        val now = System.currentTimeMillis()
                        doubleTapped = !locked && now - lastTapAt in 1..SHIFT_DOUBLE_TAP_MS
                        lastTapAt = now
                        if (doubleTapped) currentLock()
                        val released = tryAwaitRelease()
                        pressed = false
                        // detectTapGestures reports a long press as a release, so the flag keeps
                        // it from also toggling the key on the way up.
                        if (released && !longPressed && !doubleTapped) currentTap()
                    },
                    onLongPress = {
                        longPressed = true
                        pressed = false
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        if (!doubleTapped) currentLock()
                    },
                )
            }
            .padding(horizontal = if (wide) 6.dp else 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        KeyLabel(label, wide, if (active) Palette.OnAccent else Palette.Text)
        if (locked) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 4.dp)
                    .size(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Palette.OnAccent),
            )
        }
    }
}

@Composable
private fun KeyButton(
    label: String,
    onClick: () -> Unit,
    height: androidx.compose.ui.unit.Dp,
    wide: Boolean,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    repeats: Boolean = false,
    icon: ImageVector? = null,
) {
    KeySurface(
        fill = if (primary) Palette.Accent else Palette.Card,
        pressedFill = if (primary) Palette.Accent.copy(alpha = 0.8f) else Palette.CardPressed,
        height = height,
        wide = wide,
        onClick = onClick,
        modifier = modifier,
        repeats = repeats,
    ) {
        val tint = if (primary) Palette.OnAccent else Palette.Text
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(if (wide) 20.dp else 18.dp),
            )
        } else {
            KeyLabel(label, wide, tint)
        }
    }
}

@Composable
private fun KeyLabel(label: String, wide: Boolean, color: androidx.compose.ui.graphics.Color) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = Mono,
            fontSize = if (wide) 14.sp else 12.sp,
        ),
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
    )
}

@Composable
private fun PillButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Card)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Palette.Text,
        )
    }
}

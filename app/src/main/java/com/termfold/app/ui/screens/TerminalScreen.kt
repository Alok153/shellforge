package com.termfold.app.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FirstPage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.automirrored.outlined.KeyboardTab
import androidx.compose.material.icons.automirrored.outlined.LastPage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.R
import com.termfold.app.core.Folder
import com.termfold.app.shell.TerminalHost
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.PhysicalKeyboard
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons

/**
 * The terminal screen: a real Debian shell rendered in-app.
 *
 * The shell is a full PTY running inside the bundled Linux environment, so full-screen TUIs such
 * as OpenCode and Pi work here directly. Nothing is handed off to another app.
 */
@Composable
fun TerminalScreen(
    folder: Folder,
    sessionId: String,
    sessionName: String,
    initialCommand: String,
    installCommand: String = "",
    onBack: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    filesOpen: Boolean = false,
    onToggleFiles: () -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val exited by TerminalHost.exited.collectAsStateWithLifecycle()
    val liveTitle by TerminalHost.title.collectAsStateWithLifecycle()
    val fontSize by TerminalHost.fontSize.collectAsStateWithLifecycle()
    val generation by TerminalHost.generation.collectAsStateWithLifecycle()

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

    // Start (or adopt) the session for this folder+session pair. The spec is stable for a given
    // entry, so returning to a live session reuses it rather than restarting PRoot. Keying by the
    // pair is what lets several sessions of one folder keep their shells side by side.
    val sessionKey = TerminalHost.sessionKey(folder.id, sessionId)
    val spec = remember(folder.id, folder.path, initialCommand, installCommand, sessionName) {
        TerminalHost.Spec(
            workspace = folder.path.takeIf { it.isNotBlank() },
            initialCommand = initialCommand,
            title = sessionName,
            installCommand = installCommand,
        )
    }

    LaunchedEffect(sessionKey, spec) {
        TerminalHost.ensureStarted(context, sessionKey, spec)
    }

    // Raise the keyboard as soon as the terminal surface exists — on a phone there is no other
    // way to type, and expecting a tap on the terminal first reads as "the keyboard is broken".
    // Re-runs when the displayed session is replaced, and the short delay lets the screen
    // transition finish so the IME is not raised over a screen that is still sliding in.
    LaunchedEffect(sessionKey, generation, terminalView) {
        val view = terminalView ?: return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        requestTerminalFocus(view, keyboard)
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
    LaunchedEffect(findOpen, generation) {
        if (!findOpen) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { findQuery.text.toString() }.collect { q ->
            kotlinx.coroutines.delay(120)
            val view = terminalView ?: return@collect
            matches = findInTerminal(view, q)
            // Start from the newest match, the way terminals search upward from the prompt.
            if (matches.isEmpty()) currentMatch = -1 else goTo(matches.lastIndex)
        }
    }

    DisposableEffect(sessionKey) {
        val host = TerminalHost
        val find = { findOpen = true }
        host.onFindRequested = find
        val tap = { requestTerminalFocus(terminalView, keyboard) }
        val back = { onBack() }
        val shiftUsed = { shiftDown = false }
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
        TerminalHeader(
            title = liveTitle.ifBlank { sessionName },
            subtitle = folder.name,
            exited = exited,
            previewDir = com.termfold.app.shell.Projects.guestPath(androidx.compose.ui.platform.LocalContext.current, folder.path),
            filesOpen = filesOpen,
            onToggleFiles = onToggleFiles,
            findOpen = findOpen,
            onToggleFind = { if (findOpen) closeFind() else findOpen = true },
            onBack = onBack,
            onRestart = onRestart,
            onFontSize = { steps -> TerminalHost.onFontStep(steps) },
        )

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

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            EmbeddedTerminal(
                modifier = Modifier.fillMaxSize(),
                fontSizeSp = fontSize,
                onReady = { view -> terminalView = view },
                highlights = if (findOpen) matches else emptyList(),
                currentHighlight = currentMatch,
            )
        }

        KeyRow(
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

/** Header: current folder, live terminal title, and the state of the shell. */
@Composable
private fun TerminalHeader(
    title: String,
    subtitle: String,
    exited: Boolean,
    previewDir: String?,
    filesOpen: Boolean,
    onToggleFiles: () -> Unit,
    findOpen: Boolean,
    onToggleFind: () -> Unit,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onFontSize: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BareIconButton(
            icon = TermFoldIcons.Back,
            contentDescription = stringResource(R.string.cd_back),
            onClick = onBack,
        )
        Spacer(Modifier.size(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
                maxLines = 1,
            )
            Text(
                text = if (exited) {
                    stringResource(R.string.terminal_exited)
                } else {
                    subtitle
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (exited) Palette.Pink else Palette.TextFaint,
                maxLines = 1,
            )
        }
        HeaderToggle(
            icon = TermFoldIcons.Search,
            label = stringResource(R.string.terminal_find),
            active = findOpen,
            onClick = onToggleFind,
        )
        PreviewButton(previewDir)
        FilesButton(open = filesOpen, onClick = onToggleFiles)
        Spacer(Modifier.size(4.dp))
        PillButton(
            label = "\u2212",
            onClick = { onFontSize(-1) },
            modifier = Modifier.padding(end = 4.dp),
        )
        PillButton(
            label = "+",
            onClick = { onFontSize(1) },
            modifier = Modifier.padding(end = 4.dp),
        )
        if (exited) {
            PillButton(
                label = stringResource(R.string.action_restart),
                onClick = onRestart,
            )
        } else {
            PillButton(
                label = stringResource(R.string.action_reset),
                onClick = onRestart,
            )
        }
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
                ArrowCluster(keyHeight, arrowWidth, gap, wide, onKey)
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
                ArrowCluster(keyHeight, arrowWidth, gap, wide, onKey)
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
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(gap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        KeyButton(
            label = "↑",
            onClick = { onKey(SpecialKey.UP) },
            height = keyHeight,
            wide = wide,
            modifier = Modifier.width(keyWidth),
            repeats = true,
        )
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
) {
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            Spacer(Modifier.width(keyWidth).height(topHeight))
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

package com.termfold.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.termfold.app.R
import com.termfold.app.adb.AdbController
import com.termfold.app.core.CatalogSnapshot
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.Folder
import com.termfold.app.core.FreeAgentsCatalog
import com.termfold.app.core.MarketplaceSnapshot
import com.termfold.app.core.ProjectSkill
import com.termfold.app.core.ProjectSkills
import com.termfold.app.core.SkillsMarketplace
import com.termfold.app.crash.AndroidTestBridge
import com.termfold.app.crash.CrashReportStore
import com.termfold.app.linux.LinuxApps
import com.termfold.app.sandbox.SandboxRuntime
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.components.BrandMark
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import com.termfold.app.ui.theme.folderTint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

private data class DrawerCounts(
    val models: Int = 0,
    val agents: Int = 0,
    val skillsInstalled: Int = 0,
    val skillsAvailable: Int = 0,
    val adbInstalled: Boolean? = null,
    val bridge: Boolean = false,
    val crashes: Int = 0,
    val sandboxLib: Boolean = false,
    val sandboxRunning: Boolean = false,
    val runtimeReady: Int = 0,
    val apps: Int = 0,
    val localModelsState: String = "Off",
)

private data class DrawerLoad(
    val counts: DrawerCounts,
    val catalog: CatalogSnapshot?,
    val skills: List<ProjectSkill>?,
    val marketplace: MarketplaceSnapshot?,
    val adbInstalled: Boolean?,
)

private data class HubCardData(
    val title: String,
    val metric: String,
    val detail: String,
    val icon: ImageVector,
    val page: SettingsPage?,
)

/**
 * Slide-out command drawer opened from the top-left corner of every main tab.
 *
 * It holds the project/session index, the orange "+ New" action and a two-column dev hub with
 * live counts, so the Settings tab can stay a compact list and the bottom bar keeps its four
 * primary destinations.
 */
@Composable
internal fun CommandDrawer(
    open: Boolean,
    folders: List<Folder>,
    defaultSessions: List<DefaultSession>,
    uiState: SettingsUiState,
    onDismiss: () -> Unit,
    onNewProject: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpenSession: (String, String) -> Unit,
    onOpenHub: (SettingsPage) -> Unit,
    onOpenApps: () -> Unit = {},
    onOpenUniversal: () -> Unit = {},
) {
    BackHandler(enabled = open) { onDismiss() }
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    // Single-open accordion for the project list. Null means every project is collapsed.
    var expandedFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    var counts by remember { mutableStateOf(DrawerCounts()) }

    LaunchedEffect(open) {
        if (!open) {
            query = ""
            expandedFolderId = null
            return@LaunchedEffect
        }
        val load = withContext(Dispatchers.IO) {
            val rootfs = ShellPaths.rootfsDir(context)
            val catalog = uiState.catalog ?: runCatching { FreeAgentsCatalog.load(context) }.getOrNull()
            val skills = uiState.skills ?: runCatching { ProjectSkills.load(rootfs) }.getOrNull()
            val marketplace = uiState.marketplace ?: runCatching { SkillsMarketplace.load(context) }.getOrNull()
            val saved = runCatching { AdbController.load(context) }.getOrNull()
            val bridge = runCatching { AndroidTestBridge.isEnabled(context) }.getOrDefault(false)
            val crashes = runCatching { CrashReportStore.count(context) }.getOrDefault(0)
            val libDir = File(context.applicationInfo.nativeLibraryDir)
            val apps = runCatching { LinuxApps.list(context).size }.getOrDefault(0)
            val runtime = listOf(
                File(rootfs, "opt/node/.termfold-version").isFile,
                File(rootfs, "usr/bin/python3").exists(),
                File(rootfs, "usr/bin/git").exists(),
            ).count { it }
            val localStatus = com.termfold.app.llm.LocalModelStore.readStatus(context)
            val localState = when {
                localStatus.isLoaded && com.termfold.app.llm.LocalModelStore.isWiringEnabled(context) -> "Wired"
                localStatus.isLoaded -> "Loaded"
                localStatus.phase == "loading" -> "Loading"
                else -> "Offline"
            }
            DrawerLoad(
                counts = DrawerCounts(
                    models = catalog?.models?.size ?: 0,
                    agents = catalog?.agents?.size ?: 0,
                    skillsInstalled = skills?.size ?: 0,
                    skillsAvailable = marketplace?.candidates?.size ?: 0,
                    adbInstalled = saved?.installed,
                    bridge = bridge,
                    crashes = crashes,
                    sandboxLib = File(libDir, "libshellforge_sandbox.so").isFile,
                    sandboxRunning = runCatching { SandboxRuntime.activeSlot() != null }.getOrDefault(false),
                    runtimeReady = runtime,
                    apps = apps,
                    localModelsState = localState,
                ),
                catalog = catalog,
                skills = skills,
                marketplace = marketplace,
                adbInstalled = saved?.installed,
            )
        }
        load.catalog?.let { if (uiState.catalog == null) uiState.catalog = it }
        load.skills?.let { if (uiState.skills == null) uiState.skills = it }
        load.marketplace?.let { if (uiState.marketplace == null) uiState.marketplace = it }
        load.adbInstalled?.let { if (uiState.adb.installed == null) uiState.adb = uiState.adb.copy(installed = it) }
        uiState.androidBridgeEnabled = load.counts.bridge
        uiState.crashCount = load.counts.crashes
        counts = load.counts
    }

    val q = query.trim().lowercase()
    val shownFolders = remember(folders, q) {
        if (q.isEmpty()) folders else folders.mapNotNull { folder ->
            val folderMatch = folder.name.lowercase().contains(q) || folder.path.lowercase().contains(q)
            val sessions = if (folderMatch) folder.sessions else folder.sessions.filter {
                it.name.lowercase().contains(q) || it.command.lowercase().contains(q)
            }
            if (folderMatch || sessions.isNotEmpty()) folder.copy(sessions = sessions) else null
        }
    }
    val enabledDefaults = defaultSessions.count { it.enabled }
    val hubCards = listOf(
        HubCardData(
            title = stringResource(R.string.free_hub_title),
            metric = if (counts.models > 0) counts.models.toString() else "—",
            detail = "${counts.agents} agents · free models",
            icon = TermFoldIcons.Sparkle,
            page = SettingsPage.FreeHub,
        ),
        HubCardData(
            title = stringResource(R.string.local_models_title),
            metric = counts.localModelsState,
            detail = "llama.cpp · LiteRT-LM · MNN",
            icon = TermFoldIcons.Sparkle,
            page = SettingsPage.LocalModels,
        ),
        HubCardData(
            title = stringResource(R.string.skills_title),
            metric = counts.skillsInstalled.toString(),
            detail = "${counts.skillsAvailable} marketplace skills",
            icon = TermFoldIcons.Book,
            page = SettingsPage.Skills,
        ),
        HubCardData(
            title = stringResource(R.string.default_sessions_title),
            metric = "$enabledDefaults/${defaultSessions.size}",
            detail = "enabled session presets",
            icon = TermFoldIcons.Terminal,
            page = SettingsPage.DefaultSessions,
        ),
        HubCardData(
            title = "Dev Tools & MCP",
            metric = "${counts.runtimeReady}/3",
            detail = "runtime ready · MCP hub",
            icon = TermFoldIcons.Console,
            page = SettingsPage.DevTools,
        ),
        HubCardData(
            title = "Wireless ADB",
            metric = when (counts.adbInstalled) {
                true -> "Ready"
                false -> "Off"
                null -> "—"
            },
            detail = "shellforge-adb MCP",
            icon = TermFoldIcons.DevicePhone,
            page = SettingsPage.Adb,
        ),
        HubCardData(
            title = stringResource(R.string.settings_android_testing_title),
            metric = if (counts.bridge) "On" else "Off",
            detail = "${counts.crashes} crash reports",
            icon = TermFoldIcons.Shield,
            page = SettingsPage.AndroidTesting,
        ),
        HubCardData(
            title = stringResource(R.string.settings_sandbox_title),
            metric = when {
                counts.sandboxRunning -> "Running"
                counts.sandboxLib -> "Ready"
                else -> "Preview"
            },
            detail = "P0/P1 isolated slots",
            icon = TermFoldIcons.Shield,
            page = SettingsPage.Sandbox,
        ),
        HubCardData(
            title = "Linux apps",
            metric = counts.apps.toString(),
            detail = "installed desktop apps",
            icon = TermFoldIcons.Grid,
            page = null,
        ),
    ).let { cards ->
        if (q.isEmpty()) cards else cards.filter {
            it.title.lowercase().contains(q) || it.detail.lowercase().contains(q)
        }
    }

    // Only an open drawer listens for a drag: the closed state never reacts to an edge swipe,
    // and an open drawer closes when dragged left.
    Box(
        Modifier
            .fillMaxSize()
            .zIndex(8f)
            .then(if (open) Modifier.drawerCloseSwipe(onDismiss) else Modifier),
    ) {
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.56f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
        }
        AnimatedVisibility(
            visible = open,
            enter = slideInHorizontally(tween(230)) { -it },
            exit = slideOutHorizontally(tween(180)) { -it },
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            val screen = LocalConfiguration.current.screenWidthDp.dp
            val panelWidth = (screen * 0.88f).coerceAtMost(380.dp)
            Column(
                modifier = Modifier
                    .width(panelWidth)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(topEnd = 22.dp, bottomEnd = 22.dp))
                    .background(Palette.Bg)
                    .border(1.dp, Palette.BorderSoft, RoundedCornerShape(topEnd = 22.dp, bottomEnd = 22.dp))
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrandMark(size = 30.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "AKN Foundry",
                            style = MaterialTheme.typography.titleMedium,
                            color = Palette.Text,
                            maxLines = 1,
                        )
                        Text(
                            text = "Command drawer",
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                            maxLines = 1,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(TermFoldIcons.Close, "Close command drawer", tint = Palette.TextDim)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Palette.Card)
                        .clickable(onClick = onOpenUniversal)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        TermFoldIcons.Terminal,
                        null,
                        tint = Palette.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Universal Shell",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "~ \u00B7 Debian 13",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.TextFaint,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        TermFoldIcons.ChevronRight,
                        "Open Universal Shell",
                        tint = Palette.TextFaint,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(80) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text("Search projects, sessions, tools") },
                    leadingIcon = { Icon(TermFoldIcons.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(TermFoldIcons.Close, "Clear search")
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Palette.Accent,
                        unfocusedBorderColor = Palette.BorderSoft,
                        focusedContainerColor = Palette.Field,
                        unfocusedContainerColor = Palette.Field,
                        cursorColor = Palette.Accent,
                        focusedTextColor = Palette.Text,
                        unfocusedTextColor = Palette.Text,
                        focusedPlaceholderColor = Palette.TextFaint,
                        unfocusedPlaceholderColor = Palette.TextFaint,
                        focusedLeadingIconColor = Palette.TextDim,
                        unfocusedLeadingIconColor = Palette.TextFaint,
                        focusedTrailingIconColor = Palette.TextDim,
                        unfocusedTrailingIconColor = Palette.TextFaint,
                    ),
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onNewProject,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                        contentColor = Palette.OnAccent,
                    ),
                ) {
                    Text("+ New", fontWeight = FontWeight.Medium)
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DrawerSectionLabel(
                        text = if (q.isEmpty()) "Projects & sessions" else "Matching projects & sessions",
                    )
                    if (shownFolders.isEmpty()) {
                        Text(
                            text = if (q.isEmpty()) "No projects yet. Tap + New to create one." else "No projects match \"${query.trim()}\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                        )
                    }
                    shownFolders.forEach { folder ->
                        val expanded = expandedFolderId == folder.id
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.Card),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenFolder(folder.id) }
                                    .padding(start = 12.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        TermFoldIcons.Folder,
                                        null,
                                        tint = folderTint(folder.tint),
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = folder.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Palette.Text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = pluralStringResource(
                                            R.plurals.project_sessions,
                                            folder.sessions.size,
                                            folder.sessions.size,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Palette.TextFaint,
                                        fontFamily = Mono,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Palette.Field)
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(
                                            onClickLabel = if (expanded) "Collapse project" else "Expand project",
                                        ) {
                                            expandedFolderId = if (expanded) null else folder.id
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        TermFoldIcons.ChevronRight,
                                        contentDescription = if (expanded) "Collapse ${folder.name} sessions" else "Expand ${folder.name} sessions",
                                        tint = if (expanded) Palette.Accent else Palette.TextFaint,
                                        modifier = Modifier
                                            .size(17.dp)
                                            .rotate(if (expanded) 90f else 0f),
                                    )
                                }
                            }
                            if (expanded) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 220.dp),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(start = 40.dp, end = 12.dp, bottom = 8.dp),
                                    ) {
                                        folder.sessions.forEachIndexed { index, session ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .clickable { onOpenSession(folder.id, session.id) }
                                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = (index + 1).toString(),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Palette.Accent,
                                                    fontFamily = Mono,
                                                    modifier = Modifier.width(22.dp),
                                                )
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        text = session.name,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = Palette.Text,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    val sub = session.command.ifBlank {
                                                        if (session.acpAgentId.isNotBlank()) "ACP agent" else "shell"
                                                    }
                                                    Text(
                                                        text = sub,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = Palette.TextFaint,
                                                        fontFamily = Mono,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    DrawerSectionLabel(text = "Dev hub")
                    if (q.isNotEmpty() && hubCards.isEmpty()) {
                        Text(
                            text = "No hub tools match \"${query.trim()}\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                        )
                    } else {
                        hubCards.chunked(2).forEach { row ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                row.forEach { card ->
                                    DrawerHubCard(
                                        data = card,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            val page = card.page
                                            if (page == null) onOpenApps() else onOpenHub(page)
                                        },
                                    )
                                }
                                if (row.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerSectionLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
        color = Palette.TextFaint,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun DrawerHubCard(
    data: HubCardData,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .height(112.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.Card)
            .clickable(onClick = onClick)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(data.icon, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = data.title,
                style = MaterialTheme.typography.labelMedium,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = data.metric,
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Text,
            fontFamily = Mono,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = data.detail,
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Swipe left on an open drawer to close it. Only applied while the drawer is open, so the
 * closed state has no edge drag of its own; the root-tab swipe handles the left third.
 */
private fun Modifier.drawerCloseSwipe(onClose: () -> Unit): Modifier = pointerInput(onClose) {
    val minDistance = 56.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (change.isConsumed) break
            val dx = change.position.x - down.position.x
            val dy = change.position.y - down.position.y
            if (abs(dx) >= minDistance && abs(dx) > abs(dy) * 1.35f) {
                if (dx < 0f) {
                    event.changes.forEach { it.consume() }
                    onClose()
                }
                break
            }
            if (!change.pressed) break
        }
    }
}

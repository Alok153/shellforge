package com.termfold.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.BuildConfig
import com.termfold.app.R
import com.termfold.app.adb.AdbController
import com.termfold.app.crash.AndroidTestBridge
import com.termfold.app.crash.CrashReportStore
import com.termfold.app.core.CustomProviders
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.EnvVault
import com.termfold.app.core.FreeAgentsCatalog
import com.termfold.app.core.ProjectSkills
import com.termfold.app.core.SessionKind
import com.termfold.app.core.ShellState
import com.termfold.app.core.SkillsMarketplace
import com.termfold.app.shell.ShellPaths
import com.termfold.app.shell.DebianMirror
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.BottomNavSpacer
import com.termfold.app.ui.components.GroupLabel
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Motion
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings tab: a compact index of the environment, agents, data and appearance, with the three
 * largest managers on their own screens. The wider settings live here as collapsed accordions.
 */
@Composable
fun SettingsScreen(
    shellState: ShellState,
    folderCount: Int,
    sessionCount: Int,
    defaultSessions: List<DefaultSession>,
    onRepairShell: () -> Unit,
    onShowTour: () -> Unit,
    onToggleDefaultSession: (String, Boolean) -> Unit,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onUpdateDefaultSession: (String, String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit,
    onRestoreDefaultSessions: () -> Unit,
    onApplyDefaultSessions: ((Int) -> Unit) -> Unit,
    onSyncLocalPresets: (String) -> Unit = {},
    uiState: SettingsUiState,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    onMigrateShell: () -> Unit = {},
    onDataRestored: () -> Unit = {},
    onOpenDrawer: () -> Unit = {},
    onOpenCloudShell: () -> Unit = {},
) {
    val context = LocalContext.current
    val status = remember(shellState) { shellStatus(context) }
    // Restore can change the rootfs underneath every section; bumping this key makes the size,
    // skills and key cards read their files again.
    var reloadKey by remember { mutableIntStateOf(0) }
    val edge = if (wide) 30.dp else 22.dp
    val rootfs = remember { ShellPaths.rootfsDir(context) }

    // The key count is part of the collapsed accordion subtitle, so read it without expanding.
    LaunchedEffect(reloadKey) {
        uiState.envValues = withContext(Dispatchers.IO) {
            runCatching { EnvVault.load(rootfs) }.getOrDefault(emptyMap())
        }
        uiState.customProviderCount = withContext(Dispatchers.IO) {
            runCatching { CustomProviders.load(context).size }.getOrDefault(0)
        }
    }

    // The main page also shows model/agent and installed/available counts. Read the cached
    // catalogs here so those subtitles are already live before the sub-screens are ever opened.
    LaunchedEffect(Unit) {
        if (uiState.catalog == null) {
            val catalog = withContext(Dispatchers.IO) { FreeAgentsCatalog.load(context) }
            uiState.catalog = catalog
        }
        if (uiState.skills == null) {
            val skills = withContext(Dispatchers.IO) {
                runCatching { ProjectSkills.load(rootfs) }.getOrDefault(emptyList())
            }
            uiState.skills = skills
        }
        if (uiState.marketplace == null) {
            val marketplace = withContext(Dispatchers.IO) { SkillsMarketplace.load(context) }
            uiState.marketplace = marketplace
        }
        // The ADB row's subtitle is live: restore the mode and last target, and ask the guest
        // for the current device only when adb is already installed (opening Settings must not
        // download a package).
        val saved = AdbController.load(context)
        uiState.adb = uiState.adb.copy(
            mode = saved.mode,
            lastAddress = saved.lastAddress,
            installed = saved.installed,
        )
        if (saved.installed == true) {
            val snapshot = AdbController.status(context)
            uiState.adb = uiState.adb.copy(installed = snapshot.installed, devices = snapshot.devices)
        }
        // The Android Testing row's subtitle is live too; these are tiny file reads.
        uiState.androidBridgeEnabled = withContext(Dispatchers.IO) {
            runCatching { AndroidTestBridge.isEnabled(context) }.getOrDefault(false)
        }
        uiState.crashCount = withContext(Dispatchers.IO) {
            runCatching { CrashReportStore.count(context) }.getOrDefault(0)
        }
    }

    BackHandler(enabled = uiState.page != SettingsPage.Main) {
        uiState.page = SettingsPage.Main
    }

    // Free AI Hub can send the user here for a missing key. Reveal the accordion and scroll to it
    // once the main page is composed again.
    LaunchedEffect(uiState.apiKeysRevealRequest) {
        if (uiState.apiKeysRevealRequest > 0) {
            uiState.apiKeysExpanded = true
            uiState.mainScroll.animateScrollToItem(if (shellState == ShellState.READY) 7 else 6)
            uiState.apiKeysRevealRequest = 0
        }
    }

    when (uiState.page) {
        SettingsPage.Main -> Column(modifier = modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = edge - 10.dp, end = edge, top = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BareIconButton(
                    icon = TermFoldIcons.Menu,
                    contentDescription = "Open command drawer",
                    onClick = onOpenDrawer,
                )
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = Palette.Text,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = uiState.mainScroll,
                contentPadding = PaddingValues(
                    start = if (wide) 30.dp else 16.dp,
                    end = if (wide) 26.dp else 16.dp,
                    top = 14.dp,
                    bottom = 18.dp,
                ),
            ) {
                if (shellState == ShellState.READY) item {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(onClick = onShowTour)
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        com.termfold.app.ui.components.BrandMark(30.dp)
                        Text(
                            stringResource(R.string.tour_replay),
                            Modifier.weight(1f).padding(horizontal = 12.dp),
                            color = Palette.Text,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Icon(
                            TermFoldIcons.ChevronRight,
                            null,
                            tint = Palette.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                item { GroupLabel(stringResource(R.string.shell_title)) }
                item {
                    val ready = shellState == ShellState.READY && status.ready
                    SettingsNavRow(
                        icon = TermFoldIcons.Terminal,
                        title = stringResource(R.string.shell_title),
                        subtitle = "${stringResource(if (ready) R.string.shell_ready else R.string.shell_not_ready)} \u00B7 ${status.flavour} ${status.architecture}",
                    ) { uiState.page = SettingsPage.LinuxEnvironment }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    SettingsNavRow(
                        icon = TermFoldIcons.Download,
                        title = stringResource(R.string.update_title),
                        subtitle = stringResource(R.string.update_current, BuildConfig.VERSION_NAME),
                    ) { uiState.page = SettingsPage.Updates }
                }

                item { Spacer(Modifier.height(18.dp)) }
                item { GroupLabel(stringResource(R.string.settings_agents_group)) }
                item {
                    SettingsAccordion(
                        icon = TermFoldIcons.Key,
                        title = stringResource(R.string.env_title),
                        subtitle = apiKeysSubtitle(uiState.envValues, uiState.customProviderCount),
                        expanded = uiState.apiKeysExpanded,
                        onToggle = { uiState.apiKeysExpanded = !uiState.apiKeysExpanded },
                    ) {
                        EnvVaultCard(
                            reloadKey = reloadKey,
                            embedded = true,
                            onValuesChanged = { uiState.envValues = it },
                            onProviderCountChanged = { uiState.customProviderCount = it },
                        )
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    SettingsNavRow(
                        icon = TermFoldIcons.Shield,
                        title = "API Providers",
                        subtitle = "Encrypted vault · OpenAI-compatible cloud models",
                    ) { uiState.page = SettingsPage.Providers }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    SettingsNavRow(
                        icon = TermFoldIcons.Cloud,
                        title = "Cloud CLI Tools & Skills",
                        subtitle = "Colab, Kaggle, Hugging Face, Modal, cloudflared, gh · on demand",
                    ) { uiState.page = SettingsPage.CloudTools }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    SettingsNavRow(
                        icon = TermFoldIcons.Sparkle,
                        title = stringResource(R.string.local_models_title),
                        subtitle = stringResource(R.string.local_models_nav_subtitle),
                    ) { uiState.page = SettingsPage.LocalModels }
                }
                item { Spacer(Modifier.height(8.dp)) }
                item {
                    SettingsNavRow(
                        icon = TermFoldIcons.Console,
                        title = "Dev Tools & MCP",
                        subtitle = "Runtime, Debian mirror and agent MCP servers",
                    ) { uiState.page = SettingsPage.DevTools }
                }

                item { Spacer(Modifier.height(18.dp)) }
                item { GroupLabel(stringResource(R.string.settings_data_group)) }
                item {
                    SettingsAccordion(
                        icon = TermFoldIcons.Archive,
                        title = stringResource(R.string.backup_title),
                        subtitle = stringResource(R.string.settings_backup_subtitle),
                        expanded = uiState.backupExpanded,
                        onToggle = { uiState.backupExpanded = !uiState.backupExpanded },
                    ) {
                        BackupCard(
                            embedded = true,
                            onRestored = {
                                reloadKey++
                                onDataRestored()
                            },
                        )
                    }
                }

                item { Spacer(Modifier.height(18.dp)) }
                item { GroupLabel(stringResource(R.string.settings_terminal)) }
                item { ThemePicker() }
                item { ArabicPreference() }

                item { Spacer(Modifier.height(18.dp)) }
                item { GroupLabel(stringResource(R.string.settings_background)) }
                item { BackgroundCard() }

                item { Spacer(Modifier.height(18.dp)) }
                item { GroupLabel(stringResource(R.string.about_title)) }

                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Palette.Card)
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                    ) {
                        InfoLine(
                            label = stringResource(R.string.folders_title),
                            value = "$folderCount",
                        )
                        HairlineDivider()
                        InfoLine(
                            label = stringResource(R.string.sessions_header),
                            value = "$sessionCount",
                        )
                        HairlineDivider()
                        InfoLine(
                            label = stringResource(R.string.version_label),
                            value = BuildConfig.VERSION_NAME,
                            mono = true,
                        )
                    }
                }

                item { Spacer(Modifier.height(12.dp)) }

                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Palette.Card)
                            .padding(18.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.about_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextDim,
                        )
                    }
                }

                item { BottomNavSpacer() }
            }
        }

        SettingsPage.DefaultSessions -> SettingsSubScreen(
            title = stringResource(R.string.default_sessions_title),
            onBack = { uiState.page = SettingsPage.Main },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = uiState.defaultSessionsScroll,
                contentPadding = PaddingValues(
                    start = if (wide) 30.dp else 16.dp,
                    end = if (wide) 26.dp else 16.dp,
                    top = 4.dp,
                    bottom = 24.dp,
                ),
            ) {
                item {
                    DefaultSessionsCard(
                        defaults = defaultSessions,
                        onToggle = onToggleDefaultSession,
                        onAdd = onAddDefaultSession,
                        onUpdate = onUpdateDefaultSession,
                        onDelete = onDeleteDefaultSession,
                        onRestore = onRestoreDefaultSessions,
                        onApply = onApplyDefaultSessions,
                    )
                }
            }
        }

        SettingsPage.FreeHub -> FreeAgentsHubScreen(
            defaults = defaultSessions,
            onAddDefaultSession = onAddDefaultSession,
            onDeleteDefaultSession = onDeleteDefaultSession,
            uiState = uiState,
            onBack = { uiState.page = SettingsPage.Main },
            onOpenApiKeys = {
                uiState.page = SettingsPage.Main
                uiState.apiKeysExpanded = true
                uiState.apiKeysRevealRequest += 1
            },
            onOpenLocalModels = { uiState.page = SettingsPage.LocalModels },
            wide = wide,
        )

        SettingsPage.LocalModels -> LocalModelsScreen(
            defaults = defaultSessions,
            onAddDefaultSession = onAddDefaultSession,
            onDeleteDefaultSession = onDeleteDefaultSession,
            onSyncLocalPresets = onSyncLocalPresets,
            uiState = uiState,
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.Skills -> ProjectSkillsScreen(
            reloadKey = reloadKey,
            uiState = uiState,
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.Adb -> AdbScreen(
            uiState = uiState,
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.AndroidTesting -> AndroidTestingScreen(
            uiState = uiState,
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.Sandbox -> SandboxScreen(
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.LinuxEnvironment -> SettingsSubScreen(
            title = stringResource(R.string.shell_title),
            onBack = { uiState.page = SettingsPage.Main },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = if (wide) 30.dp else 16.dp,
                        end = if (wide) 26.dp else 16.dp,
                        top = 4.dp,
                        bottom = 24.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShellCard(
                    status = status,
                    shellState = shellState,
                    onRepairShell = onRepairShell,
                    onMigrateShell = onMigrateShell,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.Card)
                        .padding(horizontal = 16.dp, vertical = 3.dp),
                ) {
                    StorageAccordion(
                        reloadKey = reloadKey,
                        expanded = uiState.storageExpanded,
                        onExpandedChange = { uiState.storageExpanded = it },
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.Card)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    MirrorPreference()
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.Card)
                        .padding(horizontal = 16.dp),
                ) {
                    com.termfold.app.linux.RepairPreference()
                }
            }
        }

        SettingsPage.Updates -> SettingsSubScreen(
            title = stringResource(R.string.update_title),
            onBack = { uiState.page = SettingsPage.Main },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = if (wide) 30.dp else 16.dp,
                        end = if (wide) 26.dp else 16.dp,
                        top = 4.dp,
                        bottom = 24.dp,
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.Card)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    UpdatesCard(embedded = true)
                }
            }
        }

        SettingsPage.DevTools -> DevToolsScreen(
            shellReady = shellState == ShellState.READY,
            onBack = { uiState.page = SettingsPage.Main },
            onOpenAdb = { uiState.page = SettingsPage.Adb },
            onOpenAndroidTesting = { uiState.page = SettingsPage.AndroidTesting },
            onOpenSandbox = { uiState.page = SettingsPage.Sandbox },
            wide = wide,
        )

        SettingsPage.Providers -> ProvidersScreen(
            onBack = { uiState.page = SettingsPage.Main },
            wide = wide,
        )

        SettingsPage.CloudTools -> CloudCliToolsScreen(
            shellState = shellState,
            onBack = { uiState.page = SettingsPage.Main },
            onOpenShell = onOpenCloudShell,
            wide = wide,
        )
    }
}

@Composable
private fun apiKeysSubtitle(values: Map<String, String>?, customCount: Int = 0): String {
    if (values == null) return stringResource(R.string.settings_status_loading)
    val set = EnvVault.known.count { values[it.key].orEmpty().isNotBlank() }
    return when {
        set == 0 && customCount == 0 -> stringResource(R.string.settings_api_keys_none)
        customCount > 0 -> stringResource(
            R.string.settings_api_keys_subtitle_custom,
            set,
            EnvVault.known.size,
            customCount,
        )
        else -> stringResource(R.string.settings_api_keys_subtitle, set, EnvVault.known.size)
    }
}

/** Shared top bar for the settings sub-screens. Parent insets already keep it below the status bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSubScreen(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = {
                BareIconButton(
                    icon = TermFoldIcons.Back,
                    contentDescription = stringResource(R.string.cd_back),
                    onClick = onBack,
                )
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Palette.Bg),
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        content()
    }
}

/** A compact, single-row doorway into a dedicated settings screen. */
@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            TermFoldIcons.ChevronRight,
            contentDescription = null,
            tint = Palette.TextFaint,
            modifier = Modifier.size(18.dp),
        )
    }
}

/** A collapsed-by-default inline section with a rotating v/^ chevron and a live subtitle. */
@Composable
private fun SettingsAccordion(
    icon: ImageVector,
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val rotation by animateFloatAsState(
                targetValue = if (expanded) 180f else 0f,
                animationSpec = Motion.quick(),
                label = "settingsAccordionChevron",
            )
            Icon(
                TermFoldIcons.ChevronDown,
                contentDescription = null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(18.dp).rotate(rotation),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
            exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                content()
            }
        }
    }
}

/**
 * The bubble and the "work finished" notifications. Android keeps the final say over both, so
 * each switch also shows when the system is blocking it, with a shortcut to the setting.
 */
@Composable
private fun BackgroundCard() {
    val context = LocalContext.current
    val notifier = com.termfold.app.notify.Notifier
    var bubbles by remember { androidx.compose.runtime.mutableStateOf(notifier.bubblesEnabled(context)) }
    var notify by remember { androidx.compose.runtime.mutableStateOf(notifier.notificationsEnabled(context)) }
    // Re-read what Android allows whenever the user comes back from its settings.
    var bubblesAllowed by remember { androidx.compose.runtime.mutableStateOf(notifier.bubblesAllowed(context)) }
    var canNotify by remember { androidx.compose.runtime.mutableStateOf(notifier.canNotify(context)) }
    var unrestricted by remember { androidx.compose.runtime.mutableStateOf(ignoresBatteryLimits(context)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                bubblesAllowed = notifier.bubblesAllowed(context)
                canNotify = notifier.canNotify(context)
                unrestricted = ignoresBatteryLimits(context)
            }
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    val bubblesSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 18.dp, vertical = 8.dp),
    ) {
        if (bubblesSupported) {
            SwitchRow(
                title = stringResource(R.string.settings_bubble),
                body = stringResource(R.string.settings_bubble_desc),
                checked = bubbles,
                onChange = { bubbles = it; notifier.setBubblesEnabled(context, it) },
                warning = if (bubbles && (!bubblesAllowed || !canNotify)) stringResource(R.string.settings_bubble_blocked) else null,
                actionLabel = stringResource(R.string.settings_bubble_allow),
                onAction = {
                    runCatching {
                        context.startActivity(
                            if (!canNotify) notificationSettings(context) else notifier.bubbleSettingsIntent(context),
                        )
                    }
                },
            )
            HairlineDivider()
        }
        SwitchRow(
            title = stringResource(R.string.settings_notify),
            body = stringResource(R.string.settings_notify_desc),
            checked = notify,
            onChange = { notify = it; notifier.setNotificationsEnabled(context, it) },
            warning = if (notify && !canNotify) stringResource(R.string.settings_notify_blocked) else null,
            actionLabel = stringResource(R.string.settings_notify_allow),
            onAction = { runCatching { context.startActivity(notificationSettings(context)) } },
        )
        HairlineDivider()
        // Android owns this switch: the row shows its state and opens the system's own dialog.
        SwitchRow(
            title = stringResource(R.string.settings_battery),
            body = stringResource(R.string.settings_battery_desc),
            checked = unrestricted,
            onChange = { runCatching { context.startActivity(batteryIntent(context, it)) } },
            warning = if (!unrestricted) stringResource(R.string.settings_battery_off) else null,
            actionLabel = stringResource(R.string.settings_battery_allow),
            onAction = { runCatching { context.startActivity(batteryIntent(context, true)) } },
        )
    }
}

private fun ignoresBatteryLimits(context: android.content.Context): Boolean {
    val power = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
    return power?.isIgnoringBatteryOptimizations(context.packageName) == true
}

/** Asking for the exemption shows a one-tap system dialog; taking it back needs the list screen. */
@android.annotation.SuppressLint("BatteryLife")
private fun batteryIntent(context: android.content.Context, exempt: Boolean) =
    if (exempt) {
        android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(android.net.Uri.parse("package:" + context.packageName))
    } else {
        android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)

private fun notificationSettings(context: android.content.Context) =
    android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)

@Composable
private fun SwitchRow(
    title: String,
    body: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    warning: String?,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.Text)
                Spacer(Modifier.height(2.dp))
                Text(body, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
            }
            Spacer(Modifier.size(12.dp))
            androidx.compose.material3.Switch(
                checked = checked,
                onCheckedChange = onChange,
                colors = androidx.compose.material3.SwitchDefaults.colors(
                    checkedThumbColor = androidx.compose.ui.graphics.Color.White,
                    checkedTrackColor = Palette.Accent,
                    checkedBorderColor = Palette.Accent,
                    uncheckedThumbColor = Palette.TextDim,
                    uncheckedTrackColor = Palette.Bg,
                    uncheckedBorderColor = Palette.Border,
                ),
            )
        }
        if (warning != null) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Yellow,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.size(10.dp))
                Text(
                    actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.Accent.copy(alpha = 0.22f))
                        .clickable(onClick = onAction)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/** Terminal colour schemes, each shown as a small live preview of a shell. */
@Composable
internal fun ThemePicker() {
    val context = LocalContext.current
    val current by com.termfold.app.shell.ShellTheme.current
    androidx.compose.foundation.lazy.LazyRow(
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        items(com.termfold.app.shell.ShellTheme.THEMES.size) { i ->
            val theme = com.termfold.app.shell.ShellTheme.THEMES[i]
            ThemeSwatch(theme, selected = theme.id == current.id) {
                com.termfold.app.shell.ShellTheme.select(context, theme)
            }
        }
    }
}

@Composable
private fun ThemeSwatch(theme: com.termfold.app.shell.ShellTheme.Theme, selected: Boolean, onClick: () -> Unit) {
    val bg = androidx.compose.ui.graphics.Color(theme.background)
    fun ansi(i: Int) = androidx.compose.ui.graphics.Color(theme.ansi[i])
    val fg = androidx.compose.ui.graphics.Color(theme.foreground)
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp)
    Column(
        modifier = Modifier
            .width(176.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) Palette.Accent else Palette.BorderSoft,
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick)
            .padding(8.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(2))) { append("~/app") }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = fg)) { append(" $ ls") }
                },
                style = mono,
            )
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(4))) { append("src ") }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(6))) { append("docs ") }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = fg)) { append("main.py") }
                },
                style = mono,
            )
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(1))) { append("error ") }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(3))) { append("warn ") }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = ansi(5))) { append("ok") }
                },
                style = mono,
            )
        }
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(theme.name, style = MaterialTheme.typography.labelLarge, color = Palette.Text, modifier = Modifier.weight(1f))
            if (selected) {
                Icon(
                    com.termfold.app.ui.theme.TermFoldIcons.Check, null,
                    tint = Palette.Accent, modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** A compact summary of the bundled Linux environment. */
@Composable
private fun ShellCard(
    status: ShellStatus,
    shellState: ShellState,
    onRepairShell: () -> Unit,
    onMigrateShell: () -> Unit,
) {
    val ready = shellState == ShellState.READY && status.ready
    val unsupported = shellState == ShellState.UNSUPPORTED || !status.supported

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                TermFoldIcons.Terminal,
                null,
                tint = when {
                    unsupported -> Palette.Pink
                    ready -> Palette.Green
                    else -> Palette.Yellow
                },
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(if (ready) R.string.shell_ready else R.string.shell_not_ready),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
                Text(
                    text = "${status.flavour} · ${status.architecture}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (unsupported) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.shell_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Pink,
            )
        }

        if (!unsupported && !ready) {
            Spacer(Modifier.height(12.dp))
            ActionRow(
                items = listOf(stringResource(R.string.action_repair) to onRepairShell)
            )
        }

        if (ready && status.legacyUbuntu) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.shell_migrate_body),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextDim,
            )
            Spacer(Modifier.height(10.dp))
            ActionRow(
                items = listOf(stringResource(R.string.shell_migrate_action) to onMigrateShell)
            )
        }
    }
}

/** Arabic shaping in the terminal, drawn with Android's own Arabic font. */
@Composable
private fun ArabicPreference() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("terminal", android.content.Context.MODE_PRIVATE) }
    var arabic by remember { mutableStateOf(prefs.getBoolean("arabic", false)) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.arabic_text), Modifier.weight(1f), color = Palette.Text)
        androidx.compose.material3.Switch(checked = arabic, onCheckedChange = {
            arabic = it
            prefs.edit().putBoolean("arabic", it).apply()
            com.termfold.app.shell.TerminalHost.recolor()
        })
    }
}

/** The Debian archive the environment installs packages from. */
@Composable
private fun MirrorPreference() {
    val context = LocalContext.current
    var mirror by remember { mutableStateOf(DebianMirror.current(context)) }
    var status by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth()) {
        androidx.compose.material3.OutlinedTextField(
            value = mirror,
            onValueChange = { mirror = it; status = null },
            label = { Text(stringResource(R.string.debian_mirror)) },
            enabled = !saving,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        status?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodySmall,
                color = if (status == R.string.mirror_failed) Palette.Pink else Palette.TextDim,
            )
        }
        Row {
            androidx.compose.material3.TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { DebianMirror.save(context, mirror) }.isSuccess
                    }
                    if (ok) mirror = DebianMirror.current(context)
                    status = if (ok) R.string.mirror_saved else R.string.mirror_failed
                    saving = false
                }
            }) { Text(stringResource(R.string.mirror_save)) }
            androidx.compose.material3.TextButton(enabled = !saving, onClick = {
                mirror = DebianMirror.DEFAULT
                status = null
            }) { Text(stringResource(R.string.mirror_default)) }
        }
    }
}

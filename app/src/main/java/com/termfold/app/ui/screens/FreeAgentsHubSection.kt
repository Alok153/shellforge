package com.termfold.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.core.CatalogSnapshot
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.EnvVault
import com.termfold.app.core.FreeAgent
import com.termfold.app.core.FreeAgentsCatalog
import com.termfold.app.core.FreeModel
import com.termfold.app.core.NvidiaWiring
import com.termfold.app.core.SessionKind
import com.termfold.app.core.providerDisplayName
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Motion
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > Free AI Hub: live discovery, not a hand-maintained list.
 *
 * Free models come from OpenRouter's pricing API and public tracker READMEs; CLI agents come from
 * GitHub repository search and the npm registry. A twelve-hour cache keeps the screen usable
 * offline, and only the seven known agents ship with the app as a fallback.
 */
@Composable
fun FreeAgentsHubScreen(
    defaults: List<DefaultSession>,
    onAddDefaultSession: (String, String, SessionKind, String) -> Unit,
    onDeleteDefaultSession: (String) -> Unit = {},
    uiState: SettingsUiState,
    onBack: () -> Unit,
    onOpenApiKeys: () -> Unit = {},
    onOpenLocalModels: (() -> Unit)? = null,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var missingKey by remember { mutableStateOf<MissingKey?>(null) }

    fun rescanInstalled(value: CatalogSnapshot) {
        scope.launch {
            uiState.installedAgents = withContext(Dispatchers.IO) {
                value.agents
                    .filter { agent -> runCatching { FreeAgentsCatalog.installed(context, agent) }.getOrDefault(false) }
                    .map { it.id }
                    .toSet()
            }
        }
    }

    fun adopt(value: CatalogSnapshot) {
        uiState.catalog = value
        rescanInstalled(value)
    }

    LaunchedEffect(Unit) {
        if (uiState.catalog == null) {
            uiState.catalog = withContext(Dispatchers.IO) { FreeAgentsCatalog.load(context) }
        }
        uiState.catalog?.let { rescanInstalled(it) }
        // Automatic discovery: a stale cache is refreshed in the background, while the cached
        // rows stay on screen. A failure leaves the old data and shows one quiet line.
        if (FreeAgentsCatalog.isStale(context)) {
            busy = true
            FreeAgentsCatalog.autoRefresh(context)
                ?.onSuccess { adopt(it) }
                ?.onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }

    fun refresh() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            FreeAgentsCatalog.refresh(context)
                .onSuccess { adopt(it) }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }

    fun useModel(model: FreeModel, tool: String) {
        val rootfs = ShellPaths.rootfsDir(context)
        val keyConfigured = uiState.envValues.orEmpty()[model.requiredKey].orEmpty().isNotBlank() ||
            runCatching { EnvVault.load(rootfs)[model.requiredKey] }.getOrNull().orEmpty().isNotBlank()
        if (!keyConfigured) {
            // Do not add a broken preset: explain the missing key and give a direct route to it.
            missingKey = MissingKey(model, tool)
            return
        }
        if (model.isNvidia) {
            // Only the isolated NVIDIA configs are written; the user's OpenCode/Pi setup is untouched.
            runCatching { NvidiaWiring.ensure(rootfs, uiState.catalog?.models.orEmpty()) }
                .onFailure {
                    error = it.message ?: it.javaClass.simpleName
                    return
                }
        }
        val install = when (tool) {
            "OpenCode" -> "npm install -g opencode-ai"
            else -> "npm install -g --ignore-scripts @earendil-works/pi-coding-agent"
        }
        onAddDefaultSession("$tool · ${model.shortName}", modelCommand(model, tool), SessionKind.SHELL, install)
    }

    val catalog = uiState.catalog
    val models = catalog?.models.orEmpty()
    val agents = catalog?.agents.orEmpty()
    val openRouterCount = models.count { !it.isNvidia }
    val nvidiaCount = models.count { it.isNvidia }
    val visibleModels = when (uiState.freeHubModelSource) {
        1 -> models.filter { it.isNvidia }
        else -> models.filter { !it.isNvidia }
    }
    val providers = remember(visibleModels) { groupModelsByProvider(visibleModels) }

    SettingsSubScreen(title = stringResource(R.string.free_hub_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = uiState.freeHubScroll,
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 24.dp,
            ),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.Card)
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                ) {
                    Text(
                        text = stringResource(R.string.free_hub_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(7.dp))
                    Text(
                        text = when {
                            catalog == null -> stringResource(R.string.free_hub_offline)
                            catalog.live -> stringResource(R.string.free_hub_live, formatTime(catalog.updatedAt))
                            else -> stringResource(R.string.free_hub_offline)
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.TextFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    ActionRow(
                        items = if (uiState.freeHubHelpDismissed) {
                            listOf(
                                stringResource(R.string.free_hub_refresh) to { refresh() },
                                stringResource(R.string.free_hub_rescan) to {
                                    uiState.catalog?.let(::rescanInstalled)
                                },
                                stringResource(R.string.free_hub_how_show) to {
                                    uiState.freeHubHelpDismissed = false
                                },
                            )
                        } else {
                            listOf(
                                stringResource(R.string.free_hub_refresh) to { refresh() },
                                stringResource(R.string.free_hub_rescan) to {
                                    uiState.catalog?.let(::rescanInstalled)
                                },
                            )
                        },
                    )
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                Modifier.size(13.dp),
                                strokeWidth = 2.dp,
                                color = Palette.Accent,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.free_hub_refreshing),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                    }
                    error?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.free_hub_error, it),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Pink,
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(10.dp)) }
            item {
                LocalModelWiringCard(
                    defaults = defaults,
                    onAddDefaultSession = onAddDefaultSession,
                    onDeleteDefaultSession = onDeleteDefaultSession,
                    onOpenLocalModels = onOpenLocalModels,
                )
            }
            item { Spacer(Modifier.height(10.dp)) }
            if (!uiState.freeHubHelpDismissed) {
                item {
                    HowToUseCard(onDismiss = { uiState.freeHubHelpDismissed = true })
                }
                item { Spacer(Modifier.height(10.dp)) }
            }
            item {
                HubTabs(
                    selected = uiState.freeHubTab,
                    modelCount = models.size,
                    agentCount = agents.size,
                    onSelect = { uiState.freeHubTab = it },
                )
            }
            item { Spacer(Modifier.height(8.dp)) }

            if (uiState.freeHubTab == 0) {
                item {
                    ModelSourceTabs(
                        selected = uiState.freeHubModelSource,
                        openRouterCount = openRouterCount,
                        nvidiaCount = nvidiaCount,
                        onSelect = { uiState.freeHubModelSource = it },
                    )
                }
                item { Spacer(Modifier.height(8.dp)) }
                if (uiState.freeHubModelSource == 1) {
                    val nvidiaKey = uiState.envValues.orEmpty()["NVIDIA_API_KEY"].orEmpty().isNotBlank()
                    if (!nvidiaKey) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(Palette.AccentSoft)
                                    .clickable(onClick = onOpenApiKeys)
                                    .padding(horizontal = 13.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    TermFoldIcons.Key,
                                    null,
                                    tint = Palette.Accent,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.free_hub_nvidia_key_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Text,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = stringResource(R.string.free_hub_open_keys),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Palette.Accent,
                                )
                            }
                        }
                    }
                }
                if (visibleModels.isEmpty()) {
                    item { EmptyLine(stringResource(R.string.free_hub_models_empty)) }
                } else {
                    items(providers, key = { "provider:${it.key}" }) { group ->
                        val expanded = group.key in uiState.expandedProviders
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Palette.Card),
                        ) {
                            ProviderHeader(
                                group = group,
                                expanded = expanded,
                                onToggle = {
                                    uiState.expandedProviders = if (expanded) {
                                        uiState.expandedProviders - group.key
                                    } else {
                                        uiState.expandedProviders + group.key
                                    }
                                },
                            )
                            AnimatedVisibility(
                                visible = expanded,
                                enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
                                exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
                            ) {
                                Column(
                                    Modifier.padding(start = 14.dp, end = 14.dp, bottom = 6.dp),
                                ) {
                                    group.models.forEachIndexed { rowIndex, model ->
                                        if (rowIndex > 0) HairlineDivider()
                                        ModelRow(
                                            model = model,
                                            addedOpenCode = defaults.any {
                                                it.command == modelCommand(model, "OpenCode")
                                            },
                                            addedPi = defaults.any {
                                                it.command == modelCommand(model, "Pi")
                                            },
                                            onCopy = { copy(context, model.id) },
                                            onUseOpenCode = { useModel(model, "OpenCode") },
                                            onUsePi = { useModel(model, "Pi") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (agents.isEmpty()) {
                    item { EmptyLine(stringResource(R.string.free_hub_empty)) }
                } else {
                    items(agents, key = { "agent:${it.id}" }) { agent ->
                        val added = agent.id in uiState.addedAgentIds ||
                            defaults.any {
                                it.name.equals(agent.name, ignoreCase = true) ||
                                    (it.command.isNotBlank() && it.command == agent.command)
                            }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Palette.Card),
                        ) {
                            AgentCard(
                                agent = agent,
                                installed = agent.id in uiState.installedAgents,
                                added = added,
                                expanded = agent.id in uiState.expandedAgentIds,
                                onToggle = {
                                    uiState.expandedAgentIds = if (agent.id in uiState.expandedAgentIds) {
                                        uiState.expandedAgentIds - agent.id
                                    } else {
                                        uiState.expandedAgentIds + agent.id
                                    }
                                },
                                onAdd = {
                                    onAddDefaultSession(
                                        agent.name,
                                        agent.command,
                                        SessionKind.SHELL,
                                        agent.installCommand,
                                    )
                                    uiState.addedAgentIds = uiState.addedAgentIds + agent.id
                                },
                                onDocs = agent.docsUrl.takeIf { it.isNotBlank() }?.let { url ->
                                    { runCatching { uriHandler.openUri(url) } }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    missingKey?.let { missing ->
        MissingKeyDialog(
            missing = missing,
            onDismiss = { missingKey = null },
            onOpenSettings = {
                missingKey = null
                onOpenApiKeys()
            },
        )
    }
}

/**
 * The exact shell line a preset runs. NVIDIA NIM needs a private config because the standard
 * OpenCode/Pi setup knows only its own providers; OpenRouter needs nothing beyond the key that
 * both tools already read from the environment.
 */
internal fun modelCommand(model: FreeModel, tool: String): String {
    val binary = if (tool == "OpenCode") "opencode" else "pi"
    return if (model.isNvidia) {
        val env = if (tool == "OpenCode") {
            "OPENCODE_CONFIG=${NvidiaWiring.OPENCODE_CONFIG}"
        } else {
            "PI_CODING_AGENT_DIR=${NvidiaWiring.PI_DIR}"
        }
        "$env $binary --model nvidia/${model.id}"
    } else {
        "$binary --model openrouter/${model.id}"
    }
}

private data class MissingKey(val model: FreeModel, val tool: String)

@Composable
private fun MissingKeyDialog(
    missing: MissingKey,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = stringResource(R.string.free_hub_missing_key_title),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Text(
                text = stringResource(
                    R.string.free_hub_missing_key_body,
                    missing.tool,
                    missing.model.requiredKey,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.TextDim,
            )
        },
        confirmButton = {
            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.free_hub_missing_key_open), color = Palette.Accent)
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = { runCatching { uriHandler.openUri(missing.model.keyUrl) } },
                ) {
                    Text(stringResource(R.string.free_hub_missing_key_get), color = Palette.TextDim)
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.free_hub_missing_key_later), color = Palette.TextDim)
                }
            }
        },
    )
}

@Composable
private fun HowToUseCard(onDismiss: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.AccentSoft)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(TermFoldIcons.Sparkle, null, tint = Palette.Accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.free_hub_how_title),
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.Text,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.free_hub_how_dismiss),
                style = MaterialTheme.typography.labelLarge,
                color = Palette.Accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        listOf(
            R.string.free_hub_how_step_key,
            R.string.free_hub_how_step_tap,
            R.string.free_hub_how_step_run,
        ).forEachIndexed { index, step ->
            Row(Modifier.padding(top = 4.dp)) {
                Text(
                    text = "${index + 1}.",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    color = Palette.Accent,
                    modifier = Modifier.width(18.dp),
                )
                Text(
                    text = stringResource(step),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextDim,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ModelSourceTabs(
    selected: Int,
    openRouterCount: Int,
    nvidiaCount: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Palette.Field)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SourceTab(
            label = stringResource(R.string.free_hub_source_openrouter),
            count = openRouterCount,
            selected = selected == 0,
            modifier = Modifier.weight(1f),
        ) { onSelect(0) }
        SourceTab(
            label = stringResource(R.string.free_hub_source_nvidia),
            count = nvidiaCount,
            selected = selected == 1,
            modifier = Modifier.weight(1f),
        ) { onSelect(1) }
    }
}

@Composable
private fun SourceTab(
    label: String,
    count: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Palette.Card else Color.Transparent)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) Palette.Text else Palette.TextDim,
            maxLines = 1,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
            color = if (selected) Palette.Accent else Palette.TextFaint,
        )
    }
}

@Composable
private fun HubTabs(
    selected: Int,
    modelCount: Int,
    agentCount: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(Palette.Field)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        HubTab(
            label = stringResource(R.string.free_hub_tab_models),
            count = modelCount,
            selected = selected == 0,
            modifier = Modifier.weight(1f),
        ) { onSelect(0) }
        HubTab(
            label = stringResource(R.string.free_hub_tab_agents),
            count = agentCount,
            selected = selected == 1,
            modifier = Modifier.weight(1f),
        ) { onSelect(1) }
    }
}

@Composable
private fun HubTab(
    label: String,
    count: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Palette.Card else Color.Transparent)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Palette.Text else Palette.TextDim,
            maxLines = 1,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
            color = if (selected) Palette.Accent else Palette.TextFaint,
        )
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = Palette.TextFaint,
        modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
    )
}

private data class ProviderGroup(
    val key: String,
    val provider: String,
    val models: List<FreeModel>,
    val maxContext: Int,
)

private fun groupModelsByProvider(models: List<FreeModel>): List<ProviderGroup> =
    models.groupBy { model ->
        model.provider.trim().ifBlank { model.id.substringBefore('/').trim() }.ifBlank { "other" }
    }.map { (provider, group) ->
        ProviderGroup(
            key = provider.lowercase(Locale.US),
            provider = provider,
            models = group.sortedWith(compareByDescending<FreeModel> { it.contextLength }.thenBy { it.shortName }),
            maxContext = group.maxOfOrNull { it.contextLength } ?: 0,
        )
    }.sortedWith(
        compareByDescending<ProviderGroup> { it.models.size }
            .thenBy { providerDisplayName(it.provider).lowercase(Locale.US) },
    )

@Composable
private fun ProviderHeader(
    group: ProviderGroup,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = providerDisplayName(group.provider),
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.free_hub_provider_models, group.models.size),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                color = Palette.TextFaint,
                maxLines = 1,
            )
        }
        if (group.maxContext > 0) {
            Text(
                text = contextLabel(group.maxContext),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                color = Palette.Green,
            )
        }
        Spacer(Modifier.width(6.dp))
        val rotation by animateFloatAsState(
            targetValue = if (expanded) 180f else 0f,
            animationSpec = Motion.quick(),
            label = "providerChevron",
        )
        Icon(
            TermFoldIcons.ChevronDown,
            contentDescription = null,
            tint = Palette.TextFaint,
            modifier = Modifier.size(16.dp).rotate(rotation),
        )
    }
}

@Composable
private fun ModelRow(
    model: FreeModel,
    addedOpenCode: Boolean,
    addedPi: Boolean,
    onCopy: () -> Unit,
    onUseOpenCode: () -> Unit,
    onUsePi: () -> Unit,
) {
    var copied by remember(model.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = model.shortName,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (model.contextLength > 0) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = contextLabel(model.contextLength),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.Green,
                )
            }
        }
        Spacer(Modifier.height(1.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = model.id,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                color = Palette.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            BareIconButton(
                icon = if (copied) TermFoldIcons.Check else TermFoldIcons.Copy,
                contentDescription = stringResource(R.string.free_hub_copy_id),
                onClick = {
                    onCopy()
                    copied = true
                },
                tint = if (copied) Palette.Green else Palette.TextDim,
                size = 28,
            )
            MiniAction(
                label = "OC",
                enabled = !addedOpenCode,
                description = stringResource(R.string.free_hub_use_opencode, model.shortName),
                onClick = onUseOpenCode,
            )
            MiniAction(
                label = "Pi",
                enabled = !addedPi,
                description = stringResource(R.string.free_hub_use_pi, model.shortName),
                onClick = onUsePi,
            )
        }
        val extras = model.outputModalities.filterNot { it.equals("text", ignoreCase = true) }
        if (extras.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                extras.take(3).forEach { TagChip(it) }
            }
        }
    }
}

@Composable
private fun MiniAction(
    label: String,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .padding(start = 3.dp)
            .height(26.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (enabled) Palette.AccentSoft else Palette.Field)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 10.sp),
            color = if (enabled) Palette.Accent else Palette.TextFaint,
            maxLines = 1,
            modifier = Modifier.semantics { contentDescription = description },
        )
    }
}

/**
 * One CLI agent. Collapsed it is a single compact row with its command, install state and tags;
 * tapping it reveals the description, free-tier note, sign-in note and docs link.
 */
@Composable
private fun AgentCard(
    agent: FreeAgent,
    installed: Boolean,
    added: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onAdd: () -> Unit,
    onDocs: (() -> Unit)?,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = Motion.quick(),
        label = "agentChevron",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = agent.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (installed) {
                        Spacer(Modifier.width(8.dp))
                        InstalledBadge()
                    }
                }
                Spacer(Modifier.height(1.dp))
                Text(
                    text = "$ ${agent.command}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            MiniAction(
                label = stringResource(if (added) R.string.free_hub_added else R.string.free_hub_add_short),
                enabled = !added,
                description = stringResource(R.string.free_hub_add),
                onClick = onAdd,
            )
            Spacer(Modifier.width(5.dp))
            Icon(
                TermFoldIcons.ChevronDown,
                contentDescription = null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(16.dp).rotate(rotation),
            )
        }
        if (agent.tags.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                agent.tags.take(3).forEach { tag -> TagChip(tag) }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
            exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
        ) {
            Column {
                if (agent.summary.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = agent.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                }
                if (agent.freeModels.isNotBlank()) {
                    Spacer(Modifier.height(7.dp))
                    LabelledLine(stringResource(R.string.free_hub_free), agent.freeModels, Palette.Green)
                }
                if (agent.login.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    LabelledLine(stringResource(R.string.free_hub_login), agent.login, Palette.TextDim)
                }
                if (onDocs != null) {
                    Spacer(Modifier.height(9.dp))
                    PillButton(
                        label = stringResource(R.string.free_hub_docs),
                        icon = TermFoldIcons.Book,
                        enabled = true,
                        onClick = onDocs,
                    )
                }
                if (agent.stars > 0 || agent.updated.isNotBlank()) {
                    Spacer(Modifier.height(7.dp))
                    Text(
                        text = buildString {
                            if (agent.stars > 0) append("★ ${starsLabel(agent.stars)}")
                            if (agent.updated.isNotBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append(agent.updated)
                            }
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.TextFaint,
                    )
                }
            }
        }
    }
}

@Composable
private fun InstalledBadge() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            TermFoldIcons.CheckCircle,
            null,
            tint = Palette.Green,
            modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = stringResource(R.string.free_hub_installed),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = Palette.Green,
            maxLines = 1,
        )
    }
}

@Composable
private fun LabelledLine(label: String, value: String, colour: Color) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
            color = Palette.TextFaint,
            modifier = Modifier.width(72.dp).padding(top = 2.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = colour,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TagChip(tag: String) {
    val colour = when (tag) {
        "Free Tier" -> Palette.Green
        "No Card" -> Palette.Blue
        "Open Source" -> Palette.Purple
        "BYOK / Local" -> Palette.Yellow
        "Popular" -> Palette.Accent
        else -> Palette.TextDim
    }
    Text(
        text = tag,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
        color = colour,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(colour.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@Composable
private fun PillButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) Palette.AccentSoft else Palette.Field)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            null,
            tint = if (enabled) Palette.Accent else Palette.TextFaint,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp),
            color = if (enabled) Palette.Accent else Palette.TextFaint,
            maxLines = 1,
        )
    }
}

private fun copy(context: Context, text: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Model ID", text))
    }
}

private fun contextLabel(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format(Locale.US, "%.1fM ctx", tokens / 1_000_000f)
    tokens >= 1_000 -> String.format(Locale.US, "%.0fk ctx", tokens / 1_000f)
    else -> "$tokens ctx"
}

private fun starsLabel(stars: Int): String = when {
    stars >= 1_000_000 -> String.format(Locale.US, "%.1fM", stars / 1_000_000f)
    stars >= 1_000 -> String.format(Locale.US, "%.1fk", stars / 1_000f)
    else -> stars.toString()
}

private fun formatTime(millis: Long): String {
    if (millis <= 0L) return ""
    return runCatching {
        SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(millis))
    }.getOrDefault("")
}

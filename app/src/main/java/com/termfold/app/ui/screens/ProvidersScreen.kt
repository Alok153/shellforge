package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.chat.ChatProvider
import com.termfold.app.chat.ChatProviderSync
import com.termfold.app.chat.ChatProviders
import com.termfold.app.chat.FailoverPool
import com.termfold.app.chat.FailoverResolver
import com.termfold.app.chat.FailoverTarget
import com.termfold.app.chat.ProviderTemplates
import com.termfold.app.chat.ProviderVault
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.CompactDropdown
import com.termfold.app.ui.components.LabeledInput
import com.termfold.app.ui.components.PillAction
import com.termfold.app.ui.components.PrimaryButton
import com.termfold.app.ui.components.StatusPill
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Encrypted OpenAI-compatible Provider Vault. Reached from Settings -> Providers and from the
 * Chat model picker; stores keys via Android Keystore AES-GCM and can optionally mirror an
 * enabled provider into OpenCode/Pi when "Use Local Model" is OFF.
 */
@Composable
fun ProvidersScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
    onChanged: (List<ChatProvider>) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var providers by remember { mutableStateOf<List<ChatProvider>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<ChatProvider?>(null) }
    var isNewDraft by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ChatProvider?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var failoverPool by remember { mutableStateOf(FailoverPool()) }

    fun reload() {
        scope.launch {
            val stored = withContext(Dispatchers.IO) { ProviderVault.load(context) }
            val storedPool = withContext(Dispatchers.IO) { ProviderVault.loadFailover(context) }
            providers = stored
            failoverPool = storedPool
            loaded = true
            onChanged(stored)
        }
    }

    LaunchedEffect(Unit) { reload() }

    suspend fun saveAll(updated: List<ChatProvider>) {
        val normalized = updated.map { it.normalized() }
        withContext(Dispatchers.IO) {
            ProviderVault.save(context, normalized)
            runCatching { ChatProviderSync.sync(context, normalized) }
        }
        providers = normalized
        onChanged(normalized)
    }

    fun saveFailover(updated: FailoverPool) {
        val normalized = updated.normalized()
        failoverPool = normalized
        scope.launch {
            withContext(Dispatchers.IO) { ProviderVault.saveFailover(context, normalized) }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        val editing = draft
        if (editing != null) {
            ProviderEditor(
                initial = editing,
                isNew = isNewDraft,
                existingIds = providers.map { it.id }.toSet(),
                wide = wide,
                onBack = { draft = null },
                onSave = { saved ->
                    scope.launch {
                        val next = if (providers.any { it.id == saved.id }) {
                            providers.map { if (it.id == saved.id) saved else it }
                        } else {
                            providers + saved
                        }
                        saveAll(next)
                        draft = null
                        notice = if (saved.syncToShell) {
                            "${saved.name} saved · synced for OpenCode/Pi when Local Model is OFF"
                        } else {
                            "${saved.name} saved in encrypted vault"
                        }
                    }
                },
            )
        } else {
            SettingsSubScreen(
                title = "API Providers",
                onBack = onBack,
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = if (wide) 30.dp else 16.dp,
                        end = if (wide) 26.dp else 16.dp,
                        top = 4.dp,
                        bottom = 28.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.Card)
                                .border(1.dp, Palette.BorderSoft, RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                TermFoldIcons.Shield,
                                contentDescription = null,
                                tint = Palette.Green,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "Keys are encrypted with Android Keystore AES-GCM and never leave this device except in provider requests.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (loaded) "${providers.size} provider${if (providers.size == 1) "" else "s"}" else "Loading…",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextFaint,
                                modifier = Modifier.weight(1f),
                            )
                            PrimaryButton(
                                icon = TermFoldIcons.Plus,
                                label = "Add provider",
                                onClick = {
                                    isNewDraft = true
                                    draft = ChatProvider(
                                        id = "",
                                        name = "",
                                        baseUrl = "",
                                        apiKey = "",
                                        apiPath = "/chat/completions",
                                        includeHistory = true,
                                        syncToShell = false,
                                    )
                                },
                                compact = false,
                            )
                        }
                    }
                    notice?.let { message ->
                        item {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.Green,
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                        }
                    }
                    if (loaded && providers.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Palette.Card)
                                    .padding(22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    TermFoldIcons.Key,
                                    contentDescription = null,
                                    tint = Palette.TextFaint,
                                    modifier = Modifier.size(30.dp),
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "No cloud providers yet",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Palette.TextDim,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Add Google AI Studio, Groq, OpenRouter, DeepSeek or any OpenAI-compatible endpoint. Fetch models, tick the ones to expose, and pick them in Chat.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.TextFaint,
                                )
                            }
                        }
                    }
                    items(providers, key = { it.id }) { provider ->
                        ProviderCard(
                            provider = provider,
                            onEdit = {
                                isNewDraft = false
                                draft = provider
                            },
                            onDelete = { deleteTarget = provider },
                        )
                    }
                    item(key = "auto-failover-pool") {
                        FailoverPoolCard(
                            providers = providers,
                            pool = failoverPool,
                            onUpdate = { saveFailover(it) },
                        )
                    }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = Palette.CardElevated,
            title = { Text("Delete provider?", color = Palette.Text, style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "Remove ${target.name} and its API key from the encrypted vault? Chats using it will need another model.",
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch {
                        saveAll(providers.filterNot { it.id == target.id })
                        notice = "${target.name} deleted"
                    }
                }) {
                    Text("Delete", color = Palette.Pink, style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel", color = Palette.TextDim, style = MaterialTheme.typography.labelLarge)
                }
            },
        )
    }
}

@Composable
private fun ProviderCard(
    provider: ChatProvider,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(16.dp))
            .clickable(onClick = onEdit)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Palette.AccentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TermFoldIcons.Cloud,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = provider.name,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = MaterialTheme.typography.titleMedium.fontSize),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = provider.baseUrl + provider.apiPath.removePrefix("/").let { if (it.isBlank()) "" else "/$it" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BareIconButton(TermFoldIcons.Pencil, "Edit provider", onEdit, size = 34, tint = Palette.TextDim)
            BareIconButton(TermFoldIcons.Trash, "Delete provider", onDelete, size = 34, tint = Palette.Pink)
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusPill(
                text = if (provider.apiKey.isBlank()) "No key" else "Key ••••",
                color = if (provider.apiKey.isBlank()) Palette.Yellow else Palette.Green,
            )
            StatusPill(
                text = when {
                    provider.activeModel.isNotBlank() -> provider.activeModel
                    provider.enabledModels.isEmpty() -> "No models"
                    else -> "${provider.enabledModels.size} models"
                },
                color = Palette.Blue,
                maxWidth = 160,
            )
            if (provider.syncToShell) {
                StatusPill(text = "OpenCode/Pi", color = Palette.Purple)
            }
            if (!provider.includeHistory) {
                StatusPill(text = "No history", color = Palette.TextFaint)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (provider.includeHistory) {
                "Include History ON · sends conversation history with each request"
            } else {
                "Include History OFF · sends only the latest user message"
            },
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
        )
    }
}

@Composable
private fun FailoverPoolCard(
    providers: List<ChatProvider>,
    pool: FailoverPool,
    onUpdate: (FailoverPool) -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    val candidates = remember(providers) {
        val list = ArrayList<FailoverTarget>()
        providers.forEach { provider ->
            val models = provider.enabledModels.ifEmpty {
                listOf(provider.activeModel).filter { it.isNotBlank() }
            }
            models.forEach { model ->
                list += FailoverTarget(
                    id = "cloud:${provider.id}:$model",
                    providerId = provider.id,
                    model = model,
                    label = "${provider.name} · $model",
                )
            }
        }
        list += FailoverTarget(
            id = "local:active",
            providerId = FailoverTarget.LOCAL_PROVIDER_ID,
            model = "",
            label = "Local active model",
        )
        list
    }
    val available = candidates.filter { candidate -> pool.targets.none { it.id == candidate.id } }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(16.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Palette.Blue.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TermFoldIcons.Shield,
                    contentDescription = null,
                    tint = Palette.Blue,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Auto-Failover Pool",
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
                Text(
                    text = if (pool.enabled) {
                        "Active · ${pool.targets.size} target${if (pool.targets.size == 1) "" else "s"} in chain"
                    } else {
                        "Optional ordered fallback chain"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (pool.enabled) Palette.Green else Palette.TextFaint,
                )
            }
            Switch(
                checked = pool.enabled,
                onCheckedChange = { checked -> onUpdate(pool.copy(enabled = checked)) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Palette.OnAccent,
                    checkedTrackColor = Palette.Accent,
                    uncheckedThumbColor = Palette.TextDim,
                    uncheckedTrackColor = Palette.Field,
                    uncheckedBorderColor = Palette.Border,
                ),
            )
        }
        if (!pool.enabled) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Enable to rotate to the next target when a provider returns 429/402/502/503/504 or times out before streaming starts. Only your encrypted vault providers and optional local model are used.",
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
            )
        } else {
            Spacer(Modifier.height(10.dp))
            if (pool.targets.isEmpty()) {
                Text(
                    text = "No targets yet. Add at least one provider/model or the local active model below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Yellow,
                )
            }
            pool.targets.forEachIndexed { index, target ->
                val isLocal = target.isLocal
                val providerName = if (isLocal) {
                    "Local model loaded on this device"
                } else {
                    providers.firstOrNull { it.id == target.providerId }?.name ?: "Missing provider"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Palette.CardElevated)
                        .border(1.dp, Palette.BorderSoft, RoundedCornerShape(11.dp))
                        .padding(start = 8.dp, end = 2.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${index + 1}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Blue,
                        modifier = Modifier.width(18.dp),
                    )
                    Icon(
                        if (isLocal) TermFoldIcons.Sparkle else TermFoldIcons.Cloud,
                        contentDescription = null,
                        tint = if (isLocal) Palette.Purple else Palette.Accent,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = target.label.ifBlank {
                                if (isLocal) "Local active model" else "$providerName · ${target.model}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (isLocal) "Final fallback · current local model" else providerName,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = Palette.TextFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BareIconButton(
                        icon = TermFoldIcons.ChevronUp,
                        contentDescription = "Move ${target.label} up",
                        onClick = {
                            if (index > 0) {
                                val next = pool.targets.toMutableList()
                                val item = next.removeAt(index)
                                next.add(index - 1, item)
                                onUpdate(pool.copy(targets = next))
                            }
                        },
                        size = 28,
                        tint = if (index > 0) Palette.TextDim else Palette.TextFaint.copy(alpha = 0.3f),
                    )
                    BareIconButton(
                        icon = TermFoldIcons.ChevronDown,
                        contentDescription = "Move ${target.label} down",
                        onClick = {
                            if (index < pool.targets.lastIndex) {
                                val next = pool.targets.toMutableList()
                                val item = next.removeAt(index)
                                next.add(index + 1, item)
                                onUpdate(pool.copy(targets = next))
                            }
                        },
                        size = 28,
                        tint = if (index < pool.targets.lastIndex) Palette.TextDim else Palette.TextFaint.copy(alpha = 0.3f),
                    )
                    BareIconButton(
                        icon = TermFoldIcons.Trash,
                        contentDescription = "Remove ${target.label}",
                        onClick = {
                            onUpdate(pool.copy(targets = pool.targets.filterNot { it.id == target.id }))
                        },
                        size = 28,
                        tint = Palette.Pink,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillAction(
                    text = if (adding) "Close targets" else "Add target",
                    icon = if (adding) TermFoldIcons.Close else TermFoldIcons.Plus,
                    primary = adding,
                    onClick = { adding = !adding },
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "Pick in Chat as Auto-Failover Pool",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Palette.TextFaint,
                )
            }
            if (adding) {
                Spacer(Modifier.height(6.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 210.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .border(1.dp, Palette.BorderSoft, RoundedCornerShape(11.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(4.dp),
                ) {
                    if (available.isEmpty()) {
                        Text(
                            text = if (providers.isEmpty()) {
                                "Add a provider to build the chain, or add the local active model."
                            } else {
                                "Every configured model is already in the chain."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                    available.forEach { candidate ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    adding = false
                                    onUpdate(pool.copy(targets = pool.targets + candidate))
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (candidate.isLocal) TermFoldIcons.Sparkle else TermFoldIcons.Cloud,
                                contentDescription = null,
                                tint = if (candidate.isLocal) Palette.Purple else Palette.Accent,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = candidate.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                TermFoldIcons.Plus,
                                contentDescription = "Add ${candidate.label}",
                                tint = Palette.Accent,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "On HTTP 429, 402, 502, 503, 504 or a timeout before the first token, Chat rotates down this order. Failed targets rest for 60s. No third-party proxy is involved.",
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
            )
        }
    }
}

@Composable
private fun ProviderEditor(
    initial: ChatProvider,
    isNew: Boolean,
    existingIds: Set<String>,
    wide: Boolean,
    onBack: () -> Unit,
    onSave: (ChatProvider) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val key = initial.id.ifBlank { "new" }
    var name by remember(key) { mutableStateOf(initial.name) }
    var baseUrl by remember(key) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(key) { mutableStateOf(initial.apiKey) }
    var apiPath by remember(key) { mutableStateOf(initial.apiPath.ifBlank { "/chat/completions" }) }
    var includeHistory by remember(key) { mutableStateOf(initial.includeHistory) }
    var syncToShell by remember(key) { mutableStateOf(initial.syncToShell) }
    var models by remember(key) { mutableStateOf(initial.models) }
    var enabled by remember(key) { mutableStateOf(initial.enabledModels.toSet()) }
    var activeModel by remember(key) { mutableStateOf(initial.activeModel) }
    var showKey by remember(key) { mutableStateOf(false) }
    var templateIndex by remember(key) { mutableStateOf(ProviderTemplates.all.size - 1) }
    var fetching by remember(key) { mutableStateOf(false) }
    var fetchError by remember(key) { mutableStateOf<String?>(null) }
    var modelQuery by remember(key) { mutableStateOf("") }

    val canSave = name.trim().isNotBlank() && baseUrl.trim().isNotBlank()

    fun applyTemplate(index: Int) {
        templateIndex = index
        val template = ProviderTemplates.all.getOrNull(index) ?: return
        if (template.baseUrl.isNotBlank()) {
            baseUrl = template.baseUrl
            apiPath = template.apiPath
            if (name.isBlank() || ProviderTemplates.all.any { it.name == name }) {
                name = template.name
            }
            models = emptyList()
            enabled = emptySet()
            activeModel = ""
            fetchError = null
        } else {
            apiPath = template.apiPath
            if (name.isBlank()) name = ""
        }
    }

    SettingsSubScreen(
        title = if (isNew) "Add API Provider" else "Edit API Provider",
        onBack = onBack,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                CompactDropdown(
                    label = "Quick-fill template",
                    value = ProviderTemplates.all[templateIndex.coerceIn(0, ProviderTemplates.all.lastIndex)].name,
                    options = ProviderTemplates.all.map { it.name },
                    onSelect = { applyTemplate(it) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ProviderTemplates.all.getOrNull(templateIndex)?.takeIf { it.note.isNotBlank() }?.let { template ->
                item {
                    Text(
                        text = template.note,
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
            item {
                LabeledInput(
                    label = "Name",
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "My provider",
                )
            }
            item {
                LabeledInput(
                    label = "API Base URL",
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    placeholder = "https://api.example.com/v1",
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                    hint = "Stored without trailing slash; a pasted /chat/completions suffix is folded back.",
                )
            }
            item {
                LabeledInput(
                    label = "API Path (optional)",
                    value = apiPath,
                    onValueChange = { apiPath = it },
                    placeholder = "/chat/completions",
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                    hint = "Default /chat/completions",
                )
            }
            item {
                LabeledInput(
                    label = "API Key",
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    placeholder = "Paste API key",
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailing = {
                        BareIconButton(
                            icon = if (showKey) TermFoldIcons.EyeOff else TermFoldIcons.Eye,
                            contentDescription = if (showKey) "Hide API key" else "Show API key",
                            onClick = { showKey = !showKey },
                            size = 36,
                            tint = Palette.TextDim,
                        )
                    },
                )
            }
            item {
                ToggleCard(
                    title = "Include History",
                    subtitle = "Send previous turns from this chat to the provider. OFF sends only the newest message.",
                    checked = includeHistory,
                    onCheckedChange = { includeHistory = it },
                )
            }
            item {
                ToggleCard(
                    title = "Sync for OpenCode/Pi",
                    subtitle = "Expose this provider as active for OpenCode and Pi when Use Local Model is OFF. Local wiring always wins.",
                    checked = syncToShell,
                    onCheckedChange = { syncToShell = it },
                )
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PillAction(
                        text = if (fetching) "Fetching…" else "Fetch Models",
                        icon = TermFoldIcons.Refresh,
                        onClick = {
                            if (fetching) return@PillAction
                            fetching = true
                            fetchError = null
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    ProviderVault.fetchModels(baseUrl, apiKey, apiPath)
                                }
                                result.onSuccess { fetched ->
                                    models = fetched
                                    enabled = if (enabled.isEmpty()) {
                                        fetched.toSet()
                                    } else {
                                        enabled.intersect(fetched.toSet())
                                    }
                                    if (activeModel !in enabled) activeModel = enabled.firstOrNull().orEmpty()
                                    if (fetched.isEmpty()) fetchError = "The endpoint returned no models."
                                }.onFailure { fetchError = it.message ?: "Could not fetch models" }
                                fetching = false
                            }
                        },
                        enabled = !fetching && baseUrl.isNotBlank(),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (models.isEmpty()) "GET <base>/models" else "${enabled.size} of ${models.size} enabled",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }
            fetchError?.let { error ->
                item {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Pink,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
            if (models.isNotEmpty()) {
                item {
                    Text(
                        text = "Enabled models (tap to toggle)",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
                item {
                    SearchField(
                        query = modelQuery,
                        onQueryChange = { modelQuery = it },
                        placeholder = "Search ${models.size} models…",
                    )
                }
                val filtered = models.filter { modelQuery.isBlank() || it.contains(modelQuery.trim(), ignoreCase = true) }
                if (filtered.isEmpty()) {
                    item {
                        Text(
                            text = "No models match \"$modelQuery\"",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextDim,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
                items(filtered, key = { it }) { model ->
                    val isEnabled = model in enabled
                    val isActive = model == activeModel
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isActive) Palette.AccentSoft else Palette.Card)
                            .clickable {
                                enabled = if (isEnabled) enabled - model else enabled + model
                                if (isEnabled && activeModel == model) {
                                    activeModel = (enabled - model).firstOrNull().orEmpty()
                                } else if (!isEnabled && activeModel.isBlank()) {
                                    activeModel = model
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(if (isEnabled) Palette.Accent else Color.Transparent)
                                .border(1.dp, if (isEnabled) Palette.Accent else Palette.Border, RoundedCornerShape(5.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isEnabled) {
                                Icon(
                                    TermFoldIcons.Check,
                                    contentDescription = null,
                                    tint = Palette.OnAccent,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(9.dp))
                        Text(
                            text = model,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isEnabled) Palette.Text else Palette.TextFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isActive) {
                            StatusPill(text = "Active", color = Palette.Accent)
                        } else if (isEnabled) {
                            PillAction(
                                text = "Use",
                                onClick = { activeModel = model },
                            )
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(4.dp))
                PrimaryButton(
                    icon = TermFoldIcons.Save,
                    label = if (isNew) "Save Provider" else "Save Changes",
                    onClick = {
                        if (!canSave) return@PrimaryButton
                        val id = initial.id.ifBlank { ChatProviders.newId(name, existingIds) }
                        val saved = initial.copy(
                            id = id,
                            name = name,
                            baseUrl = baseUrl,
                            apiKey = apiKey,
                            apiPath = apiPath,
                            includeHistory = includeHistory,
                            syncToShell = syncToShell,
                            models = models,
                            enabledModels = enabled.toList(),
                            activeModel = activeModel,
                        ).normalized()
                        onSave(saved)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!canSave) {
                item {
                    Text(
                        text = "Name and API Base URL are required.",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Yellow,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = Palette.Text)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Palette.OnAccent,
                checkedTrackColor = Palette.Accent,
                uncheckedThumbColor = Palette.TextDim,
                uncheckedTrackColor = Palette.Field,
                uncheckedBorderColor = Palette.Border,
            ),
        )
    }
}

package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.core.CustomProvider
import com.termfold.app.core.CustomProviderWiring
import com.termfold.app.core.CustomProviders
import com.termfold.app.core.EnvKey
import com.termfold.app.core.EnvVault
import com.termfold.app.shell.ShellPaths
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > API keys: masked values for the keys the free agents use, plus custom
 * OpenAI-compatible providers that are wired into OpenCode, Pi and the Repair Agent whenever
 * "Use Local Model" is off.
 *
 * The file in the guest is the source of truth for known keys, so a key added here and one
 * exported in a shell are the same thing. The value is never shown until the eye is tapped.
 */
@Composable
fun EnvVaultCard(
    reloadKey: Int = 0,
    embedded: Boolean = false,
    onValuesChanged: (Map<String, String>) -> Unit = {},
    onProviderCountChanged: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val rootfs = remember { ShellPaths.rootfsDir(context) }
    val scope = rememberCoroutineScope()
    var values by remember { mutableStateOf<Map<String, String>?>(null) }
    var providers by remember { mutableStateOf<List<CustomProvider>>(emptyList()) }
    var editing by remember { mutableStateOf<EnvKey?>(null) }
    var editingProvider by remember { mutableStateOf<CustomProvider?>(null) }
    var editingProviderIsNew by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reloadKey) {
        val loaded = withContext(Dispatchers.IO) {
            // Existing installs made before the vault existed get the shell hook the first time
            // this screen opens; saving a key then only rewrites the file.
            runCatching { EnvVault.ensureHook(rootfs) }
            val env = runCatching { EnvVault.load(rootfs) }.getOrDefault(emptyMap())
            val list = runCatching { CustomProviders.load(context) }.getOrDefault(emptyList())
            env to list
        }
        values = loaded.first
        providers = loaded.second
        onValuesChanged(loaded.first)
        onProviderCountChanged(loaded.second.size)
    }

    fun save(key: String, value: String) {
        val updated = values.orEmpty().toMutableMap()
        if (value.isBlank()) updated.remove(key) else updated[key] = value.trim()
        scope.launch {
            withContext(Dispatchers.IO) {
                EnvVault.save(rootfs, updated)
                EnvVault.ensureHook(rootfs)
            }
            values = updated
            onValuesChanged(updated)
            editing = null
            message = context.getString(R.string.env_saved)
        }
    }

    fun saveProvider(provider: CustomProvider) {
        val normalized = provider.normalized()
        val current = providers
        val updated = if (current.any { it.id == normalized.id }) {
            current.map { if (it.id == normalized.id) normalized else it }
        } else {
            current + normalized
        }
        scope.launch {
            val env = withContext(Dispatchers.IO) {
                runCatching { CustomProviders.save(context, updated) }
                // When Use Local Model is off, write OpenCode/Pi configs + env immediately.
                runCatching { CustomProviderWiring.syncIfLocalOff(context, updated) }
                runCatching { EnvVault.load(rootfs) }.getOrDefault(emptyMap())
            }
            providers = updated
            values = env
            onValuesChanged(env)
            onProviderCountChanged(updated.size)
            editingProvider = null
            editingProviderIsNew = false
            message = context.getString(R.string.custom_providers_saved)
        }
    }

    fun deleteProvider(provider: CustomProvider) {
        val updated = providers.filterNot { it.id == provider.id }
        scope.launch {
            val env = withContext(Dispatchers.IO) {
                runCatching { CustomProviders.save(context, updated) }
                runCatching { CustomProviderWiring.syncIfLocalOff(context, updated) }
                runCatching { EnvVault.load(rootfs) }.getOrDefault(emptyMap())
            }
            providers = updated
            values = env
            onValuesChanged(env)
            onProviderCountChanged(updated.size)
            editingProvider = null
            editingProviderIsNew = false
            message = context.getString(R.string.custom_providers_deleted)
        }
    }

    Column(
        modifier = if (embedded) {
            Modifier.fillMaxWidth()
        } else {
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Palette.Card)
                .padding(horizontal = 18.dp, vertical = 14.dp)
        },
    ) {
        if (!embedded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(TermFoldIcons.Key, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.env_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
            }
            Spacer(Modifier.height(6.dp))
        }
        Text(
            text = stringResource(R.string.env_body),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )

        val current = values.orEmpty()
        EnvVault.known.forEachIndexed { index, entry ->
            if (index > 0) HairlineDivider()
            val value = current[entry.key].orEmpty()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { editing = entry }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        entry.label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Palette.Text,
                    )
                    Text(
                        entry.key,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = when {
                            value.isEmpty() -> stringResource(R.string.env_not_set)
                            entry.key in revealed -> value
                            else -> mask(value)
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                        color = if (value.isEmpty()) Palette.TextFaint else Palette.TextDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (value.isNotEmpty()) {
                    BareIconButton(
                        icon = if (entry.key in revealed) TermFoldIcons.EyeOff else TermFoldIcons.Eye,
                        contentDescription = stringResource(
                            if (entry.key in revealed) R.string.env_hide else R.string.env_reveal
                        ),
                        onClick = {
                            revealed = if (entry.key in revealed) {
                                revealed - entry.key
                            } else {
                                revealed + entry.key
                            }
                        },
                        tint = Palette.TextDim,
                        size = 36,
                    )
                }
                BareIconButton(
                    icon = TermFoldIcons.Pencil,
                    contentDescription = stringResource(R.string.env_edit_title, entry.label),
                    onClick = { editing = entry },
                    tint = Palette.TextFaint,
                    size = 36,
                )
            }
        }

        HairlineDivider()
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.custom_providers_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.custom_providers_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextDim,
                )
            }
            Spacer(Modifier.width(6.dp))
            TextButton(onClick = {
                editingProviderIsNew = true
                editingProvider = CustomProvider(id = "", name = "", baseUrl = "", apiKey = "", modelId = "")
            }) {
                Text(
                    stringResource(R.string.custom_providers_add),
                    color = Palette.Accent,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        if (providers.isEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.custom_providers_none),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextFaint,
            )
        } else {
            providers.forEach { provider ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            editingProviderIsNew = false
                            editingProvider = provider
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = provider.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(
                                R.string.custom_providers_models_label,
                                provider.baseUrl,
                                provider.modelId,
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = Palette.TextFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = if (provider.apiKey.isBlank()) {
                                stringResource(R.string.env_not_set)
                            } else {
                                mask(provider.apiKey)
                            },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                            color = if (provider.apiKey.isBlank()) Palette.TextFaint else Palette.TextDim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BareIconButton(
                        icon = TermFoldIcons.Pencil,
                        contentDescription = stringResource(R.string.env_edit_title, provider.name),
                        onClick = {
                            editingProviderIsNew = false
                            editingProvider = provider
                        },
                        tint = Palette.TextFaint,
                        size = 36,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.env_restart_hint),
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.env_file),
                style = MaterialTheme.typography.labelSmall,
                color = Palette.TextFaint,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = EnvVault.GUEST_PATH,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        message?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
        }
    }

    editing?.let { entry ->
        var value by remember(entry) { mutableStateOf(values.orEmpty()[entry.key].orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            containerColor = Palette.Card,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = stringResource(R.string.env_edit_title, entry.label),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
            },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        entry.hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        entry.key,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.env_value_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Field)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (value.isEmpty()) {
                            Text(
                                entry.placeholder,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 12.sp),
                                color = Palette.TextFaint,
                            )
                        }
                        BasicTextField(
                            value = value,
                            onValueChange = { value = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = Palette.Text,
                                fontSize = 12.sp,
                                fontFamily = Mono,
                            ),
                            cursorBrush = SolidColor(Palette.Accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { save(entry.key, value) }) {
                    Text(stringResource(R.string.env_save), color = Palette.Accent, style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) {
                    Text(stringResource(R.string.action_cancel), color = Palette.TextDim, style = MaterialTheme.typography.labelLarge)
                }
            },
        )
    }

    editingProvider?.let { initial ->
        CustomProviderDialog(
            initial = initial,
            isNew = editingProviderIsNew || providers.none { it.id == initial.id },
            existingIds = providers.map { it.id },
            onDismiss = {
                editingProvider = null
                editingProviderIsNew = false
            },
            onSave = { saveProvider(it) },
            onDelete = { deleteProvider(it) },
        )
    }
}

@Composable
private fun CustomProviderDialog(
    initial: CustomProvider,
    isNew: Boolean,
    existingIds: List<String>,
    onDismiss: () -> Unit,
    onSave: (CustomProvider) -> Unit,
    onDelete: (CustomProvider) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(initial) { mutableStateOf(initial.name) }
    var baseUrl by remember(initial) { mutableStateOf(initial.baseUrl) }
    var apiKey by remember(initial) { mutableStateOf(initial.apiKey) }
    var modelId by remember(initial) { mutableStateOf(initial.modelId) }
    var models by remember(initial) { mutableStateOf(initial.models) }
    var fetching by remember { mutableStateOf(false) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var validation by remember { mutableStateOf<String?>(null) }

    fun fetchModels() {
        val url = baseUrl.trim()
        if (url.isBlank()) {
            fetchError = context.getString(R.string.custom_providers_required)
            return
        }
        fetching = true
        fetchError = null
        fetchNote = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                CustomProviders.fetchModels(url, apiKey)
            }
            fetching = false
            result.onSuccess { fetched ->
                models = fetched
                if (fetched.isEmpty()) {
                    fetchError = context.getString(R.string.custom_providers_fetch_empty)
                } else {
                    fetchNote = context.getString(R.string.custom_providers_fetched, fetched.size)
                    if (modelId.isBlank()) modelId = fetched.first()
                }
            }.onFailure { error ->
                val detail = error.message?.trim()?.take(160).orEmpty().ifBlank { "network error" }
                fetchError = context.getString(R.string.custom_providers_fetch_failed, detail)
            }
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!fetching) onDismiss()
        },
        containerColor = Palette.Card,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = stringResource(
                    if (isNew) R.string.custom_providers_new_title
                    else R.string.custom_providers_edit_title,
                ),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                ProviderField(
                    label = stringResource(R.string.custom_providers_name),
                    value = name,
                    placeholder = stringResource(R.string.custom_providers_name_placeholder),
                    onChange = { name = it },
                )
                Spacer(Modifier.height(10.dp))
                ProviderField(
                    label = stringResource(R.string.custom_providers_base_url),
                    value = baseUrl,
                    placeholder = stringResource(R.string.custom_providers_base_url_placeholder),
                    onChange = { baseUrl = it },
                    mono = true,
                )
                Spacer(Modifier.height(10.dp))
                ProviderField(
                    label = stringResource(R.string.custom_providers_api_key),
                    value = apiKey,
                    placeholder = stringResource(R.string.custom_providers_api_key_placeholder),
                    onChange = { apiKey = it },
                    mono = true,
                )
                Spacer(Modifier.height(10.dp))
                ProviderField(
                    label = stringResource(R.string.custom_providers_model_id),
                    value = modelId,
                    placeholder = stringResource(R.string.custom_providers_model_id_placeholder),
                    onChange = { modelId = it },
                    mono = true,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = { if (!fetching) fetchModels() },
                        enabled = !fetching,
                    ) {
                        Text(
                            text = stringResource(
                                if (fetching) R.string.custom_providers_fetching
                                else R.string.custom_providers_fetch_models,
                            ),
                            color = if (fetching) Palette.TextFaint else Palette.Accent,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    fetchNote?.let {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.Green,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                fetchError?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Pink,
                    )
                }
                if (models.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.custom_providers_models_heading),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(4.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 132.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        models.forEach { model ->
                            val selected = model == modelId
                            Text(
                                text = model,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                                color = if (selected) Palette.Accent else Palette.TextDim,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) Palette.AccentSoft else Palette.Field)
                                    .clickable { modelId = model }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
                validation?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Pink,
                    )
                }
                if (!isNew) {
                    Spacer(Modifier.height(10.dp))
                    TextButton(
                        onClick = {
                            if (!fetching) onDelete(initial)
                        },
                        enabled = !fetching,
                    ) {
                        Text(
                            text = stringResource(R.string.custom_providers_delete),
                            color = Palette.Pink,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (name.isBlank() || baseUrl.isBlank() || modelId.isBlank()) {
                        validation = context.getString(R.string.custom_providers_required)
                    } else {
                        val id = initial.id.takeIf { it.isNotBlank() }
                            ?: CustomProviders.newId(name, existingIds)
                        onSave(
                            CustomProvider(
                                id = id,
                                name = name,
                                baseUrl = baseUrl,
                                apiKey = apiKey,
                                modelId = modelId,
                                models = models,
                            ),
                        )
                    }
                },
                enabled = !fetching,
            ) {
                Text(
                    stringResource(R.string.custom_providers_save),
                    color = Palette.Accent,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !fetching) {
                Text(
                    stringResource(R.string.action_cancel),
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
    )
}

@Composable
private fun ProviderField(
    label: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    mono: Boolean = false,
) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = Palette.TextFaint,
    )
    Spacer(Modifier.height(4.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.Field)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = if (mono) Mono else null,
                    fontSize = 12.sp,
                ),
                color = Palette.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(
                color = Palette.Text,
                fontSize = 12.sp,
                fontFamily = if (mono) Mono else null,
            ),
            cursorBrush = SolidColor(Palette.Accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun mask(value: String): String =
    if (value.length <= 4) "•".repeat(value.length.coerceAtLeast(6))
    else "•".repeat(8) + value.takeLast(4)

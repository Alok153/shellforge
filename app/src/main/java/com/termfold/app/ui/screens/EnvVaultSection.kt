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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
 * Settings > API keys: masked values for the keys the free agents use.
 *
 * The file in the guest is the source of truth, so a key added here and one exported in a shell
 * are the same thing. The value is never shown until the eye is tapped.
 */
@Composable
fun EnvVaultCard(
    reloadKey: Int = 0,
    embedded: Boolean = false,
    onValuesChanged: (Map<String, String>) -> Unit = {},
) {
    val context = LocalContext.current
    val rootfs = remember { ShellPaths.rootfsDir(context) }
    val scope = rememberCoroutineScope()
    var values by remember { mutableStateOf<Map<String, String>?>(null) }
    var editing by remember { mutableStateOf<EnvKey?>(null) }
    var revealed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reloadKey) {
        values = withContext(Dispatchers.IO) {
            // Existing installs made before the vault existed get the shell hook the first time
            // this screen opens; saving a key then only rewrites the file.
            runCatching { EnvVault.ensureHook(rootfs) }
            EnvVault.load(rootfs)
        }
        onValuesChanged(values.orEmpty())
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
}

private fun mask(value: String): String =
    if (value.length <= 4) "•".repeat(value.length.coerceAtLeast(6))
    else "•".repeat(8) + value.takeLast(4)

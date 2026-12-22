package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.core.DefaultSession
import com.termfold.app.core.DefaultSessions
import com.termfold.app.core.SessionKind
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons

/**
 * Settings > Default Sessions: the global templates copied into every new project.
 *
 * The seeded entries are the free agents the app knows how to install. They stay visible here so
 * switching to another provider after a rate limit is a single toggle (plus "Apply to existing
 * projects" if the current projects should get it too).
 */
@Composable
fun DefaultSessionsCard(
    defaults: List<DefaultSession>,
    onToggle: (String, Boolean) -> Unit,
    onAdd: (String, String, SessionKind, String) -> Unit,
    onUpdate: (String, String, String, SessionKind, String) -> Unit,
    onDelete: (String) -> Unit,
    onRestore: () -> Unit,
    onApply: ((Int) -> Unit) -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<DefaultSession?>(null) }
    var applied by remember { mutableStateOf<Int?>(null) }

    val builtIns = defaults.filter { it.builtIn }
    val custom = defaults.filterNot { it.builtIn }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Text(
            text = stringResource(R.string.default_sessions_free_agents),
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Text,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.default_sessions_body),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )
        Spacer(Modifier.height(8.dp))

        builtIns.forEachIndexed { index, session ->
            if (index > 0) HairlineDivider()
            DefaultSessionRow(
                session = session,
                onToggle = { onToggle(session.id, it) },
                onEdit = { editing = session },
                onDelete = { onDelete(session.id) },
            )
        }

        if (custom.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.default_sessions_mine),
                style = MaterialTheme.typography.labelLarge,
                color = Palette.TextDim,
            )
            custom.forEachIndexed { index, session ->
                if (index > 0) HairlineDivider()
                DefaultSessionRow(
                    session = session,
                    onToggle = { onToggle(session.id, it) },
                    onEdit = { editing = session },
                    onDelete = { onDelete(session.id) },
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        HairlineDivider()
        Spacer(Modifier.height(14.dp))

        ActionRow(
            items = listOf(
                stringResource(R.string.default_sessions_add) to { adding = true },
                stringResource(R.string.default_sessions_restore) to onRestore,
            )
        )

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(Palette.AccentSoft)
                .clickable {
                    applied = null
                    onApply { count -> applied = count }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text = stringResource(R.string.default_sessions_apply),
                style = MaterialTheme.typography.labelLarge,
                color = Palette.Accent,
            )
        }

        applied?.let { count ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (count == 0) {
                    stringResource(R.string.default_sessions_applied_none)
                } else {
                    pluralStringResource(R.plurals.default_sessions_applied, count, count)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (count == 0) Palette.TextDim else Palette.Green,
            )
        }
    }

    if (adding) {
        DefaultSessionDialog(
            initial = null,
            onDismiss = { adding = false },
            onSave = { name, command, kind, install ->
                onAdd(name, command, kind, install)
                adding = false
            },
        )
    }

    editing?.let { session ->
        DefaultSessionDialog(
            initial = session,
            onDismiss = { editing = null },
            onSave = { name, command, kind, install ->
                onUpdate(session.id, name, command, kind, install)
                editing = null
            },
        )
    }
}

@Composable
private fun DefaultSessionRow(
    session: DefaultSession,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = session.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (session.builtIn) {
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = stringResource(R.string.default_sessions_preset),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.Accent,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = when {
                    session.kind == SessionKind.ACP -> "ACP · ${session.command}"
                    session.command.isBlank() -> stringResource(R.string.default_sessions_interactive)
                    else -> "$ ${session.command}"
                },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 12.sp),
                color = Palette.TextDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (session.kind == SessionKind.SHELL && session.installCommand.isNotBlank()) {
                Text(
                    text = stringResource(R.string.default_sessions_installs, session.installCommand),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.size(8.dp))

        Switch(
            checked = session.enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Palette.OnAccent,
                checkedTrackColor = Palette.Accent,
                checkedBorderColor = Palette.Accent,
                uncheckedThumbColor = Palette.TextDim,
                uncheckedTrackColor = Palette.Bg,
                uncheckedBorderColor = Palette.Border,
            ),
        )

        BareIconButton(
            icon = TermFoldIcons.Pencil,
            contentDescription = stringResource(R.string.default_sessions_edit),
            onClick = onEdit,
            tint = Palette.TextDim,
            size = 36,
        )
        if (session.presetKey != DefaultSessions.PRESET_SHELL) {
            BareIconButton(
                icon = TermFoldIcons.Trash,
                contentDescription = stringResource(R.string.default_sessions_delete),
                onClick = onDelete,
                tint = Palette.TextFaint,
                size = 36,
            )
        } else {
            // Keeps the switch and pencil aligned with the rows that do have a delete button.
            Spacer(Modifier.size(36.dp))
        }
    }
}

@Composable
private fun DefaultSessionDialog(
    initial: DefaultSession?,
    onDismiss: () -> Unit,
    onSave: (String, String, SessionKind, String) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var command by remember(initial) { mutableStateOf(initial?.command.orEmpty()) }
    var install by remember(initial) { mutableStateOf(initial?.installCommand.orEmpty()) }
    var kind by remember(initial) { mutableStateOf(initial?.kind ?: SessionKind.SHELL) }

    val canSave = name.isNotBlank() && (kind == SessionKind.SHELL || command.isNotBlank())

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = stringResource(
                    if (initial == null) R.string.default_sessions_add_title else R.string.default_sessions_edit_title
                ),
                style = MaterialTheme.typography.titleMedium,
                color = Palette.Text,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.default_sessions_type),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                )
                PresetChips(
                    labels = listOf(
                        stringResource(R.string.session_preset_shell),
                        stringResource(R.string.acp_chip),
                    ),
                    selectedIndex = kind.ordinal,
                    onSelect = { kind = if (it == 0) SessionKind.SHELL else SessionKind.ACP },
                )

                SessionField(
                    label = stringResource(R.string.default_sessions_name),
                    value = name,
                    onValueChange = { name = it },
                    placeholder = "Free-Pi",
                )

                SessionField(
                    label = stringResource(
                        if (kind == SessionKind.SHELL) R.string.default_sessions_command
                        else R.string.default_sessions_acp_command
                    ),
                    value = command,
                    onValueChange = { command = it },
                    placeholder = if (kind == SessionKind.SHELL) "free-pi-cli" else "opencode",
                )

                if (kind == SessionKind.SHELL) {
                    SessionField(
                        label = stringResource(R.string.default_sessions_install),
                        value = install,
                        onValueChange = { install = it },
                        placeholder = "npm install -g free-pi-cli@latest",
                    )
                    Text(
                        text = stringResource(R.string.default_sessions_install_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.default_sessions_acp_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name.trim(), command.trim(), kind, install.trim()) },
                enabled = canSave,
            ) {
                Text(
                    text = stringResource(
                        if (initial == null) R.string.action_add else R.string.default_sessions_save
                    ),
                    color = if (canSave) Palette.Accent else Palette.TextFaint,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.action_cancel),
                    color = Palette.TextDim,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
    )
}

@Composable
private fun SessionField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Palette.TextFaint,
        )
        Spacer(Modifier.height(6.dp))
        SearchField(
            query = value,
            onQueryChange = onValueChange,
            placeholder = placeholder,
        )
    }
}

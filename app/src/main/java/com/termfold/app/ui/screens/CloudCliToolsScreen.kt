package com.termfold.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.cloud.CloudCliStatus
import com.termfold.app.cloud.CloudCliTool
import com.termfold.app.cloud.CloudCliTools
import com.termfold.app.core.ShellState
import com.termfold.app.ui.components.BareIconButton
import com.termfold.app.ui.components.PillAction
import com.termfold.app.ui.components.StatusPill
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun toolIcon(iconKey: String): ImageVector = when (iconKey) {
    "colab" -> TermFoldIcons.Cloud
    "kaggle" -> TermFoldIcons.Book
    "huggingface" -> TermFoldIcons.Sparkle
    "modal" -> TermFoldIcons.Console
    "cloudflare" -> TermFoldIcons.Globe
    "github" -> TermFoldIcons.GitBranch
    else -> TermFoldIcons.Download
}

/**
 * Compact on-demand installer for cloud CLIs and agent skills inside Ubuntu PRoot. No binaries
 * are bundled; each row runs a recipe through [com.termfold.app.shell.GuestProcess] and reports
 * the installed version and command output.
 */
@Composable
fun CloudCliToolsScreen(
    shellState: ShellState,
    onBack: () -> Unit,
    onOpenShell: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shellReady = shellState == ShellState.READY
    val statuses = remember { mutableStateMapOf<String, CloudCliStatus>() }
    var checking by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var logTitle by remember { mutableStateOf<String?>(null) }
    var logText by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(shellReady, reloadKey) {
        if (!shellReady) return@LaunchedEffect
        checking = true
        val results = withContext(Dispatchers.IO) {
            CloudCliTools.all.map { tool -> tool.id to CloudCliTools.status(context, tool) }
        }
        result@ for ((id, status) in results) {
            statuses[id] = status
            continue@result
        }
        checking = false
    }

    SettingsSubScreen(title = "Cloud CLI Tools & Agent Skills", onBack = onBack) {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 14.dp,
                end = if (wide) 26.dp else 14.dp,
                top = 2.dp,
                bottom = 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(13.dp))
                        .background(Palette.Card)
                        .border(1.dp, Palette.BorderSoft, RoundedCornerShape(13.dp))
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        TermFoldIcons.Cloud,
                        contentDescription = null,
                        tint = Palette.Blue,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = if (shellReady) {
                            "Installed on demand inside Ubuntu PRoot. Nothing is bundled in the APK."
                        } else {
                            "Start the Linux environment first, then install tools here on demand."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                        modifier = Modifier.weight(1f),
                    )
                    if (shellReady) {
                        BareIconButton(
                            icon = TermFoldIcons.Refresh,
                            contentDescription = "Refresh installed status",
                            onClick = { reloadKey++ },
                            size = 32,
                            tint = Palette.TextDim,
                        )
                    }
                }
            }
            items(CloudCliTools.all, key = { it.id }) { tool ->
                val status = statuses[tool.id]
                val busy = busyId == tool.id
                CloudToolRow(
                    tool = tool,
                    status = status,
                    checking = checking && status == null,
                    busy = busy,
                    shellReady = shellReady,
                    anyBusy = busyId != null,
                    onInstall = {
                        if (!shellReady || busyId != null) return@CloudToolRow
                        busyId = tool.id
                        logTitle = "${tool.name} · ${if (status?.installed == true) "Update" else "Install"}"
                        logText = "Running inside Ubuntu PRoot…"
                        val isUpdate = status?.installed == true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { CloudCliTools.install(context, tool, update = isUpdate) }
                            val newStatus = withContext(Dispatchers.IO) { CloudCliTools.status(context, tool) }
                            statuses[tool.id] = newStatus
                            logText = buildString {
                                if (!result.ok) append("Command failed (exit non-zero).\n")
                                append(result.output.ifBlank { if (result.ok) "Done." else "No output." })
                            }
                            busyId = null
                        }
                    },
                    onOpenShell = onOpenShell,
                )
            }
            logText?.let { output ->
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(13.dp))
                            .background(Palette.Card)
                            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(13.dp))
                            .padding(11.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = logTitle ?: "Output",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextDim,
                                modifier = Modifier.weight(1f),
                            )
                            BareIconButton(
                                icon = TermFoldIcons.Close,
                                contentDescription = "Dismiss output",
                                onClick = { logText = null },
                                size = 28,
                                tint = Palette.TextFaint,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = output,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, lineHeight = 16.sp),
                            color = Palette.TermOut,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 190.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudToolRow(
    tool: CloudCliTool,
    status: CloudCliStatus?,
    checking: Boolean,
    busy: Boolean,
    shellReady: Boolean,
    anyBusy: Boolean,
    onInstall: () -> Unit,
    onOpenShell: () -> Unit,
) {
    val installed = status?.installed == true
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.BorderSoft, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Palette.AccentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    toolIcon(tool.iconKey),
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(17.dp),
                )
            }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = tool.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = tool.useCase,
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(6.dp))
            StatusPill(
                text = when {
                    busy -> "Working…"
                    checking -> "Checking…"
                    status?.error != null -> "Status error"
                    installed -> "Installed · ${status?.version?.ifBlank { "ok" }?.take(22) ?: "ok"}"
                    shellReady -> "Not installed"
                    else -> "Shell not ready"
                },
                color = when {
                    busy -> Palette.Yellow
                    installed -> Palette.Green
                    status?.error != null -> Palette.Pink
                    else -> Palette.TextFaint
                },
                maxWidth = 118,
            )
        }
        Spacer(Modifier.height(7.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PillAction(
                text = when {
                    busy -> if (installed) "Updating…" else "Installing…"
                    installed -> "Update"
                    else -> "Install"
                },
                icon = if (installed) TermFoldIcons.Refresh else TermFoldIcons.Download,
                primary = !installed,
                onClick = onInstall,
                enabled = shellReady && !anyBusy,
            )
            PillAction(
                text = "Open in Shell",
                icon = TermFoldIcons.Terminal,
                onClick = onOpenShell,
                enabled = shellReady,
            )
            if (tool.helpers.isNotEmpty()) {
                Text(
                    text = tool.helpers.joinToString(" · ") { it.path.substringAfterLast('/') },
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

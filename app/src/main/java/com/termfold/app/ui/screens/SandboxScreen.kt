package com.termfold.app.ui.screens

import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termfold.app.R
import com.termfold.app.sandbox.SandboxController
import com.termfold.app.sandbox.SandboxLogStore
import com.termfold.app.sandbox.SandboxRuntime
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > APK Sandbox (experimental).
 *
 * Two real isolated processes can be started and stopped. The bundled ARM64 native runtime
 * redirects the guest's data paths, the Kotlin layer loads its classes, and SandboxInstrumentation
 * lets ActivityThread host the guest launcher Activity in the slot's real window. Slots keep
 * running as foreground services after this screen closes; only an explicit Stop ends them.
 */
@Composable
fun SandboxScreen(onBack: () -> Unit, wide: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val store by SandboxRuntime.state.collectAsStateWithLifecycle()
    val apk = store.apk
    val running = store.slots.keys
    val lowRam = store.lowRam
    val totalRam = store.totalRamBytes
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingLaunch by remember { mutableStateOf<String?>(null) }

    fun readLogs() {
        scope.launch {
            logs = withContext(Dispatchers.IO) {
                // The store keeps file order (oldest last). The panel shows the newest event
                // first, so a crash or a fresh launch is visible without scrolling.
                SandboxRuntime.logs(context, store.apk?.packageName.orEmpty(), 24).asReversed()
            }
        }
    }

    fun launchNow(slot: String, force: Boolean = false) {
        val selected = store.apk ?: return
        SandboxRuntime.run(context, selected.packageName, slot, force)
            .onSuccess { error = null }
            .onFailure { error = it.message ?: it.javaClass.simpleName }
        readLogs()
    }

    fun stop(slot: String) {
        SandboxRuntime.stop(context, slot)
        readLogs()
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { SandboxRuntime.initialize(context) }
        readLogs()
    }

    // Slots deliberately outlive this screen. They are foreground services with a Stop action,
    // so navigating away (or removing the task) must not kill a guest the CLI is driving.

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        busy = true
        error = null
        scope.launch {
            withContext(Dispatchers.IO) { SandboxRuntime.install(context, uri) }
                .onSuccess { error = null }
                .onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }

    SettingsSubScreen(title = stringResource(R.string.sandbox_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 10.dp,
                bottom = 28.dp,
            ),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Palette.Yellow.copy(alpha = 0.09f))
                        .padding(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            TermFoldIcons.Info,
                            null,
                            tint = Palette.Yellow,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.sandbox_experimental_tag),
                            style = MaterialTheme.typography.labelLarge,
                            color = Palette.Yellow,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.sandbox_experimental_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                }
            }

            item { Spacer(Modifier.height(10.dp)) }
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.sandbox_memory_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = Palette.Text,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (totalRam > 0) {
                                Formatter.formatShortFileSize(context, totalRam)
                            } else {
                                "—"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = if (lowRam) Palette.Pink else Palette.Green,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (lowRam) {
                            stringResource(R.string.sandbox_low_ram_note)
                        } else {
                            stringResource(R.string.sandbox_memory_note)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (lowRam) Palette.Pink else Palette.TextDim,
                    )
                }
            }

            item { Spacer(Modifier.height(14.dp)) }
            item { GroupLabelText(stringResource(R.string.sandbox_apk_group)) }
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = apk?.label ?: stringResource(R.string.sandbox_no_apk),
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (apk == null) Palette.TextFaint else Palette.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = apk?.subtitle ?: stringResource(R.string.sandbox_no_apk_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextFaint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (busy) {
                            CircularProgressIndicator(
                                color = Palette.Accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp),
                            )
                        } else {
                            SmallAction(
                                label = stringResource(R.string.sandbox_choose),
                                enabled = running.isEmpty(),
                            ) {
                                picker.launch(arrayOf("application/vnd.android.package-archive"))
                            }
                        }
                    }
                    apk?.let { selected ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(
                                R.string.sandbox_apk_size,
                                Formatter.formatShortFileSize(context, selected.sizeBytes),
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = Palette.TextFaint,
                        )
                    }
                    if (busy) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.sandbox_reading),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextDim,
                        )
                    }
                    error?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Pink,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.sandbox_apk_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }

            item { Spacer(Modifier.height(14.dp)) }
            item { GroupLabelText(stringResource(R.string.sandbox_slots_group)) }
            SandboxController.slots.forEach { slot ->
                item(key = slot) {
                    SlotCard(
                        slot = slot,
                        running = slot in running,
                        enabled = apk != null,
                        onLaunch = {
                            if (lowRam) pendingLaunch = slot else launchNow(slot)
                        },
                        onStop = { stop(slot) },
                    )
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
            if (running.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.sandbox_stop_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }

            item { Spacer(Modifier.height(14.dp)) }
            item { GroupLabelText(stringResource(R.string.sandbox_logs_group)) }
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.sandbox_logs_title),
                                style = MaterialTheme.typography.bodyLarge,
                                color = Palette.Text,
                            )
                            Text(
                                text = "~/.shellforge/crashes/sandbox/events.jsonl",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                                color = Palette.TextFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SmallAction(label = stringResource(R.string.sandbox_logs_refresh), enabled = true) {
                            readLogs()
                        }
                        Spacer(Modifier.width(6.dp))
                        SmallAction(
                            label = stringResource(R.string.sandbox_logs_clear),
                            enabled = true,
                            accent = Palette.Pink,
                        ) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SandboxLogStore.clear(context)
                                }
                                readLogs()
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.Bg)
                            .padding(10.dp),
                    ) {
                        if (logs.isEmpty()) {
                            Text(
                                text = stringResource(R.string.sandbox_logs_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextFaint,
                            )
                        } else {
                            logs.forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = Mono,
                                        fontSize = 10.sp,
                                    ),
                                    color = Palette.TextDim,
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
            item {
                Text(
                    text = stringResource(R.string.sandbox_attribution),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.sandbox_attribution_link),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.Accent,
                    modifier = Modifier
                        .clickable {
                            runCatching {
                                uriHandler.openUri("https://github.com/TanvirHossain2/NEXTVM")
                            }
                        }
                        .padding(vertical = 4.dp),
                )
            }
        }
    }

    pendingLaunch?.let { slot ->
        AlertDialog(
            onDismissRequest = { pendingLaunch = null },
            containerColor = Palette.Card,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    text = stringResource(R.string.sandbox_low_ram_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
            },
            text = {
                Text(
                    text = stringResource(
                        R.string.sandbox_low_ram_body,
                        Formatter.formatShortFileSize(context, totalRam),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextDim,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingLaunch = null
                        launchNow(slot, force = true)
                    },
                ) {
                    Text(stringResource(R.string.sandbox_low_ram_continue), color = Palette.Pink)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingLaunch = null }) {
                    Text(stringResource(R.string.sandbox_low_ram_cancel), color = Palette.TextDim)
                }
            },
        )
    }
}

@Composable
private fun SectionCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        content = content,
    )
}

@Composable
private fun GroupLabelText(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, letterSpacing = 0.8.sp),
        color = Palette.TextFaint,
        modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
    )
}

@Composable
private fun SlotCard(
    slot: String,
    running: Boolean,
    enabled: Boolean,
    onLaunch: () -> Unit,
    onStop: () -> Unit,
) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (running) Palette.Green else Palette.TextFaint),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.sandbox_slot, SandboxController.slotLabel(slot)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                )
                Text(
                    text = "$slot · " + stringResource(
                        if (running) R.string.sandbox_running else R.string.sandbox_idle,
                    ),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            if (running) {
                SmallAction(
                    label = stringResource(R.string.sandbox_stop),
                    enabled = true,
                    accent = Palette.Pink,
                    onClick = onStop,
                )
            } else {
                SmallAction(
                    label = stringResource(R.string.sandbox_launch),
                    enabled = enabled,
                    onClick = onLaunch,
                )
            }
        }
    }
}

@Composable
private fun SmallAction(
    label: String,
    enabled: Boolean,
    accent: Color = Palette.Accent,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) accent.copy(alpha = 0.14f) else Palette.Field)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) accent else Palette.TextFaint,
            maxLines = 1,
        )
    }
}

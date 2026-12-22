package com.termfold.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.termfold.app.R
import com.termfold.app.androidtest.UiSnapshotsRequest
import com.termfold.app.crash.AndroidTestBridge
import com.termfold.app.crash.CrashReportStore
import com.termfold.app.crash.DeviceCrash
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Motion
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Settings → Device testing → Android Testing & Debug.
 *
 * Two independent layers: Robolectric/Roborazzi UI snapshots (no device at all) and the opt-in
 * zero-ADB crash bridge that injects a reporter into debug APKs. The screen owns the bridge
 * switch and the crash inbox, and deliberately keeps release builds out of the story.
 */
@Composable
internal fun AndroidTestingScreen(
    uiState: SettingsUiState,
    onBack: () -> Unit,
    wide: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(AndroidTestBridge.isEnabled(context)) }
    var crashes by remember { mutableStateOf<List<DeviceCrash>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { CrashReportStore.loadAll(context, 30) }.getOrDefault(emptyList())
        }
        val bridge = withContext(Dispatchers.IO) {
            runCatching { AndroidTestBridge.isEnabled(context) }.getOrDefault(false)
        }
        crashes = loaded
        enabled = bridge
        uiState.androidBridgeEnabled = bridge
        uiState.crashCount = withContext(Dispatchers.IO) {
            runCatching { CrashReportStore.count(context) }.getOrDefault(0)
        }
    }
    LaunchedEffect(notice) {
        if (notice.isNotEmpty()) {
            delay(3200)
            notice = ""
        }
    }

    fun setBridge(value: Boolean) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) { AndroidTestBridge.setEnabled(context, value) }
            result.onSuccess {
                enabled = value
                uiState.androidBridgeEnabled = value
                notice = context.getString(
                    if (value) R.string.android_testing_bridge_enabled_msg
                    else R.string.android_testing_bridge_disabled_msg,
                )
                refresh++
            }.onFailure {
                error = context.getString(
                    R.string.android_testing_bridge_failed,
                    it.message ?: it.javaClass.simpleName,
                )
            }
            busy = false
        }
    }

    SettingsSubScreen(title = stringResource(R.string.android_testing_title), onBack = onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = uiState.androidTestingScroll,
            contentPadding = PaddingValues(
                start = if (wide) 30.dp else 16.dp,
                end = if (wide) 26.dp else 16.dp,
                top = 4.dp,
                bottom = 30.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                TestingCard {
                    Text(
                        stringResource(R.string.android_testing_intro_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.Text,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.android_testing_intro_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                }
            }

            item {
                TestingCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            TermFoldIcons.Image,
                            contentDescription = null,
                            tint = Palette.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.android_testing_layer1_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = Palette.Text,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.android_testing_layer1_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Palette.Bg)
                            .clickable { UiSnapshotsRequest.show() }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(TermFoldIcons.ImageCopy, null, tint = Palette.Accent, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.android_testing_open_snapshots),
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.Text,
                            )
                            Text(
                                stringResource(R.string.android_testing_open_snapshots_body),
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.TextFaint,
                            )
                        }
                        Icon(TermFoldIcons.ChevronRight, null, tint = Palette.TextFaint, modifier = Modifier.size(16.dp))
                    }
                }
            }

            item {
                TestingCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            TermFoldIcons.Terminal,
                            contentDescription = null,
                            tint = Palette.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.android_testing_bridge_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = Palette.Text,
                            )
                            Text(
                                stringResource(R.string.android_testing_bridge_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.TextDim,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Palette.Accent)
                        } else {
                            Switch(
                                checked = enabled,
                                onCheckedChange = ::setBridge,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Palette.OnAccent,
                                    checkedTrackColor = Palette.Accent,
                                    checkedBorderColor = Palette.Accent,
                                    uncheckedThumbColor = Palette.TextDim,
                                    uncheckedTrackColor = Palette.Bg,
                                    uncheckedBorderColor = Palette.Border,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.android_testing_bridge_toggle),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    if (error.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(error, style = MaterialTheme.typography.bodySmall, color = Palette.Pink)
                    }
                    if (notice.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(notice, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
                    }
                    Spacer(Modifier.height(10.dp))
                    HairlineDivider()
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.android_testing_bridge_debug_only),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextDim,
                    )
                    Spacer(Modifier.height(5.dp))
                    Text(
                        stringResource(R.string.android_testing_bridge_script),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        AndroidTestBridge.LINK_GUEST,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono, fontSize = 11.sp),
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.android_testing_bridge_rebuild),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }

            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.android_testing_crashes_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = Palette.Text,
                        )
                        Text(
                            stringResource(R.string.android_testing_crashes_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextDim,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.android_testing_crashes_refresh),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                        color = Palette.Accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { refresh++ }
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                    )
                    if (!crashes.isNullOrEmpty()) {
                        Text(
                            stringResource(R.string.android_testing_crashes_clear),
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                            color = Palette.Pink,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { confirmClear = true }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            when {
                crashes == null -> item {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Palette.Accent)
                    }
                }

                crashes.isNullOrEmpty() -> item {
                    TestingCard {
                        Text(
                            stringResource(R.string.android_testing_crashes_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextFaint,
                        )
                    }
                }

                else -> items(crashes.orEmpty(), key = { it.id }) { report ->
                    CrashCard(report)
                }
            }

            item {
                Text(
                    stringResource(R.string.android_testing_agent_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Palette.Card,
            shape = RoundedCornerShape(20.dp),
            title = {
                Text(
                    stringResource(R.string.android_testing_crashes_clear_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                )
            },
            text = {
                Text(
                    stringResource(R.string.android_testing_crashes_clear_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextDim,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { CrashReportStore.clear(context) } }
                        crashes = emptyList()
                        uiState.crashCount = 0
                        notice = context.getString(R.string.android_testing_crashes_cleared)
                    }
                }) {
                    Text(
                        stringResource(R.string.android_testing_crashes_clear),
                        color = Palette.Pink,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(
                        stringResource(R.string.action_cancel),
                        color = Palette.TextDim,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }
}

@Composable
private fun TestingCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        content = content,
    )
}

@Composable
private fun CrashCard(report: DeviceCrash) {
    var expanded by remember(report.id) { mutableStateOf(false) }
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = Motion.quick(),
        label = "crashChevron",
    )
    val whenText = remember(report.receivedAt, report.timestamp) {
        val millis = report.receivedAt.takeIf { it > 0 } ?: report.timestamp
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
    }
    val firstLine = remember(report.stackTrace) {
        report.stackTrace.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    }
    val logLines = remember(report.logcat) {
        report.logcat.lines().filter { it.isNotBlank() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Card)
            .clickable { expanded = !expanded }
            .padding(horizontal = 15.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    report.packageName.ifBlank { "unknown" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                Text(
                    listOfNotNull(
                        report.appVersion.takeIf { it.isNotBlank() },
                        whenText,
                        report.threadName.takeIf { it.isNotBlank() }?.let {
                            stringResource(R.string.android_testing_crash_thread, it)
                        },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                TermFoldIcons.ChevronDown,
                contentDescription = stringResource(
                    if (expanded) R.string.android_testing_crash_hide else R.string.android_testing_crash_details,
                ),
                tint = Palette.TextFaint,
                modifier = Modifier.size(18.dp).rotate(rotation),
            )
        }
        if (firstLine.isNotEmpty()) {
            Spacer(Modifier.height(7.dp))
            Text(
                firstLine,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp),
                color = Palette.TextDim,
                maxLines = if (expanded) 4 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(Motion.quick()) + expandVertically(Motion.quick()),
            exit = fadeOut(Motion.quick()) + shrinkVertically(Motion.quick()),
        ) {
            Column {
                Spacer(Modifier.height(10.dp))
                HairlineDivider()
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        report.stackTrace.trim(),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 10.5.sp, lineHeight = 14.sp),
                        color = Palette.Text,
                    )
                }
                if (logLines.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.android_testing_crash_logcat),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer {
                        Text(
                            logLines.takeLast(80).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 10.sp, lineHeight = 13.sp),
                            color = Palette.TextDim,
                        )
                    }
                } else {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.android_testing_crash_no_logcat),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.TextFaint,
                    )
                }
            }
        }
    }
}

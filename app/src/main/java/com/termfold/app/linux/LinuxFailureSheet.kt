package com.termfold.app.linux

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.termfold.app.ui.theme.Mono
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the error sheet needs to explain and recover from a failed graphical launch. */
internal data class LaunchFailure(
    val detail: String,
    val status: LaunchStatus? = null,
    val log: String = "",
)

/**
 * Dark bottom sheet shown when a Linux GUI app exits early, maps no X11 window, or reports a
 * child-process crash. It deliberately shows the exact stderr tail instead of a generic toast.
 */
@Composable
internal fun AppFailureSheet(
    app: LinuxApp,
    appName: String,
    failure: LaunchFailure,
    software: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showLog by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .background(Palette.Bg, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        TermFoldIcons.Shield,
                        contentDescription = null,
                        tint = Palette.Pink,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "$appName did not start",
                            style = MaterialTheme.typography.titleMedium,
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (software) "Software rendering is already enabled"
                            else "X11 / graphics launch failure",
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.TextFaint,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(TermFoldIcons.Close, "Dismiss", tint = Palette.TextDim)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = failure.detail,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .background(Palette.Field, RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                    color = Palette.TextDim,
                    fontFamily = Mono,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                        contentColor = Palette.OnAccent,
                    ),
                ) {
                    Text(
                        text = "Retry with Software Render",
                        fontWeight = FontWeight.Medium,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { showLog = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("View Full Log", color = Palette.Text, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Dismiss", color = Palette.TextDim, maxLines = 1)
                    }
                }
                Spacer(Modifier.height(6.dp))
                RepairAction(app.pkg, failure.detail, label = "Ask Repair Agent")
                Text(
                    text = "~/.shellforge/logs/apps/${LinuxLaunchEnvironment.logFileName(app.bin)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    if (showLog) LaunchLogDialog(app, appName, onDismiss = { showLog = false })
}

@Composable
internal fun LaunchLogDialog(app: LinuxApp, appName: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var log by remember(app.id) { mutableStateOf(LinuxApps.readLog(context, app, 64_000)) }
    var stackBusy by remember(app.id) { mutableStateOf(false) }
    var stackMessage by remember(app.id) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RectangleShape,
        containerColor = Palette.Bg,
        title = {
            Column {
                Text(appName, color = Palette.Text, style = MaterialTheme.typography.titleMedium)
                Text(
                    LinuxLaunchLog.header(app.bin),
                    color = Palette.TextFaint,
                    fontFamily = Mono,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column {
                if (log.isBlank()) {
                    Text("No launch log has been written yet.", color = Palette.TextDim)
                } else {
                    Text(
                        text = log,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        color = Palette.TextDim,
                        fontFamily = Mono,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                stackMessage?.let { message ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = message,
                        color = Palette.TextDim,
                        fontFamily = Mono,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = !stackBusy,
                onClick = {
                    if (stackBusy) return@TextButton
                    stackBusy = true
                    stackMessage = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { LinuxApps.dumpThreadStack(context.applicationContext, app) }
                                .getOrElse { it.message ?: "Could not dump Java thread stack" }
                        }
                        // SIGQUIT makes HotSpot print asynchronously to the app log.
                        delay(700)
                        log = withContext(Dispatchers.IO) {
                            LinuxApps.readLog(context.applicationContext, app, 64_000)
                        }
                        stackMessage = result
                        stackBusy = false
                    }
                },
            ) {
                if (stackBusy) {
                    CircularProgressIndicator(
                        Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = Palette.Accent,
                    )
                } else {
                    Text("Dump Thread Stack", color = Palette.Accent, maxLines = 1)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = Palette.Accent) }
        },
    )
}

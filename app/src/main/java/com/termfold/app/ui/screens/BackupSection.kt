package com.termfold.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.termfold.app.R
import com.termfold.app.core.BackupManager
import com.termfold.app.files.FileActions
import com.termfold.app.ui.theme.Palette
import com.termfold.app.ui.theme.TermFoldIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings > Backup & restore.
 *
 * Creating a backup packs the environment in the app cache, then lets the user save it anywhere
 * or share it. Restoring takes a `.tar.gz` chosen from any storage provider. Both walks run on
 * `Dispatchers.IO`; the UI only shows a spinner and the result.
 */
@Composable
fun BackupCard(onRestored: () -> Unit = {}, embedded: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var backup by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(false) }
    var busyLabel by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<Uri?>(null) }

    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { target ->
        val file = backup
        if (target != null && file != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { FileActions.exportTo(context, file, target) }
                }.onSuccess {
                    message = context.getString(R.string.backup_done, file.name)
                }.onFailure {
                    error = context.getString(R.string.backup_failed, it.message ?: it.javaClass.simpleName)
                }
            }
        }
    }

    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingRestore = uri
    }

    fun create() {
        if (busy) return
        busy = true
        busyLabel = R.string.backup_creating
        message = null
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { BackupManager.create(context) }
            }
            result.onSuccess {
                backup = it
                message = context.getString(R.string.backup_done, it.name)
            }.onFailure {
                error = context.getString(R.string.backup_failed, it.message ?: it.javaClass.simpleName)
            }
            busy = false
            busyLabel = null
        }
    }

    fun restore(uri: Uri) {
        busy = true
        busyLabel = R.string.backup_restoring
        message = null
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { BackupManager.restore(context, uri) }
            }
            result.onSuccess { count ->
                message = context.getString(R.string.backup_restored, count)
                onRestored()
            }.onFailure {
                error = context.getString(R.string.backup_restore_failed, it.message ?: it.javaClass.simpleName)
            }
            busy = false
            busyLabel = null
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
                Icon(TermFoldIcons.Archive, null, tint = Palette.Accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.backup_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = Palette.Text,
                    modifier = Modifier.weight(1f),
                )
                if (busy) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Palette.Accent)
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        Text(
            text = stringResource(R.string.backup_body),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextDim,
        )
        Spacer(Modifier.height(10.dp))
        ActionRow(
            items = listOf(
                stringResource(R.string.backup_create) to { create() },
                stringResource(R.string.backup_restore) to {
                    pickBackup.launch(
                        arrayOf(
                            "application/gzip",
                            "application/x-gzip",
                            "application/x-tar",
                            "application/octet-stream",
                        ),
                    )
                },
            ),
        )
        busyLabel?.let { label ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextDim,
            )
        }
        val file = backup
        if (file != null && !busy) {
            Spacer(Modifier.height(8.dp))
            ActionRow(
                items = listOf(
                    stringResource(R.string.backup_save) to { saveAs.launch(file.name) },
                    stringResource(R.string.backup_share) to {
                        runCatching { FileActions.share(context, listOf(file)) }
                            .onFailure { error = it.message }
                    },
                ),
            )
        }
        message?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Green)
        }
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Pink)
        }
    }

    pendingRestore?.let { uri ->
        ConfirmDialog(
            title = stringResource(R.string.backup_restore_title),
            body = stringResource(R.string.backup_restore_body),
            confirmLabel = stringResource(R.string.backup_restore),
            onConfirm = {
                pendingRestore = null
                restore(uri)
            },
            onDismiss = { pendingRestore = null },
        )
    }
}
